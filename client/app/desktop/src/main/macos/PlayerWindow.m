#import <AppKit/AppKit.h>
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>
#include <jni.h>

// Window chrome for the player: places and fades the traffic lights with the HUD, and shapes the window
// to the movie (animated, aspect-locked) while remembering the size Quay had before, to restore on close.

static const void *SavedFrameKey = &SavedFrameKey;
static const void *SavedMinSizeKey = &SavedMinSizeKey;
static const void *ButtonLayoutKey = &ButtonLayoutKey;
static const void *ButtonAlphaKey = &ButtonAlphaKey;
static const void *ButtonObserversKey = &ButtonObserversKey;
static const void *ButtonOriginsKey = &ButtonOriginsKey;
static const CGFloat MovieMinWidth = 480;
static const CGFloat DefaultButtonSpacing = 20;
/** Half the circle each traffic light draws, and the gap macOS leaves from the last one to the title. */
static const CGFloat TrafficLightRadius = 6;
static const CGFloat TitleGap = 15;

static NSWindow *windowFrom(jlong handle) {
    return (__bridge NSWindow *)(void *)(intptr_t)handle;
}

static void onMain(dispatch_block_t block) {
    if ([NSThread isMainThread]) block(); else dispatch_async(dispatch_get_main_queue(), block);
}

static BOOL isFullscreen(NSWindow *window) {
    return (window.styleMask & NSWindowStyleMaskFullScreen) != 0;
}

static CGFloat pixelRound(NSWindow *window, CGFloat value) {
    CGFloat scale = window.backingScaleFactor > 0 ? window.backingScaleFactor : 1;
    return round(value * scale) / scale;
}

static NSArray<NSButton *> *standardButtons(NSWindow *window) {
    NSMutableArray *buttons = [NSMutableArray array];
    for (NSNumber *kind in @[ @(NSWindowCloseButton), @(NSWindowMiniaturizeButton), @(NSWindowZoomButton) ]) {
        NSButton *button = [window standardWindowButton:kind.unsignedIntegerValue];
        if (button) [buttons addObject:button];
    }
    return buttons;
}

/** Nucleus's own traffic lights, which it keeps inside the window while it is fullscreen. */
static NSView *nucleusFullscreenButtons(NSWindow *window) {
    for (NSView *view in window.contentView.subviews) {
        if ([NSStringFromClass(view.class) isEqualToString:@"NucleusTaoButtonsView"]) return view;
    }
    return nil;
}

// The fullscreen strip. In fullscreen macOS shows the window's title bar under the menu bar when the
// pointer reaches the top: a gray strip with the real traffic lights and the window title. It slides the
// strip in, or on a notched screen fades it and the lights in, and hides it again the same way. Nucleus
// hides the title bar in it, keeping its own lights inside the window instead. Quay wants macOS's strip,
// so it undoes just that and leaves showing and hiding the strip to macOS; the one thing it changes is
// that the title sits just after the lights. Installed once per window, it undoes Nucleus again whenever
// Nucleus hides something. Never touch the alpha of the strip or its lights: macOS hides them with it. Never add window buttons of your own to the window:
// AppKit then reports those as the window's buttons, and Nucleus, which hides the close button's
// grandparent on entering fullscreen to hide the title bar, hides the whole window instead.

@interface QuayStrip : NSObject
@property (weak, nonatomic) NSWindow *window;
@property (strong, nonatomic) NSHashTable *watched;
@property (strong, nonatomic) NSMutableArray *observers;
/**
 * Set once fullscreen has fully arrived. While it is on its way, macOS draws the title bar in the window
 * as an opaque bar over the content, and on the way out Nucleus puts its own chrome back.
 */
@property (nonatomic) BOOL settled;
@end

static const void *StripKey = &StripKey;
static NSArray<NSString *> *const WatchedKeys = @[ @"hidden", @"alphaValue" ];
static BOOL adjustingStrip = NO;

static void applyStrip(NSWindow *window);

@implementation QuayStrip
- (void)observeValueForKeyPath:(NSString *)keyPath ofObject:(id)object change:(NSDictionary *)change context:(void *)context {
    NSWindow *window = self.window;
    if (window) applyStrip(window);
}

/** Re-applies the strip when [view] is shown, hidden or faded, and when it moves if [frames]. */
- (void)watch:(NSView *)view frames:(BOOL)frames {
    if (!view || [self.watched containsObject:view]) return;
    [self.watched addObject:view];
    for (NSString *key in WatchedKeys) [view addObserver:self forKeyPath:key options:0 context:NULL];
    if (!frames) return;
    view.postsFrameChangedNotifications = YES;
    __weak QuayStrip *weakSelf = self;
    [self.observers addObject:[NSNotificationCenter.defaultCenter
        addObserverForName:NSViewFrameDidChangeNotification object:view queue:nil
        usingBlock:^(NSNotification *note) { NSWindow *w = weakSelf.window; if (w) applyStrip(w); }]];
}
@end

static void applyStrip(NSWindow *window) {
    QuayStrip *state = objc_getAssociatedObject(window, StripKey);
    if (adjustingStrip || !state || !state.settled || !isFullscreen(window)) return;
    NSButton *close = [window standardWindowButton:NSWindowCloseButton];
    NSWindow *strip = close.window;
    NSView *titlebar = close.superview.superview;
    if (!strip || strip == window || !titlebar) return;
    adjustingStrip = YES;
    // What Nucleus did to hide the strip; where the strip is and whether it shows is macOS's business.
    titlebar.hidden = NO;
    [state watch:titlebar frames:NO];
    NSView *inWindow = nucleusFullscreenButtons(window);
    inWindow.hidden = YES;
    [state watch:inWindow frames:NO];
    // Nucleus leaves the lights where its taller title bar wanted them; center them and the title in the
    // title bar macOS shows, the title just after the lights as in a window with a toolbar. The title
    // bar moves as a whole when macOS slides it in, so this stays put relative to it.
    NSArray<NSButton *> *buttons = standardButtons(window);
    CGFloat middle = NSMidY(close.superview.bounds);
    CGFloat titleX = pixelRound(window, NSMidX(buttons.lastObject.frame) + TrafficLightRadius + TitleGap);
    for (NSView *view in close.superview.subviews) {
        BOOL button = [buttons containsObject:(NSButton *)view];
        if (!button && ![view isKindOfClass:NSTextField.class]) continue;
        NSPoint origin = NSMakePoint(button ? view.frame.origin.x : titleX,
            pixelRound(window, middle - view.frame.size.height / 2));
        if (!NSEqualPoints(view.frame.origin, origin)) [view setFrameOrigin:origin];
        if (button) view.hidden = NO;
        [state watch:view frames:YES];
    }
    adjustingStrip = NO;
}

static void animateFullscreenTransitions(NSWindow *window);

JNIEXPORT void JNICALL Java_quay_desktop_player_MacPlayerWindow_installFullscreenStrip(
    JNIEnv *env, jobject self, jlong handle
) {
    NSWindow *window = windowFrom(handle);
    onMain(^{
        if (objc_getAssociatedObject(window, StripKey)) return;
        QuayStrip *state = [QuayStrip new];
        state.window = window;
        state.watched = [NSHashTable weakObjectsHashTable];
        state.observers = [NSMutableArray array];
        objc_setAssociatedObject(window, StripKey, state, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        animateFullscreenTransitions(window);
        __weak NSWindow *weakWindow = window;
        NSNotificationCenter *center = NSNotificationCenter.defaultCenter;
        [state.observers addObject:[center addObserverForName:NSWindowWillEnterFullScreenNotification object:window
            queue:nil usingBlock:^(NSNotification *note) {
                state.settled = NO;
                // On the way, macOS draws the title bar across the top of the growing window; the strip
                // takes it over once fullscreen has arrived (see applyStrip).
                [weakWindow standardWindowButton:NSWindowCloseButton].superview.superview.hidden = YES;
            }]];
        [state.observers addObject:[center addObserverForName:NSWindowDidEnterFullScreenNotification object:window
            queue:nil usingBlock:^(NSNotification *note) {
                state.settled = YES;
                applyStrip(weakWindow);
                // Nucleus handles the same notification and may run after this; go again once it has.
                dispatch_async(dispatch_get_main_queue(), ^{ applyStrip(weakWindow); });
            }]];
        [state.observers addObject:[center addObserverForName:NSWindowWillExitFullScreenNotification object:window
            queue:nil usingBlock:^(NSNotification *note) { state.settled = NO; }]];
        [state.observers addObject:[center addObserverForName:NSWindowDidExitFullScreenNotification object:window
            queue:nil usingBlock:^(NSNotification *note) {
                // Back in the window, the title bar holds the traffic lights again.
                [weakWindow standardWindowButton:NSWindowCloseButton].superview.superview.hidden = NO;
            }]];
        state.settled = isFullscreen(window);
        applyStrip(window);
    });
}

/** Distance between neighbouring buttons as AppKit laid them out before the player moved them. */
static CGFloat buttonSpacing(NSWindow *window) {
    NSArray<NSValue *> *origins = objc_getAssociatedObject(window, ButtonOriginsKey);
    if (origins.count >= 2) {
        CGFloat spacing = origins[1].pointValue.x - origins[0].pointValue.x;
        if (spacing > 8 && spacing < 48) return spacing;
    }
    return DefaultButtonSpacing;
}

/** How much further apart than AppKit Quay spreads the traffic lights wherever it places them itself. */
static const CGFloat ButtonSpread = 2;

/** Distance between neighbouring buttons where Quay places them (and lays out around them). */
static CGFloat placedSpacing(NSWindow *window) {
    return buttonSpacing(window) + ButtonSpread;
}

// Traffic-light placement and opacity while the player is open windowed, driven every frame by its HUD
// animation so both move in lockstep. AppKit and Nucleus lay the buttons out again on resizes, so the
// spot is re-applied whenever one moves or changes visibility. Fullscreen hands them to the strip.

static BOOL placingButtons = NO;
static void watchButtons(NSWindow *window, NSArray<NSView *> *views);

static void placeButtons(NSWindow *window) {
    // Moving a button posts a frame change that lands back here; one pass per external layout is enough.
    if (placingButtons) return;
    NSValue *layout = objc_getAssociatedObject(window, ButtonLayoutKey);
    NSNumber *alphaValue = objc_getAssociatedObject(window, ButtonAlphaKey);
    if (!layout || !alphaValue) return;
    // In fullscreen the lights live in the strip (see above).
    if (isFullscreen(window)) return;
    NSArray<NSButton *> *buttons = standardButtons(window);
    NSView *bar = buttons.firstObject.superview;
    if (!bar) return;
    watchButtons(window, buttons);
    placingButtons = YES;
    CGFloat alpha = alphaValue.doubleValue;
    BOOL invisible = alpha <= 0.01; // Invisible buttons must not take clicks.
    // [layout] is the first circle's center: from the window's left edge and from its top.
    NSPoint spot = layout.pointValue;
    CGFloat contentHeight = window.contentView.frame.size.height;
    NSPoint center = [bar convertPoint:NSMakePoint(spot.x, contentHeight - spot.y) fromView:nil];
    CGFloat spacing = placedSpacing(window);
    // Each button goes to its own absolute spot: AppKit and Nucleus move them one at a time, so shifting
    // all three by one button's error would scatter them.
    [buttons enumerateObjectsUsingBlock:^(NSButton *button, NSUInteger i, BOOL *stop) {
        NSSize size = button.frame.size;
        NSPoint origin = NSMakePoint(
            pixelRound(window, center.x + i * spacing - size.width / 2),
            pixelRound(window, center.y - size.height / 2));
        if (!NSEqualPoints(button.frame.origin, origin)) [button setFrameOrigin:origin];
        button.alphaValue = alpha;
        button.hidden = invisible;
    }];
    placingButtons = NO;
}

/** Re-applies the player's spot when AppKit or Nucleus shows, hides or fades a button behind its back. */
@interface QuayButtonWatcher : NSObject
@property (weak, nonatomic) NSWindow *window;
/** Every button watched so far. */
@property (strong, nonatomic) NSHashTable<NSView *> *views;
@end

@implementation QuayButtonWatcher
- (void)observeValueForKeyPath:(NSString *)keyPath ofObject:(id)object change:(NSDictionary *)change context:(void *)context {
    NSWindow *window = self.window;
    if (window) placeButtons(window);
}
@end

static const void *ButtonWatcherKey = &ButtonWatcherKey;

static void watchButtons(NSWindow *window, NSArray<NSView *> *views) {
    QuayButtonWatcher *watcher = objc_getAssociatedObject(window, ButtonWatcherKey);
    NSMutableArray *observers = objc_getAssociatedObject(window, ButtonObserversKey);
    if (!watcher || !observers) return;
    __weak NSWindow *weakWindow = window;
    for (NSView *view in views) {
        if ([watcher.views containsObject:view]) continue;
        [watcher.views addObject:view];
        view.postsFrameChangedNotifications = YES;
        [observers addObject:[NSNotificationCenter.defaultCenter
            addObserverForName:NSViewFrameDidChangeNotification object:view queue:nil
            usingBlock:^(NSNotification *note) { NSWindow *w = weakWindow; if (w) placeButtons(w); }]];
        for (NSString *key in WatchedKeys) [view addObserver:watcher forKeyPath:key options:0 context:NULL];
    }
}

static void placeButtonsSoon(NSWindow *window) {
    placeButtons(window);
    // Nucleus handles the same fullscreen notifications and may run after us; go again once it has.
    __weak NSWindow *weakWindow = window;
    dispatch_async(dispatch_get_main_queue(), ^{ NSWindow *w = weakWindow; if (w) placeButtons(w); });
}

static void observeButtons(NSWindow *window) {
    if (objc_getAssociatedObject(window, ButtonObserversKey)) return;
    NSMutableArray *observers = [NSMutableArray array];
    NSMutableArray *origins = [NSMutableArray array];
    for (NSButton *button in standardButtons(window)) [origins addObject:[NSValue valueWithPoint:button.frame.origin]];
    QuayButtonWatcher *watcher = [QuayButtonWatcher new];
    watcher.window = window;
    watcher.views = [NSHashTable weakObjectsHashTable];
    __weak NSWindow *weakWindow = window;
    // The strip shows the lights in fullscreen, so they go in fully visible, whatever the HUD was doing.
    [observers addObject:[NSNotificationCenter.defaultCenter addObserverForName:NSWindowWillEnterFullScreenNotification
        object:window queue:nil usingBlock:^(NSNotification *note) {
            placingButtons = YES;
            for (NSButton *button in standardButtons(weakWindow)) {
                button.alphaValue = 1;
                button.hidden = NO;
            }
            placingButtons = NO;
        }]];
    [observers addObject:[NSNotificationCenter.defaultCenter addObserverForName:NSWindowDidExitFullScreenNotification
        object:window queue:nil usingBlock:^(NSNotification *note) {
            NSWindow *w = weakWindow;
            if (w) placeButtonsSoon(w);
        }]];
    objc_setAssociatedObject(window, ButtonObserversKey, observers, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    objc_setAssociatedObject(window, ButtonWatcherKey, watcher, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    objc_setAssociatedObject(window, ButtonOriginsKey, origins, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    watchButtons(window, standardButtons(window));
}

JNIEXPORT void JNICALL Java_quay_desktop_player_MacPlayerWindow_placeButtons(
    JNIEnv *env, jobject self, jlong handle, jdouble firstCenterX, jdouble centerFromTop, jdouble alpha
) {
    NSWindow *window = windowFrom(handle);
    onMain(^{
        observeButtons(window);
        objc_setAssociatedObject(window, ButtonLayoutKey,
            [NSValue valueWithPoint:NSMakePoint(firstCenterX, centerFromTop)], OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        objc_setAssociatedObject(window, ButtonAlphaKey, @(alpha), OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        placeButtons(window);
    });
}

/** [button width, button height, spacing] in points, read on the main thread; null elsewhere. */
JNIEXPORT jdoubleArray JNICALL Java_quay_desktop_player_MacPlayerWindow_buttonMetrics(
    JNIEnv *env, jobject self, jlong handle
) {
    if (![NSThread isMainThread]) return NULL;
    NSWindow *window = windowFrom(handle);
    observeButtons(window);
    NSButton *first = standardButtons(window).firstObject;
    if (!first) return NULL;
    jdouble values[3] = { first.frame.size.width, first.frame.size.height, placedSpacing(window) };
    jdoubleArray metrics = (*env)->NewDoubleArray(env, 3);
    if (metrics) (*env)->SetDoubleArrayRegion(env, metrics, 0, 3, values);
    return metrics;
}

JNIEXPORT void JNICALL Java_quay_desktop_player_MacPlayerWindow_releaseButtons(
    JNIEnv *env, jobject self, jlong handle
) {
    NSWindow *window = windowFrom(handle);
    onMain(^{
        for (id observer in objc_getAssociatedObject(window, ButtonObserversKey)) {
            [NSNotificationCenter.defaultCenter removeObserver:observer];
        }
        QuayButtonWatcher *watcher = objc_getAssociatedObject(window, ButtonWatcherKey);
        for (NSView *view in watcher.views.allObjects) {
            for (NSString *key in WatchedKeys) [view removeObserver:watcher forKeyPath:key];
        }
        objc_setAssociatedObject(window, ButtonWatcherKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        NSArray<NSValue *> *origins = objc_getAssociatedObject(window, ButtonOriginsKey);
        objc_setAssociatedObject(window, ButtonObserversKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        objc_setAssociatedObject(window, ButtonOriginsKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        objc_setAssociatedObject(window, ButtonLayoutKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        objc_setAssociatedObject(window, ButtonAlphaKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        // In fullscreen they were handed back on the way in already.
        if (isFullscreen(window)) return;
        [standardButtons(window) enumerateObjectsUsingBlock:^(NSButton *button, NSUInteger i, BOOL *stop) {
            if (i < origins.count) [button setFrameOrigin:origins[i].pointValue];
            button.alphaValue = 1;
            button.hidden = NO;
        }];
    });
}

JNIEXPORT void JNICALL Java_quay_desktop_player_MacPlayerWindow_hideCursorUntilMouseMoves(
    JNIEnv *env, jobject self
) {
    onMain(^{ [NSCursor setHiddenUntilMouseMoves:YES]; });
}

JNIEXPORT void JNICALL Java_quay_desktop_player_MacPlayerWindow_holdCursorHidden(
    JNIEnv *env, jobject self, jboolean hold
) {
    onMain(^{
        // A counted hide, which the fullscreen animation doesn't undo the way it undoes a hide until moved.
        static BOOL holding;
        if (hold == holding) return;
        holding = hold;
        if (hold) [NSCursor hide]; else [NSCursor unhide];
    });
}

static void animate(NSTimeInterval duration, void (^changes)(void), void (^completion)(void)) {
    [NSAnimationContext runAnimationGroup:^(NSAnimationContext *context) {
        context.duration = duration;
        context.allowsImplicitAnimation = YES;
        context.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseInEaseOut];
        changes();
    } completionHandler:completion];
}

/** Content size for [aspect] that keeps the current width where the screen allows it. */
static NSRect movieFrame(NSWindow *window, CGFloat aspect) {
    NSRect content = [window contentRectForFrameRect:window.frame];
    NSRect visible = (window.screen ?: NSScreen.mainScreen).visibleFrame;
    CGFloat width = content.size.width;
    CGFloat height = round(width / aspect);
    if (height > visible.size.height) {
        height = visible.size.height;
        width = round(height * aspect);
    }
    if (width > visible.size.width) {
        width = visible.size.width;
        height = round(width / aspect);
    }
    NSRect target = NSMakeRect(NSMidX(content) - width / 2, NSMidY(content) - height / 2, width, height);
    target.origin.x = MAX(NSMinX(visible), MIN(target.origin.x, NSMaxX(visible) - width));
    target.origin.y = MAX(NSMinY(visible), MIN(target.origin.y, NSMaxY(visible) - height));
    return [window frameRectForContentRect:target];
}

static const void *PendingAspectKey = &PendingAspectKey;
static const void *PendingRestoreKey = &PendingRestoreKey;

static void enterMovieMode(NSWindow *window, CGFloat aspect) {
    if (aspect <= 0) return;
    // A new movie takes over the size a closed one would have restored after fullscreen.
    objc_setAssociatedObject(window, PendingRestoreKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    if (isFullscreen(window)) {
        // Asked while fullscreen is on its way out: shape the window once it is a window again.
        BOOL waiting = objc_getAssociatedObject(window, PendingAspectKey) != nil;
        objc_setAssociatedObject(window, PendingAspectKey, @(aspect), OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        if (waiting) return;
        __weak NSWindow *weakWindow = window;
        __block id observer = [NSNotificationCenter.defaultCenter addObserverForName:NSWindowDidExitFullScreenNotification
            object:window queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *note) {
                [NSNotificationCenter.defaultCenter removeObserver:observer];
                NSWindow *w = weakWindow;
                NSNumber *pending = objc_getAssociatedObject(w, PendingAspectKey);
                objc_setAssociatedObject(w, PendingAspectKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
                if (w && pending) enterMovieMode(w, pending.doubleValue);
            }];
        return;
    }
    if (!objc_getAssociatedObject(window, SavedFrameKey)) {
        objc_setAssociatedObject(window, SavedFrameKey, [NSValue valueWithRect:window.frame],
            OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        objc_setAssociatedObject(window, SavedMinSizeKey, [NSValue valueWithSize:window.contentMinSize],
            OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    }
    // Quay's normal minimum would fight a wide movie's aspect ratio.
    window.contentMinSize = NSMakeSize(MovieMinWidth, round(MovieMinWidth / aspect));
    NSRect target = movieFrame(window, aspect);
    animate(0.35, ^{ [window.animator setFrame:target display:YES]; }, ^{
        window.contentAspectRatio = NSMakeSize(aspect * 1000, 1000);
    });
}

JNIEXPORT void JNICALL Java_quay_desktop_player_MacPlayerWindow_enterMovieMode(
    JNIEnv *env, jobject self, jlong handle, jdouble aspect
) {
    NSWindow *window = windowFrom(handle);
    onMain(^{ enterMovieMode(window, aspect); });
}

/**
 * A frame of [size] where the movie stood in [from]: centred on it, as [movieFrame] centred the movie on the window,
 * and kept on the screen. Leaving a movie gives Quay back its size, never its old place, so a window moved while
 * the movie played stays where it was moved.
 */
static NSRect resizedInPlace(NSWindow *window, NSRect from, NSSize size) {
    NSRect visible = (window.screen ?: NSScreen.mainScreen).visibleFrame;
    NSRect target = NSMakeRect(round(NSMidX(from) - size.width / 2), round(NSMidY(from) - size.height / 2),
        size.width, size.height);
    target.origin.x = MAX(NSMinX(visible), MIN(target.origin.x, NSMaxX(visible) - size.width));
    // Taller than this screen: keep the title bar on it rather than the bottom edge.
    target.origin.y = MIN(MAX(NSMinY(visible), target.origin.y), NSMaxY(visible) - size.height);
    return target;
}

/** Animates back to the size [enterMovieMode] remembered, where the window is now, and drops the movie's minimum. */
static void restoreWindowSize(NSWindow *window) {
    NSValue *frame = objc_getAssociatedObject(window, SavedFrameKey);
    NSValue *minSize = objc_getAssociatedObject(window, SavedMinSizeKey);
    if (!frame) return;
    objc_setAssociatedObject(window, SavedFrameKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    objc_setAssociatedObject(window, SavedMinSizeKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    NSRect target = resizedInPlace(window, window.frame, frame.rectValue.size);
    animate(0.35, ^{ [window.animator setFrame:target display:YES]; }, ^{
        window.contentMinSize = minSize.sizeValue;
    });
}

JNIEXPORT void JNICALL Java_quay_desktop_player_MacPlayerWindow_exitMovieMode(
    JNIEnv *env, jobject self, jlong handle
) {
    NSWindow *window = windowFrom(handle);
    onMain(^{
        objc_setAssociatedObject(window, PendingAspectKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        if (!objc_getAssociatedObject(window, SavedFrameKey)) return;
        // Setting resize increments clears the aspect-ratio lock.
        window.contentResizeIncrements = NSMakeSize(1, 1);
        if (!isFullscreen(window)) {
            restoreWindowSize(window);
            return;
        }
        // Leaving fullscreen would bring back the movie's shape; restore Quay's own size once it has.
        if (objc_getAssociatedObject(window, PendingRestoreKey)) return;
        objc_setAssociatedObject(window, PendingRestoreKey, @YES, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        __weak NSWindow *weakWindow = window;
        __block id observer = [NSNotificationCenter.defaultCenter addObserverForName:NSWindowDidExitFullScreenNotification
            object:window queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *note) {
                [NSNotificationCenter.defaultCenter removeObserver:observer];
                NSWindow *w = weakWindow;
                if (!w || !objc_getAssociatedObject(w, PendingRestoreKey)) return;
                objc_setAssociatedObject(w, PendingRestoreKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
                restoreWindowSize(w);
            }];
    });
}

// Fullscreen transitions. macOS animates them with a snapshot of the window that it stretches from the
// old size to the new one, which looks wrong with a playing video and leaves the layout jumping at the
// end. Like IINA, Quay animates the window itself instead, so its content lays out live all the way.
// tao owns the window delegate AppKit asks for this, so Quay adds the methods to the delegate's class.
// Compose animates the fullscreen margins with the same duration and curve (FullscreenMotion).

static const void *WindowedFrameKey = &WindowedFrameKey;

/** Where macOS puts a fullscreen window: the whole screen, below the camera housing if there is one. */
static NSRect fullscreenFrame(NSScreen *screen) {
    NSRect frame = screen.frame;
    if (@available(macOS 12.0, *)) frame.size.height -= screen.safeAreaInsets.top;
    return frame;
}

static void addDelegateMethod(Class cls, SEL selector, id block, const char *types) {
    // A delegate that animates fullscreen itself keeps its own animation.
    if (class_getInstanceMethod(cls, selector)) return;
    class_addMethod(cls, selector, imp_implementationWithBlock(block), types);
}

static void animateFullscreenTransitions(NSWindow *window) {
    static NSMutableSet<Class> *patched;
    id delegate = window.delegate;
    if (!delegate) return;
    Class cls = [delegate class];
    if (!patched) patched = [NSMutableSet set];
    if ([patched containsObject:cls]) return;
    [patched addObject:cls];
    NSArray *(^ownWindow)(id, NSWindow *) = ^NSArray *(id me, NSWindow *w) { return @[ w ]; };
    addDelegateMethod(cls, @selector(customWindowsToEnterFullScreenForWindow:), ownWindow, "@@:@");
    addDelegateMethod(cls, @selector(customWindowsToExitFullScreenForWindow:), ownWindow, "@@:@");
    addDelegateMethod(cls, @selector(window:startCustomAnimationToEnterFullScreenWithDuration:),
        ^(id me, NSWindow *w, NSTimeInterval duration) {
            objc_setAssociatedObject(w, WindowedFrameKey, [NSValue valueWithRect:w.frame], OBJC_ASSOCIATION_RETAIN_NONATOMIC);
            NSRect target = fullscreenFrame(w.screen ?: NSScreen.mainScreen);
            animate(duration, ^{ [w.animator setFrame:target display:YES]; }, nil);
        }, "v@:@d");
    addDelegateMethod(cls, @selector(window:startCustomAnimationToExitFullScreenWithDuration:),
        ^(id me, NSWindow *w, NSTimeInterval duration) {
            NSValue *windowed = objc_getAssociatedObject(w, WindowedFrameKey);
            objc_setAssociatedObject(w, WindowedFrameKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
            NSRect target = windowed ? windowed.rectValue : w.frame;
            // A movie closed in fullscreen: head straight for the size it took over, not the movie's, where the
            // movie's window stood.
            NSValue *saved = objc_getAssociatedObject(w, SavedFrameKey);
            NSValue *minSize = objc_getAssociatedObject(w, SavedMinSizeKey);
            BOOL restoring = objc_getAssociatedObject(w, PendingRestoreKey) && saved;
            if (restoring) {
                target = resizedInPlace(w, target, saved.rectValue.size);
                objc_setAssociatedObject(w, PendingRestoreKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
                objc_setAssociatedObject(w, SavedFrameKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
                objc_setAssociatedObject(w, SavedMinSizeKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
            }
            animate(duration, ^{ [w.animator setFrame:target display:YES]; }, ^{
                if (restoring) w.contentMinSize = minSize.sizeValue;
            });
        }, "v@:@d");
}

/**
 * What listens to a window's fullscreen transitions, by the window's handle. It is kept here rather than on the
 * window: a player closes along with its window, so unwatchFullscreen may come once the window is gone.
 */
static NSMutableDictionary<NSNumber *, NSArray *> *fullscreenWatches(void) {
    static NSMutableDictionary *watches;
    static dispatch_once_t once;
    dispatch_once(&once, ^{ watches = [NSMutableDictionary dictionary]; });
    return watches;
}

/** Ends what watches the window that [handle] was, which is only a number here. On the main thread. */
static void endFullscreenWatch(JavaVM *jvm, jlong handle) {
    for (id observer in fullscreenWatches()[@(handle)]) {
        if ([observer isKindOfClass:NSValue.class]) {
            JNIEnv *env = NULL;
            if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_8) == JNI_OK ||
                (*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&env, NULL) == JNI_OK) {
                (*env)->DeleteGlobalRef(env, (jobject)[observer pointerValue]);
            }
        } else {
            [NSNotificationCenter.defaultCenter removeObserver:observer];
        }
    }
    [fullscreenWatches() removeObjectForKey:@(handle)];
}

/** Tells [listener] where the window is headed as soon as a fullscreen transition starts, and when it ends. */
JNIEXPORT void JNICALL Java_quay_desktop_player_MacPlayerWindow_watchFullscreen(
    JNIEnv *env, jobject self, jlong handle, jobject listener
) {
    NSWindow *window = windowFrom(handle);
    JavaVM *jvm = NULL;
    (*env)->GetJavaVM(env, &jvm);
    jobject target = (*env)->NewGlobalRef(env, listener);
    jmethodID method = (*env)->GetMethodID(env, (*env)->GetObjectClass(env, listener), "onTransition", "(ZZ)V");
    onMain(^{
        NSMutableArray *observers = [NSMutableArray array];
        NSDictionary *names = @{
            NSWindowWillEnterFullScreenNotification: @[ @YES, @NO ],
            NSWindowWillExitFullScreenNotification: @[ @NO, @NO ],
            NSWindowDidEnterFullScreenNotification: @[ @YES, @YES ],
            NSWindowDidExitFullScreenNotification: @[ @NO, @YES ],
        };
        for (NSNotificationName name in names) {
            jboolean entering = [names[name][0] boolValue];
            jboolean finished = [names[name][1] boolValue];
            [observers addObject:[NSNotificationCenter.defaultCenter addObserverForName:name object:window
                queue:nil usingBlock:^(NSNotification *note) {
                    JNIEnv *callEnv = NULL;
                    if ((*jvm)->GetEnv(jvm, (void **)&callEnv, JNI_VERSION_1_8) != JNI_OK &&
                        (*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&callEnv, NULL) != JNI_OK) return;
                    (*callEnv)->CallVoidMethod(callEnv, target, method, entering, finished);
                    if ((*callEnv)->ExceptionCheck(callEnv)) (*callEnv)->ExceptionClear(callEnv);
                }]];
        }
        // The global reference goes with the observers when the player stops watching.
        [observers addObject:[NSValue valueWithPointer:target]];
        endFullscreenWatch(jvm, handle);
        fullscreenWatches()[@(handle)] = observers;
    });
}

JNIEXPORT void JNICALL Java_quay_desktop_player_MacPlayerWindow_unwatchFullscreen(
    JNIEnv *env, jobject self, jlong handle
) {
    JavaVM *jvm = NULL;
    (*env)->GetJavaVM(env, &jvm);
    onMain(^{ endFullscreenWatch(jvm, handle); });
}
