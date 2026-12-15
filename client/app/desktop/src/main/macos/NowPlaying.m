#import <AppKit/AppKit.h>
#import <MediaPlayer/MediaPlayer.h>
#include <jni.h>

// macOS Now Playing for the player: what Control Center and the menu bar show (title, artwork, progress,
// playing or paused), and the media keys, AirPods and Control Center buttons, forwarded to Kotlin.

enum {
    CommandPlay = 0,
    CommandPause = 1,
    CommandToggle = 2,
    CommandSkipForward = 3,
    CommandSkipBackward = 4,
    CommandSeek = 5,
};

static const double SkipInterval = 10;

static JavaVM *jvm;
static jobject listener;
static jmethodID onCommand;
static NSMutableArray *targets;
static NSString *artworkUrl;
static MPMediaItemArtwork *artwork;

static void onMain(dispatch_block_t block) {
    if ([NSThread isMainThread]) block(); else dispatch_async(dispatch_get_main_queue(), block);
}

static NSString *string(JNIEnv *env, jstring value) {
    if (!value) return nil;
    const char *chars = (*env)->GetStringUTFChars(env, value, NULL);
    NSString *result = chars ? [NSString stringWithUTF8String:chars] : nil;
    if (chars) (*env)->ReleaseStringUTFChars(env, value, chars);
    return result;
}

/** The JNI environment of the current thread, attaching it to the JVM if it is not yet. */
static JNIEnv *currentEnv(void) {
    JNIEnv *env = NULL;
    if (!jvm) return NULL;
    if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_8) == JNI_OK) return env;
    return (*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&env, NULL) == JNI_OK ? env : NULL;
}

static void releaseListener(void) {
    JNIEnv *env = currentEnv();
    if (listener && env) (*env)->DeleteGlobalRef(env, listener);
    listener = NULL;
}

static MPRemoteCommandHandlerStatus sendCommand(int command, double value) {
    JNIEnv *env = currentEnv();
    if (!env || !listener) return MPRemoteCommandHandlerStatusCommandFailed;
    (*env)->CallVoidMethod(env, listener, onCommand, (jint)command, (jdouble)value);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return MPRemoteCommandHandlerStatusCommandFailed;
    }
    return MPRemoteCommandHandlerStatusSuccess;
}

static void handle(MPRemoteCommand *command, int code) {
    command.enabled = YES;
    [targets addObject:@[ command, [command addTargetWithHandler:^(MPRemoteCommandEvent *event) {
        return sendCommand(code, 0);
    }] ]];
}

static void removeTargets(void) {
    for (NSArray *pair in targets) {
        MPRemoteCommand *command = pair[0];
        [command removeTarget:pair[1]];
        command.enabled = NO;
    }
    [targets removeAllObjects];
}

JNIEXPORT void JNICALL Java_quay_desktop_player_MacNowPlaying_start(JNIEnv *env, jobject self, jobject callback) {
    (*env)->GetJavaVM(env, &jvm);
    jobject global = (*env)->NewGlobalRef(env, callback);
    jclass type = (*env)->GetObjectClass(env, callback);
    jmethodID method = (*env)->GetMethodID(env, type, "onCommand", "(ID)V");
    onMain(^{
        releaseListener();
        listener = global;
        onCommand = method;
        if (!targets) targets = [NSMutableArray array];
        removeTargets();
        MPRemoteCommandCenter *center = MPRemoteCommandCenter.sharedCommandCenter;
        handle(center.playCommand, CommandPlay);
        handle(center.pauseCommand, CommandPause);
        handle(center.togglePlayPauseCommand, CommandToggle);
        center.skipForwardCommand.preferredIntervals = @[ @(SkipInterval) ];
        center.skipBackwardCommand.preferredIntervals = @[ @(SkipInterval) ];
        handle(center.skipForwardCommand, CommandSkipForward);
        handle(center.skipBackwardCommand, CommandSkipBackward);
        center.changePlaybackPositionCommand.enabled = YES;
        [targets addObject:@[ center.changePlaybackPositionCommand,
            [center.changePlaybackPositionCommand addTargetWithHandler:^(MPRemoteCommandEvent *event) {
                return sendCommand(CommandSeek, ((MPChangePlaybackPositionCommandEvent *)event).positionTime);
            }] ]];
    });
}

static void loadArtwork(NSString *url) {
    if ([url isEqualToString:artworkUrl]) return;
    artworkUrl = url;
    artwork = nil;
    if (!url) return;
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
        NSImage *image = [[NSImage alloc] initWithContentsOfURL:[NSURL URLWithString:url]];
        if (!image) return;
        dispatch_async(dispatch_get_main_queue(), ^{
            if (![url isEqualToString:artworkUrl]) return;
            artwork = [[MPMediaItemArtwork alloc] initWithBoundsSize:image.size requestHandler:^(CGSize size) {
                return image;
            }];
            NSMutableDictionary *info = [MPNowPlayingInfoCenter.defaultCenter.nowPlayingInfo mutableCopy];
            if (!info) return;
            info[MPMediaItemPropertyArtwork] = artwork;
            MPNowPlayingInfoCenter.defaultCenter.nowPlayingInfo = info;
        });
    });
}

JNIEXPORT void JNICALL Java_quay_desktop_player_MacNowPlaying_update(
    JNIEnv *env, jobject self, jstring jtitle, jstring jartist, jstring jartwork,
    jdouble duration, jdouble elapsed, jboolean playing
) {
    NSString *title = string(env, jtitle);
    NSString *artist = string(env, jartist);
    NSString *artworkLink = string(env, jartwork);
    onMain(^{
        loadArtwork(artworkLink);
        NSMutableDictionary *info = [NSMutableDictionary dictionary];
        info[MPMediaItemPropertyTitle] = title ?: @"";
        if (artist) info[MPMediaItemPropertyArtist] = artist;
        info[MPNowPlayingInfoPropertyMediaType] = @(MPNowPlayingInfoMediaTypeVideo);
        if (duration > 0) info[MPMediaItemPropertyPlaybackDuration] = @(duration);
        info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = @(elapsed);
        // With the rate, macOS advances the elapsed time on its own between updates.
        info[MPNowPlayingInfoPropertyPlaybackRate] = @(playing ? 1.0 : 0.0);
        info[MPNowPlayingInfoPropertyDefaultPlaybackRate] = @1.0;
        if (artwork) info[MPMediaItemPropertyArtwork] = artwork;
        MPNowPlayingInfoCenter *center = MPNowPlayingInfoCenter.defaultCenter;
        center.nowPlayingInfo = info;
        center.playbackState = playing ? MPNowPlayingPlaybackStatePlaying : MPNowPlayingPlaybackStatePaused;
    });
}

JNIEXPORT void JNICALL Java_quay_desktop_player_MacNowPlaying_stop(JNIEnv *env, jobject self) {
    onMain(^{
        removeTargets();
        MPNowPlayingInfoCenter *center = MPNowPlayingInfoCenter.defaultCenter;
        center.playbackState = MPNowPlayingPlaybackStateStopped;
        center.nowPlayingInfo = nil;
        artworkUrl = nil;
        artwork = nil;
        releaseListener();
    });
}
