#import <AppKit/AppKit.h>
#include <jni.h>

// Lets downloads go on in the background: a process activity keeps App Nap from throttling Quay while it
// downloads, and closing the window hides the app (as Cmd-H does) instead of quitting, so a Dock click brings it
// back.

static id activity;

static void onMain(dispatch_block_t block) {
    if ([NSThread isMainThread]) block(); else dispatch_async(dispatch_get_main_queue(), block);
}

JNIEXPORT void JNICALL Java_quay_desktop_MacBackground_beginDownloading(JNIEnv *env, jobject self) {
    @synchronized ([NSProcessInfo class]) {
        if (activity) return;
        activity = [[NSProcessInfo processInfo] beginActivityWithOptions:NSActivityUserInitiatedAllowingIdleSystemSleep
                                                                  reason:@"Downloading videos"];
    }
}

JNIEXPORT void JNICALL Java_quay_desktop_MacBackground_endDownloading(JNIEnv *env, jobject self) {
    @synchronized ([NSProcessInfo class]) {
        if (!activity) return;
        [[NSProcessInfo processInfo] endActivity:activity];
        activity = nil;
    }
}

JNIEXPORT void JNICALL Java_quay_desktop_MacBackground_hideApp(JNIEnv *env, jobject self) {
    onMain(^{ [NSApp hide:nil]; });
}

JNIEXPORT jboolean JNICALL Java_quay_desktop_MacBackground_isAppHidden(JNIEnv *env, jobject self) {
    __block BOOL hidden = NO;
    if ([NSThread isMainThread]) {
        hidden = [NSApp isHidden];
    } else {
        dispatch_sync(dispatch_get_main_queue(), ^{ hidden = [NSApp isHidden]; });
    }
    return hidden ? JNI_TRUE : JNI_FALSE;
}
