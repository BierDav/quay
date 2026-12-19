#import <AppKit/AppKit.h>
#import <AVFoundation/AVFoundation.h>
#import <AVKit/AVKit.h>
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>
#include <dlfcn.h>
#include <jni.h>
#include <mach-o/getsect.h>
#include <malloc/malloc.h>
#include <os/lock.h>
#include <pthread.h>
#include <stdatomic.h>

// Picture in picture and AirPlay for the player.
//
// The player's AVPlayer belongs to Nucleus's media engine (its NMSession, keyed by the session id the Kotlin
// side knows). Quay finds it by watching NMSession: a few of its methods are wrapped to note each session by
// id, and its `_player` ivar holds the AVPlayer.
//
// Picture in picture works the way IINA does it, with the system's private PIP.framework: an AVPlayerLayer on
// that player is laid over the window exactly where Compose draws the video, then handed to a
// PIPViewController, which flies it from there into the floating panel. When the panel closes, the controller
// flies it back to `replacementRect` in `replacementWindow`, where it stays until Compose draws the video again.
//
// AirPlay uses AVKit's route picker, opened over the Compose button, with the player attached so video goes
// to the chosen receiver.

#pragma mark - PIP.framework (private; declarations as in IINA's bridging header)

@protocol PIPViewControllerDelegate;
@class PIPMutablePlaybackState;

@interface PIPViewController : NSViewController
@property (nonatomic, weak, nullable) id<PIPViewControllerDelegate> delegate;
@property (nonatomic, weak, nullable) NSWindow *replacementWindow;
@property (nonatomic) NSRect replacementRect;
@property (nonatomic) bool playing;
@property (nonatomic) bool userCanResize;
@property (nonatomic) NSSize aspectRatio;
- (void)presentViewControllerAsPictureInPicture:(NSViewController *)viewController;
- (void)updatePlaybackStateUsingBlock:(void (NS_NOESCAPE ^)(PIPMutablePlaybackState *))updateBlock;
@end

@interface PIPMutablePlaybackState : NSObject
@property (nonatomic) NSTimeInterval contentDuration;
@property (nonatomic) NSInteger contentType;
- (void)setPlaybackRate:(double)playbackRate
            elapsedTime:(NSTimeInterval)elapsedTime
      timeControlStatus:(NSInteger)timeControlStatus;
@end

@protocol PIPViewControllerDelegate <NSObject>
@optional
- (BOOL)pipShouldClose:(PIPViewController *)pip;
- (void)pipWillClose:(PIPViewController *)pip;
- (void)pipDidClose:(PIPViewController *)pip;
- (void)pipActionPlay:(PIPViewController *)pip;
- (void)pipActionPause:(PIPViewController *)pip;
- (void)pipActionStop:(PIPViewController *)pip;
- (void)pipAction:(PIPViewController *)pip skipInterval:(NSTimeInterval)interval;
@end

static Class pipControllerClass(void) {
    static Class type;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        dlopen("/System/Library/PrivateFrameworks/PIP.framework/PIP", RTLD_LAZY | RTLD_LOCAL);
        Class found = NSClassFromString(@"PIPViewController");
        BOOL complete = found &&
            [found instancesRespondToSelector:@selector(presentViewControllerAsPictureInPicture:)] &&
            [found instancesRespondToSelector:@selector(setReplacementRect:)] &&
            [found instancesRespondToSelector:@selector(setReplacementWindow:)] &&
            [found instancesRespondToSelector:@selector(setAspectRatio:)] &&
            [found instancesRespondToSelector:@selector(dismissViewController:)];
        type = complete ? found : nil;
    });
    return type;
}

#pragma mark - Nucleus sessions

static NSMapTable<NSNumber *, id> *sessions;
static os_unfair_lock sessionsLock = OS_UNFAIR_LOCK_INIT;
static ptrdiff_t sidOffset;
static Ivar playerIvar;
static atomic_bool hooksInstalled;

static void remember(void *session) {
    if (!session) return;
    long long sid = *(long long *)((char *)session + sidOffset);
    id object = (__bridge id)session;
    NSNumber *key = @(sid);
    os_unfair_lock_lock(&sessionsLock);
    if ([sessions objectForKey:key] != object) [sessions setObject:object forKey:key];
    os_unfair_lock_unlock(&sessionsLock);
}

// The wrappers take and return raw pointers so ARC leaves the init family's ownership rules to the original.
typedef void *(*InitImp)(void *, SEL, long long);
typedef void (*VoidImp)(void *, SEL);
static InitImp originalInit;
static VoidImp originalTick, originalPlay, originalPause;

static void *wrappedInit(void *self, SEL cmd, long long sid) {
    void *session = originalInit(self, cmd, sid);
    remember(session);
    return session;
}

#define WRAP_VOID(name)                                  \
    static void wrapped##name(void *self, SEL cmd) {     \
        remember(self);                                  \
        original##name(self, cmd);                       \
    }
WRAP_VOID(Tick)
WRAP_VOID(Play)
WRAP_VOID(Pause)

static BOOL wrap(Class type, SEL selector, const char *types, IMP replacement, IMP *original) {
    Method method = class_getInstanceMethod(type, selector);
    if (!method || strcmp(method_getTypeEncoding(method), types) != 0) return NO;
    *original = method_setImplementation(method, replacement);
    return YES;
}

/** Starts noting Nucleus's sessions once its engine is loaded; safe to call any number of times. */
void QuayPipInstallHooks(void) {
    if (atomic_load(&hooksInstalled)) return;
    Class type = objc_getClass("NMSession");
    if (!type) return;
    static os_unfair_lock installLock = OS_UNFAIR_LOCK_INIT;
    os_unfair_lock_lock(&installLock);
    if (!atomic_load(&hooksInstalled)) {
        Ivar sid = class_getInstanceVariable(type, "_sid");
        Ivar player = class_getInstanceVariable(type, "_player");
        const char *sidType = sid ? ivar_getTypeEncoding(sid) : NULL;
        const char *playerType = player ? ivar_getTypeEncoding(player) : NULL;
        if (sidType && strcmp(sidType, "q") == 0 && playerType && strncmp(playerType, "@", 1) == 0) {
            sidOffset = ivar_getOffset(sid);
            playerIvar = player;
            sessions = [NSMapTable strongToWeakObjectsMapTable];
            wrap(type, @selector(initWithId:), "@24@0:8q16", (IMP)wrappedInit, (IMP *)&originalInit);
            wrap(type, NSSelectorFromString(@"tick"), "v16@0:8", (IMP)wrappedTick, (IMP *)&originalTick);
            wrap(type, @selector(play), "v16@0:8", (IMP)wrappedPlay, (IMP *)&originalPlay);
            wrap(type, @selector(pause), "v16@0:8", (IMP)wrappedPause, (IMP *)&originalPause);
        }
        atomic_store(&hooksInstalled, true);
    }
    os_unfair_lock_unlock(&installLock);
}

/** Whether [header]'s image defines NMSession, read from its Mach-O class names without the ObjC runtime. */
static bool definesSession(const struct mach_header *header) {
    unsigned long size = 0;
    const char *names = (const char *)getsectiondata(
        (const struct mach_header_64 *)header, "__TEXT", "__objc_classname", &size
    );
    if (!names) return false;
    static const char wanted[] = "NMSession";
    for (unsigned long at = 0; at < size;) {
        size_t length = strnlen(names + at, size - at);
        if (length == sizeof(wanted) - 1 && memcmp(names + at, wanted, length) == 0) return true;
        at += length + 1;
    }
    return false;
}

static void *installLater(void *unused) {
    QuayPipInstallHooks();
    return NULL;
}

static void imageLoaded(const struct mach_header *header) {
    // Runs with the ObjC runtime's lock held: no ObjC, not even dispatch, until the loader is done. A plain
    // thread installs the hooks, waiting on that lock.
    if (atomic_load(&hooksInstalled) || !definesSession(header)) return;
    pthread_t thread;
    if (pthread_create(&thread, NULL, installLater, NULL) == 0) pthread_detach(thread);
}

__attribute__((constructor)) static void watchImages(void) {
    objc_addLoadImageFunc(imageLoaded);
}

/**
 * Fallback for a session the wrappers never saw: Nucleus keeps its sessions in an unexported static
 * NSMutableDictionary (NSNumber id -> NMSession) in its image's zero-fill data, guarded by @synchronized on
 * the dictionary. Only heap pointers whose class is exactly the mutable dictionary's are touched.
 */
static id scanForSession(long long sid) {
    Class type = objc_getClass("NMSession");
    Dl_info info;
    if (!type || !dladdr((__bridge const void *)type, &info) || !info.dli_fbase) return nil;
    const struct mach_header_64 *header = (const struct mach_header_64 *)info.dli_fbase;
    Class dictionaryClass = object_getClass([NSMutableDictionary dictionary]);
    static const char *const places[][2] = {
        { "__DATA", "__bss" }, { "__DATA", "__common" }, { "__DATA", "__data" },
        { "__DATA_DIRTY", "__bss" }, { "__DATA_DIRTY", "__common" }, { "__DATA_DIRTY", "__data" },
    };
    for (size_t place = 0; place < sizeof(places) / sizeof(places[0]); place++) {
        unsigned long size = 0;
        uint8_t *data = getsectiondata(header, places[place][0], places[place][1], &size);
        if (!data) continue;
        for (unsigned long offset = 0; offset + sizeof(uintptr_t) <= size; offset += sizeof(uintptr_t)) {
            uintptr_t word = *(uintptr_t *)(data + offset);
            // Not null, aligned, not a tagged pointer, and a live heap block.
            if (!word || (word & 7) || (intptr_t)word < 0 || !malloc_zone_from_ptr((const void *)word)) continue;
            // Unretained: ARC must not retain or release a word that may not be an object at all.
            __unsafe_unretained id candidate = (__bridge id)(void *)word;
            if (object_getClass(candidate) != dictionaryClass) continue;
            id session = nil;
            @synchronized(candidate) {
                session = [(NSDictionary *)candidate objectForKey:@(sid)];
            }
            if ([session isKindOfClass:type]) return session;
        }
    }
    return nil;
}

/** The AVPlayer of Nucleus session [sid], or nil when that session is unknown or has no player. */
AVPlayer *QuayPipPlayer(long long sid) {
    QuayPipInstallHooks();
    if (!playerIvar) return nil;
    id session = nil;
    if (sessions) {
        os_unfair_lock_lock(&sessionsLock);
        session = [sessions objectForKey:@(sid)];
        os_unfair_lock_unlock(&sessionsLock);
    }
    if (!session) {
        session = scanForSession(sid);
        if (session) remember((__bridge void *)session);
    }
    if (!session) return nil;
    id player = object_getIvar(session, playerIvar);
    return [player isKindOfClass:AVPlayer.class] ? player : nil;
}

#pragma mark - Picture in picture

enum {
    EventPlay = 0,
    EventPause = 1,
    EventStop = 2,
    EventWillClose = 3,
    EventDidClose = 4,
    EventSkip = 5,
    EventEntered = 6,
    EventFailed = 7,
};

static const int FrameWaitTries = 25;
static const int64_t FrameWaitStep = 20 * NSEC_PER_MSEC;

/** Receives the panel's events: play, pause, stop, closing and closed, a skip (with its interval). */
typedef void (^QuayPipEvents)(int event, double value);

static void onMain(dispatch_block_t block) {
    if ([NSThread isMainThread]) block(); else dispatch_async(dispatch_get_main_queue(), block);
}

// Keep the cap on the item that was seeked, even if the player opens another item.
@interface QuaySeekBandwidth : NSObject
@property (nonatomic) double previousBandwidth;
@property (nonatomic) double target;
@property (nonatomic) CFTimeInterval deadline;
@property (nonatomic) BOOL reachedTarget;
@end

@implementation QuaySeekBandwidth
@end

static char seekBandwidthKey;

static void checkSeekBandwidth(AVPlayer *player, AVPlayerItem *item, QuaySeekBandwidth *seek) {
    if (objc_getAssociatedObject(item, &seekBandwidthKey) != seek) return;
    double position = CMTimeGetSeconds(item.currentTime);
    // On a backward seek the old playhead may still be ahead of the target.
    if (position >= seek.target - 2.0 && position <= seek.target + 2.0) {
        seek.reachedTarget = YES;
    }
    // Let playback build a buffer on the smaller rendition before adapting again.
    BOOL bufferedAfterSeek = seek.reachedTarget && player.timeControlStatus == AVPlayerTimeControlStatusPlaying &&
        position >= seek.target + 6.0;
    if (player.currentItem != item || item.status == AVPlayerItemStatusFailed ||
        bufferedAfterSeek || CACurrentMediaTime() >= seek.deadline) {
        item.preferredPeakBitRate = seek.previousBandwidth;
        objc_setAssociatedObject(item, &seekBandwidthKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        return;
    }
    __weak AVPlayer *weakPlayer = player;
    __weak AVPlayerItem *weakItem = item;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 250 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
        AVPlayerItem *current = weakItem;
        if (current) checkSeekBandwidth(weakPlayer, current, seek);
    });
}

/** Hosts an AVPlayerLayer; black where the layer letterboxes. */
@interface QuayPipVideoView : NSView
@property (readonly, nonatomic) AVPlayerLayer *playerLayer;
@end

@implementation QuayPipVideoView
- (instancetype)initWithPlayer:(AVPlayer *)player frame:(NSRect)frame {
    if ((self = [super initWithFrame:frame])) {
        self.wantsLayer = YES;
        self.layerContentsRedrawPolicy = NSViewLayerContentsRedrawNever;
        self.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
        self.playerLayer.player = player;
        self.playerLayer.videoGravity = AVLayerVideoGravityResizeAspect;
        self.playerLayer.backgroundColor = NSColor.blackColor.CGColor;
    }
    return self;
}
- (CALayer *)makeBackingLayer {
    return [AVPlayerLayer layer];
}
- (AVPlayerLayer *)playerLayer {
    return (AVPlayerLayer *)self.layer;
}
- (BOOL)isOpaque {
    return YES;
}
@end

@interface QuayPip : NSObject <PIPViewControllerDelegate>
@property (strong, nonatomic) PIPViewController *pip;
@property (strong, nonatomic) NSViewController *content;
@property (strong, nonatomic) QuayPipVideoView *video;
@property (strong, nonatomic) AVPlayer *player;
@property (weak, nonatomic) NSWindow *window;
@property (copy, nonatomic) QuayPipEvents events;
/** Where Compose draws the video, in points from the content view's top left; empty to fill it, letterboxed. */
@property (nonatomic) NSRect videoRect;
@property (nonatomic) BOOL presented;
@property (nonatomic) BOOL closing;
@end

static QuayPip *active;

@implementation QuayPip

- (NSSize)videoSize {
    NSSize size = self.player.currentItem.presentationSize;
    return size.width > 0 && size.height > 0 ? size : NSMakeSize(16, 9);
}

/** The video's frame in the window's content view. */
- (NSRect)frameInContent {
    NSView *content = self.window.contentView;
    if (!content) return NSZeroRect;
    NSRect bounds = content.bounds;
    NSRect area = bounds;
    if (!NSIsEmptyRect(self.videoRect)) {
        area = self.videoRect;
        if (!content.isFlipped) area.origin.y = NSHeight(bounds) - NSMinY(area) - NSHeight(area);
    }
    NSSize video = [self videoSize];
    CGFloat scale = MIN(NSWidth(area) / video.width, NSHeight(area) / video.height);
    NSSize fitted = NSMakeSize(round(video.width * scale), round(video.height * scale));
    return NSMakeRect(
        round(NSMidX(area) - fitted.width / 2), round(NSMidY(area) - fitted.height / 2), fitted.width, fitted.height
    );
}

- (void)send:(int)event value:(double)value {
    if (self.events) self.events(event, value);
}

/** Flies a frame, not an empty layer: waits (briefly) until the new layer has one to show. */
- (void)presentWhenReady:(int)tries {
    if (self.presented || active != self) return;
    if (self.video.playerLayer.isReadyForDisplay || tries <= 0) {
        [self present];
        return;
    }
    __weak QuayPip *weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, FrameWaitStep), dispatch_get_main_queue(), ^{
        [weakSelf presentWhenReady:tries - 1];
    });
}

- (void)present {
    if (self.presented || active != self) return;
    self.presented = YES;
    self.content = [[NSViewController alloc] init];
    self.content.view = self.video;
    [self.pip presentViewControllerAsPictureInPicture:self.content];
    [self send:EventEntered value:0];
}

/** Gives the panel the window to fly back to, the way IINA does before the panel closes. */
- (void)prepareClosure {
    if (self.closing) return;
    self.closing = YES;
    NSWindow *window = self.window;
    if (window) {
        NSRect frame = [self frameInContent];
        self.pip.replacementRect = [window.contentView convertRect:frame toView:nil];
        self.pip.replacementWindow = window;
        [NSApp activateIgnoringOtherApps:YES];
        if (window.isMiniaturized) [window deminiaturize:self.pip];
    }
    [self send:EventWillClose value:0];
}

- (void)finish {
    QuayPipVideoView *video = self.video;
    NSWindow *window = self.window;
    NSView *content = window.contentView;
    // The panel leaves the layer in the window at the replacement rect; keep it there, on top, until
    // Compose draws the video again, then fade it out.
    if (content && video) {
        NSRect frame = [self frameInContent];
        if (video.superview != content) {
            [video removeFromSuperview];
            video.frame = frame;
            [content addSubview:video positioned:NSWindowAbove relativeTo:nil];
        } else {
            video.frame = frame;
        }
    }
    if (active == self) active = nil;
    [self send:EventDidClose value:0];
    self.events = nil;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.25 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        [NSAnimationContext runAnimationGroup:^(NSAnimationContext *context) {
            context.duration = 0.15;
            video.animator.alphaValue = 0;
        } completionHandler:^{
            [video removeFromSuperview];
            video.playerLayer.player = nil;
        }];
    });
}

- (BOOL)pipShouldClose:(PIPViewController *)pip {
    return YES;
}

- (void)pipWillClose:(PIPViewController *)pip {
    [self prepareClosure];
}

- (void)pipDidClose:(PIPViewController *)pip {
    [self prepareClosure];
    [self finish];
}

- (void)pipActionPlay:(PIPViewController *)pip {
    [self send:EventPlay value:0];
}

- (void)pipActionPause:(PIPViewController *)pip {
    [self send:EventPause value:0];
}

- (void)pipAction:(PIPViewController *)pip setPlaying:(BOOL)playing {
    [self send:playing ? EventPlay : EventPause value:0];
}

- (void)pipActionStop:(PIPViewController *)pip {
    [self send:EventStop value:0];
}

- (void)pipAction:(PIPViewController *)pip skipInterval:(NSTimeInterval)interval {
    [self send:EventSkip value:interval];
}

@end

BOOL QuayPipSupported(void) {
    return pipControllerClass() != nil;
}

BOOL QuayPipActive(void) {
    return active != nil;
}

/**
 * Moves [player]'s video from [videoRect] in [window] (points from the content view's top left; empty for the
 * whole content view) into the picture in picture panel. Main thread only. Returns NO when picture in picture
 * is unavailable or already showing.
 */
BOOL QuayPipEnter(NSWindow *window, AVPlayer *player, NSRect videoRect, BOOL playing, QuayPipEvents events) {
    Class type = pipControllerClass();
    if (!type || !window.contentView || !player || active) return NO;
    QuayPip *session = [[QuayPip alloc] init];
    session.window = window;
    session.player = player;
    session.videoRect = videoRect;
    session.events = events;
    session.pip = [[type alloc] init];
    session.pip.delegate = session;
    session.pip.aspectRatio = [session videoSize];
    session.pip.playing = playing;
    if ([session.pip respondsToSelector:@selector(setUserCanResize:)]) session.pip.userCanResize = YES;
    session.video = [[QuayPipVideoView alloc] initWithPlayer:player frame:[session frameInContent]];
    [window.contentView addSubview:session.video positioned:NSWindowAbove relativeTo:nil];
    active = session;
    [session presentWhenReady:FrameWaitTries];
    return YES;
}

/** Flies the panel's video back into the window. */
void QuayPipExit(void) {
    QuayPip *session = active;
    if (!session) return;
    if (!session.presented) {
        // Not in the panel yet: just take the layer away again.
        session.presented = YES;
        session.closing = YES;
        [session send:EventWillClose value:0];
        [session finish];
        return;
    }
    [session prepareClosure];
    [session.pip dismissViewController:session.content];
}

/** Updates where the video returns to, e.g. after the window was resized while the panel showed. */
void QuayPipSetVideoRect(NSRect videoRect) {
    active.videoRect = videoRect;
}

void QuayPipSetPlayback(BOOL playing, double elapsed, double duration, double rate) {
    QuayPip *session = active;
    if (!session) return;
    session.pip.playing = playing;
    session.pip.aspectRatio = [session videoSize];
    if (![session.pip respondsToSelector:@selector(updatePlaybackStateUsingBlock:)]) return;
    [session.pip updatePlaybackStateUsingBlock:^(PIPMutablePlaybackState *state) {
        if (![state respondsToSelector:@selector(setPlaybackRate:elapsedTime:timeControlStatus:)]) return;
        state.contentType = 1;
        if (duration > 0) state.contentDuration = duration;
        [state setPlaybackRate:playing ? rate : 0 elapsedTime:elapsed timeControlStatus:playing ? 2 : 0];
    }];
}

#pragma mark - AirPlay

static AVRouteDetector *routeDetector;
static NSMapTable<NSWindow *, AVRoutePickerView *> *pickers;

/** Follows whether a picker's menu is open, so the player can keep its controls up meanwhile. */
@interface QuayRoutePickerWatcher : NSObject <AVRoutePickerViewDelegate>
@property (atomic) BOOL presenting;
@end

@implementation QuayRoutePickerWatcher
- (void)routePickerViewWillBeginPresentingRoutes:(AVRoutePickerView *)routePickerView {
    self.presenting = YES;
}

- (void)routePickerViewDidEndPresentingRoutes:(AVRoutePickerView *)routePickerView {
    self.presenting = NO;
}
@end

static QuayRoutePickerWatcher *pickerWatcher;

BOOL QuayAirPlayPickerOpen(void) {
    return pickerWatcher.presenting;
}

BOOL QuayAirPlaySupported(void) {
    return NSClassFromString(@"AVRoutePickerView") != nil;
}

/** Whether AirPlay receivers are around (besides this Mac); starts looking on the first call. Main thread. */
BOOL QuayAirPlayRoutesAvailable(void) {
    if (!routeDetector) {
        routeDetector = [[AVRouteDetector alloc] init];
        routeDetector.routeDetectionEnabled = YES;
    }
    return routeDetector.multipleRoutesDetected;
}

void QuayAirPlayStopDetecting(void) {
    routeDetector.routeDetectionEnabled = NO;
    routeDetector = nil;
}

BOOL QuayAirPlayActive(AVPlayer *player) {
    return player.isExternalPlaybackActive;
}

static NSButton *findButton(NSView *view) {
    for (NSView *child in view.subviews) {
        if ([child isKindOfClass:NSButton.class]) return (NSButton *)child;
        NSButton *nested = findButton(child);
        if (nested) return nested;
    }
    return nil;
}

/**
 * Opens the AirPlay menu for [player] under [anchor] (points from the content view's top left, the Compose
 * button's bounds). Main thread. Returns NO when the picker could not be opened.
 */
BOOL QuayAirPlayShowPicker(NSWindow *window, AVPlayer *player, NSRect anchor) {
    NSView *content = window.contentView;
    if (!content || !QuayAirPlaySupported()) return NO;
    if (!pickers) pickers = [NSMapTable weakToStrongObjectsMapTable];
    AVRoutePickerView *picker = [pickers objectForKey:window];
    if (!picker) {
        picker = [[AVRoutePickerView alloc] initWithFrame:NSZeroRect];
        // Present but not seen: the Compose button draws the icon, the picker only anchors its menu.
        picker.alphaValue = 0.011;
        if (!pickerWatcher) pickerWatcher = [QuayRoutePickerWatcher new];
        picker.delegate = pickerWatcher;
        [pickers setObject:picker forKey:window];
    }
    if (player) {
        player.allowsExternalPlayback = YES;
        if ([picker respondsToSelector:@selector(setPlayer:)]) picker.player = player;
    }
    NSRect frame = anchor;
    if (!content.isFlipped) frame.origin.y = NSHeight(content.bounds) - NSMinY(anchor) - NSHeight(anchor);
    picker.frame = frame;
    if (picker.superview != content) [content addSubview:picker positioned:NSWindowAbove relativeTo:nil];
    [content layoutSubtreeIfNeeded];
    NSButton *button = findButton(picker);
    if (!button) return NO;
    [button performClick:nil];
    return YES;
}

/**
 * Opens the AirPlay menu for [player] at the cursor, kept inside the window's content: for a pick that has no button
 * of its own under it (a row of the Connect bar's list, or a video that starts after AirPlay was picked). Main thread.
 */
BOOL QuayAirPlayShowPickerAtMouse(NSWindow *window, AVPlayer *player) {
    NSView *content = window.contentView;
    if (!content) return NO;
    NSRect bounds = content.bounds;
    NSPoint point = [content convertPoint:[window mouseLocationOutsideOfEventStream] fromView:nil];
    CGFloat x = MIN(MAX(point.x, NSMinX(bounds)), NSMaxX(bounds));
    CGFloat y = MIN(MAX(point.y, NSMinY(bounds)), NSMaxY(bounds));
    // QuayAirPlayShowPicker takes the anchor from the content view's top left.
    CGFloat top = content.isFlipped ? y : NSHeight(bounds) - y;
    return QuayAirPlayShowPicker(window, player, NSMakeRect(x - 1, top - 1, 2, 2));
}

/** Drops the window's picker, e.g. when the player closes. */
void QuayAirPlayRelease(NSWindow *window) {
    AVRoutePickerView *picker = [pickers objectForKey:window];
    if (!picker) return;
    picker.player = nil;
    [picker removeFromSuperview];
    [pickers removeObjectForKey:window];
}

#pragma mark - JNI

static JavaVM *jvm;

static JNIEnv *currentEnv(void) {
    JNIEnv *env = NULL;
    if (!jvm) return NULL;
    if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_8) == JNI_OK) return env;
    return (*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&env, NULL) == JNI_OK ? env : NULL;
}

static NSWindow *windowFrom(jlong handle) {
    return (__bridge NSWindow *)(void *)(intptr_t)handle;
}

JNIEXPORT jboolean JNICALL Java_quay_desktop_pip_MacPip_pipSupported(JNIEnv *env, jobject self) {
    return QuayPipSupported();
}

JNIEXPORT jboolean JNICALL Java_quay_desktop_pip_MacPip_airPlaySupported(JNIEnv *env, jobject self) {
    return QuayAirPlaySupported();
}

JNIEXPORT jboolean JNICALL Java_quay_desktop_pip_MacPip_hasPlayer(JNIEnv *env, jobject self, jlong sid) {
    return QuayPipPlayer(sid) != nil;
}

JNIEXPORT void JNICALL Java_quay_desktop_pip_MacPip_prepareSeek(
    JNIEnv *env, jobject self, jlong sid, jdouble bandwidth, jlong positionMs
) {
    onMain(^{
        AVPlayer *player = QuayPipPlayer(sid);
        AVPlayerItem *item = player.currentItem;
        if (!item || bandwidth <= 0) return;
        QuaySeekBandwidth *previous = objc_getAssociatedObject(item, &seekBandwidthKey);
        QuaySeekBandwidth *seek = [QuaySeekBandwidth new];
        seek.previousBandwidth = previous ? previous.previousBandwidth : item.preferredPeakBitRate;
        seek.target = positionMs / 1000.0;
        seek.deadline = CACurrentMediaTime() + 10.0;
        objc_setAssociatedObject(item, &seekBandwidthKey, seek, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        item.preferredPeakBitRate = seek.previousBandwidth > 0 ? MIN(seek.previousBandwidth, bandwidth) : bandwidth;
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 250 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
            checkSeekBandwidth(player, item, seek);
        });
    });
}

JNIEXPORT jboolean JNICALL Java_quay_desktop_pip_MacPip_enter(
    JNIEnv *env, jobject self, jlong handle, jlong sid,
    jdouble x, jdouble y, jdouble width, jdouble height, jboolean playing, jobject listener
) {
    if (![NSThread isMainThread]) return JNI_FALSE;
    AVPlayer *player = QuayPipPlayer(sid);
    if (!player) return JNI_FALSE;
    (*env)->GetJavaVM(env, &jvm);
    jobject callback = (*env)->NewGlobalRef(env, listener);
    jclass type = (*env)->GetObjectClass(env, listener);
    jmethodID method = (*env)->GetMethodID(env, type, "onEvent", "(ID)V");
    BOOL entered = QuayPipEnter(windowFrom(handle), player, NSMakeRect(x, y, width, height), playing,
        ^(int event, double value) {
            JNIEnv *current = currentEnv();
            if (!current) return;
            (*current)->CallVoidMethod(current, callback, method, (jint)event, (jdouble)value);
            if ((*current)->ExceptionCheck(current)) (*current)->ExceptionClear(current);
            if (event == EventDidClose) (*current)->DeleteGlobalRef(current, callback);
        });
    if (!entered) (*env)->DeleteGlobalRef(env, callback);
    return entered;
}

JNIEXPORT void JNICALL Java_quay_desktop_pip_MacPip_exit(JNIEnv *env, jobject self) {
    onMain(^{ QuayPipExit(); });
}

JNIEXPORT void JNICALL Java_quay_desktop_pip_MacPip_setVideoRect(
    JNIEnv *env, jobject self, jdouble x, jdouble y, jdouble width, jdouble height
) {
    onMain(^{ QuayPipSetVideoRect(NSMakeRect(x, y, width, height)); });
}

JNIEXPORT void JNICALL Java_quay_desktop_pip_MacPip_setPlayback(
    JNIEnv *env, jobject self, jboolean playing, jdouble elapsed, jdouble duration, jdouble rate
) {
    onMain(^{ QuayPipSetPlayback(playing, elapsed, duration, rate); });
}

JNIEXPORT jboolean JNICALL Java_quay_desktop_pip_MacPip_airPlayRoutesAvailable(JNIEnv *env, jobject self) {
    if (![NSThread isMainThread]) return JNI_FALSE;
    return QuayAirPlayRoutesAvailable();
}

JNIEXPORT void JNICALL Java_quay_desktop_pip_MacPip_airPlayStopDetecting(JNIEnv *env, jobject self) {
    onMain(^{ QuayAirPlayStopDetecting(); });
}

JNIEXPORT jboolean JNICALL Java_quay_desktop_pip_MacPip_airPlayActive(JNIEnv *env, jobject self, jlong sid) {
    return QuayAirPlayActive(QuayPipPlayer(sid));
}

JNIEXPORT jboolean JNICALL Java_quay_desktop_pip_MacPip_showAirPlayPicker(
    JNIEnv *env, jobject self, jlong handle, jlong sid, jdouble x, jdouble y, jdouble width, jdouble height
) {
    if (![NSThread isMainThread]) return JNI_FALSE;
    return QuayAirPlayShowPicker(windowFrom(handle), QuayPipPlayer(sid), NSMakeRect(x, y, width, height));
}

JNIEXPORT jboolean JNICALL Java_quay_desktop_pip_MacPip_showAirPlayPickerAtMouse(
    JNIEnv *env, jobject self, jlong handle, jlong sid
) {
    if (![NSThread isMainThread]) return JNI_FALSE;
    return QuayAirPlayShowPickerAtMouse(windowFrom(handle), QuayPipPlayer(sid));
}

JNIEXPORT jboolean JNICALL Java_quay_desktop_pip_MacPip_airPlayPickerOpen(JNIEnv *env, jobject self) {
    return QuayAirPlayPickerOpen();
}

JNIEXPORT void JNICALL Java_quay_desktop_pip_MacPip_releaseAirPlay(JNIEnv *env, jobject self, jlong handle) {
    NSWindow *window = windowFrom(handle);
    onMain(^{ QuayAirPlayRelease(window); });
}
