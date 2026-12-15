#import <AppKit/AppKit.h>
#include <dlfcn.h>
#include <jni.h>
#include <math.h>

enum { Began = 1, Ended, Cancelled, Changed };
enum { Pass = 0, Click = 2, SoftTick = 3 };

// Match Prism's low pull ticks on Macs with a haptic trackpad. AppKit supplies
// fixed-strength feedback when the actuator API is absent or unavailable.
static CFTypeRef openBuiltInActuator(void *framework) {
    CFArrayRef (*listDevices)(void) = dlsym(framework, "MTDeviceCreateList");
    bool (*isBuiltIn)(CFTypeRef) = dlsym(framework, "MTDeviceIsBuiltIn");
    int32_t (*getID)(CFTypeRef, uint64_t *) = dlsym(framework, "MTDeviceGetDeviceID");
    CFTypeRef (*makeActuator)(uint64_t) = dlsym(framework, "MTActuatorCreateFromDeviceID");
    int32_t (*openActuator)(CFTypeRef) = dlsym(framework, "MTActuatorOpen");
    if (!listDevices || !isBuiltIn || !getID || !makeActuator || !openActuator) return NULL;
    NSArray *devices = CFBridgingRelease(listDevices());
    for (id object in devices) {
        CFTypeRef device = (__bridge CFTypeRef)object;
        uint64_t identifier;
        if (!isBuiltIn(device) || getID(device, &identifier) != 0) continue;
        CFTypeRef actuator = makeActuator(identifier);
        if (actuator && openActuator(actuator) == 0) return actuator;
        if (actuator) CFRelease(actuator);
    }
    return NULL;
}

@interface QuayTrackpadMonitor : NSObject
@property (strong) id scrollMonitor;
@property (strong) id resignObserver;
@property (assign) jobject input;
@property (assign) void *hapticFramework;
@property (assign) CFTypeRef actuator;
- (void)playHaptic:(int)code;
@end

@implementation QuayTrackpadMonitor
- (void)playHaptic:(int)code {
    if (!_hapticFramework) {
        _hapticFramework = dlopen("/System/Library/PrivateFrameworks/MultitouchSupport.framework/MultitouchSupport", RTLD_NOW | RTLD_LOCAL);
        if (_hapticFramework) _actuator = openBuiltInActuator(_hapticFramework);
    }
    BOOL click = code == Click;
    double progress = (code - SoftTick) / 100.0;
    double strength = click ? 0.7 : -0.2 + 0.2 * pow(fmax(0, progress), 1.427);
    if (_actuator) {
        int32_t (*actuate)(CFTypeRef, int32_t, uint32_t, float, float) = dlsym(_hapticFramework, "MTActuatorActuate");
        float parameter = (float)(12.0 * pow(0.3 / 12.0, strength));
        if (actuate && actuate(_actuator, click ? 6 : 3, 0, 0, parameter) == 0) return;
    }
    if (click || progress >= 0.15) {
        [NSHapticFeedbackManager.defaultPerformer performFeedbackPattern:
            click ? NSHapticFeedbackPatternGeneric : NSHapticFeedbackPatternAlignment
            performanceTime:NSHapticFeedbackPerformanceTimeNow];
    }
}

- (void)dealloc {
    if (_actuator) {
        int32_t (*closeActuator)(CFTypeRef) = dlsym(_hapticFramework, "MTActuatorClose");
        if (closeActuator) closeActuator(_actuator);
        CFRelease(_actuator);
    }
    if (_hapticFramework) dlclose(_hapticFramework);
}
@end

JNIEXPORT jlong JNICALL Java_quay_desktop_MacTrackpadBack_install(
    JNIEnv *env, jobject self, jlong windowHandle, jobject input
) {
    if (![NSThread isMainThread]) return 0;
    NSWindow *window = (__bridge NSWindow *)(void *)(intptr_t)windowHandle;
    QuayTrackpadMonitor *monitor = [QuayTrackpadMonitor new];
    jobject receiver = (*env)->NewGlobalRef(env, input);
    jclass inputClass = (*env)->GetObjectClass(env, input);
    jmethodID onScroll = (*env)->GetMethodID(env, inputClass, "onScroll", "(IFFF)I");
    jmethodID onBackButton = (*env)->GetMethodID(env, inputClass, "onBackButton", "(Z)Z");
    (*env)->DeleteLocalRef(env, inputClass);
    monitor.input = receiver;
    __weak QuayTrackpadMonitor *haptics = monitor;
    __block BOOL captured = NO;
    NSEventMask mask = NSEventMaskScrollWheel | NSEventMaskOtherMouseDown | NSEventMaskOtherMouseUp;
    monitor.scrollMonitor = [NSEvent addLocalMonitorForEventsMatchingMask:mask
        handler:^NSEvent *(NSEvent *event) {
            if (event.window != window) return event;
            if (event.type != NSEventTypeScrollWheel) {
                if (event.buttonNumber != 3) return event;
                jboolean pressed = event.type == NSEventTypeOtherMouseDown;
                return (*env)->CallBooleanMethod(env, receiver, onBackButton, pressed) ? nil : event;
            }
            if (event.momentumPhase != NSEventPhaseNone) return captured ? nil : event;
            if (!event.hasPreciseScrollingDeltas) return event;

            int phase;
            switch (event.phase) {
                case NSEventPhaseBegan: captured = NO; phase = Began; break;
                case NSEventPhaseChanged: phase = Changed; break;
                case NSEventPhaseEnded: phase = Ended; break;
                case NSEventPhaseCancelled: phase = Cancelled; break;
                default: return event;
            }
            // Follow the physical swipe in either macOS scroll direction setting.
            float direction = event.isDirectionInvertedFromDevice ? 1.f : -1.f;
            jint handled = (*env)->CallIntMethod(env, receiver, onScroll, phase,
                (jfloat)event.locationInWindow.x, (jfloat)event.scrollingDeltaX * direction,
                (jfloat)event.scrollingDeltaY);
            if (handled >= Click) [haptics playHaptic:handled];
            captured = captured || handled != Pass;
            return captured ? nil : event;
        }];
    monitor.resignObserver = [NSNotificationCenter.defaultCenter addObserverForName:NSWindowDidResignKeyNotification
        object:window queue:nil usingBlock:^(NSNotification *notification) {
            (*env)->CallIntMethod(env, receiver, onScroll, Cancelled, 0.f, 0.f, 0.f);
        }];
    return (jlong)(intptr_t)(__bridge_retained void *)monitor;
}

JNIEXPORT void JNICALL Java_quay_desktop_MacTrackpadBack_remove(JNIEnv *env, jobject self, jlong handle) {
    QuayTrackpadMonitor *monitor = (__bridge_transfer QuayTrackpadMonitor *)(void *)(intptr_t)handle;
    [NSEvent removeMonitor:monitor.scrollMonitor];
    [NSNotificationCenter.defaultCenter removeObserver:monitor.resignObserver];
    (*env)->DeleteGlobalRef(env, monitor.input);
}
