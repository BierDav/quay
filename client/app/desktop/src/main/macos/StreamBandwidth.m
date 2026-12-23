#import <AVFoundation/AVFoundation.h>
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>

// Keeps a stream on Quay's smaller rendition while the larger one would stall it: right after a seek, and once
// requests time out.
//
// AVPlayer gives a segment about as long as it plays to arrive. On a connection that other downloads fill up, that
// passes even for the smaller rendition. AVPlayer then tries the larger one, which needs several times the
// bandwidth, and what it asked for and gave up on still holds up everything after it: playback stands still although
// the connection would do for the smaller rendition.

/** A request that times out with this much still buffered costs nothing yet: AVPlayer may ask again. */
static const double AmpleSeconds = 10.0;

/** How long no request may time out, and how much must be buffered, before the larger rendition is tried again. */
static const double CalmSeconds = 20.0;

@interface QuayBandwidthHold : NSObject
@property (nonatomic) double previousBandwidth;
@property (nonatomic) double target;
@property (nonatomic) CFTimeInterval deadline;
@property (nonatomic) BOOL reachedTarget;
/** When a request last timed out; 0 while none did. */
@property (nonatomic) CFTimeInterval troubledAt;
@end

@implementation QuayBandwidthHold
@end

// Kept on the item it is for, even if the player opens another one.
static char holdKey;

/** Whether [item] can play on for [seconds], or to its end, with what it has loaded. */
static BOOL isBuffered(AVPlayerItem *item, double seconds) {
    CMTime now = item.currentTime;
    for (NSValue *value in item.loadedTimeRanges) {
        CMTimeRange range = value.CMTimeRangeValue;
        if (!CMTimeRangeContainsTime(range, now)) continue;
        double end = CMTimeGetSeconds(CMTimeRangeGetEnd(range));
        return end - CMTimeGetSeconds(now) >= seconds || end >= CMTimeGetSeconds(item.duration) - 1.0;
    }
    return NO;
}

/** Whether playback goes on after the seek [hold] is for, with a buffer built on the smaller rendition. */
static BOOL isSeekDone(AVPlayer *player, AVPlayerItem *item, QuayBandwidthHold *hold) {
    double position = CMTimeGetSeconds(item.currentTime);
    // On a backward seek the old playhead may still be ahead of the target.
    if (position >= hold.target - 2.0 && position <= hold.target + 2.0) hold.reachedTarget = YES;
    BOOL playedOn = hold.reachedTarget && player.timeControlStatus == AVPlayerTimeControlStatusPlaying &&
        position >= hold.target + 6.0;
    return playedOn || player.currentItem != item || CACurrentMediaTime() >= hold.deadline;
}

static void checkHold(AVPlayer *player, AVPlayerItem *item, QuayBandwidthHold *hold) {
    if (objc_getAssociatedObject(item, &holdKey) != hold) return;
    BOOL over = hold.troubledAt > 0
        ? CACurrentMediaTime() - hold.troubledAt >= CalmSeconds && isBuffered(item, CalmSeconds)
        : isSeekDone(player, item, hold);
    if (over || item.status == AVPlayerItemStatusFailed) {
        item.preferredPeakBitRate = hold.previousBandwidth;
        objc_setAssociatedObject(item, &holdKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        return;
    }
    __weak AVPlayer *weakPlayer = player;
    __weak AVPlayerItem *weakItem = item;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 250 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
        AVPlayerItem *current = weakItem;
        if (current) checkHold(weakPlayer, current, hold);
    });
}

/** Holds [item] to [bandwidth] in place of any earlier hold, whose trouble goes on in the returned one. */
static QuayBandwidthHold *replaceHold(AVPlayerItem *item, double bandwidth) {
    QuayBandwidthHold *previous = objc_getAssociatedObject(item, &holdKey);
    QuayBandwidthHold *hold = [QuayBandwidthHold new];
    hold.previousBandwidth = previous ? previous.previousBandwidth : item.preferredPeakBitRate;
    hold.troubledAt = previous.troubledAt;
    objc_setAssociatedObject(item, &holdKey, hold, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    item.preferredPeakBitRate = hold.previousBandwidth > 0 ? MIN(hold.previousBandwidth, bandwidth) : bandwidth;
    return hold;
}

/** Prefers the rendition of [bandwidth] while [player] seeks to [target] seconds. Call it on the main thread. */
void QuayHoldForSeek(AVPlayer *player, double bandwidth, double target) {
    AVPlayerItem *item = player.currentItem;
    if (!item || bandwidth <= 0) return;
    QuayBandwidthHold *hold = replaceHold(item, bandwidth);
    hold.target = target;
    hold.deadline = CACurrentMediaTime() + 10.0;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 250 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
        checkHold(player, item, hold);
    });
}

/**
 * The bandwidth of the smaller of [asset]'s two renditions; 0 for any other stream. One with more, such as a
 * trailer's, has steps in between that AVPlayer takes on its own.
 */
static double smallerOfTwo(AVURLAsset *asset) {
    NSMutableSet<NSNumber *> *rates = [NSMutableSet set];
    for (AVAssetVariant *variant in asset.variants) {
        if (variant.videoAttributes && variant.peakBitRate > 0) [rates addObject:@(variant.peakBitRate)];
    }
    return rates.count == 2 ? [[rates valueForKeyPath:@"@min.self"] doubleValue] : 0;
}

/**
 * Whether a request of [item] just timed out, before (-12889) or after (-15628) its first bytes. Other entries say
 * nothing about the connection, such as -12888 for the playlist of a video still uploading that did not grow yet.
 */
static BOOL justTimedOut(AVPlayerItem *item) {
    for (AVPlayerItemErrorLogEvent *event in item.errorLog.events.reverseObjectEnumerator) {
        if (event.date.timeIntervalSinceNow < -5.0) return NO;
        if (event.errorStatusCode == -12889 || event.errorStatusCode == -15628) return YES;
    }
    return NO;
}

static void holdForTrouble(AVPlayerItem *item) {
    if (!justTimedOut(item)) return;
    QuayBandwidthHold *hold = objc_getAssociatedObject(item, &holdKey);
    if (hold.troubledAt > 0) {
        hold.troubledAt = CACurrentMediaTime();
        return;
    }
    if (isBuffered(item, AmpleSeconds) || ![item.asset isKindOfClass:AVURLAsset.class]) return;
    AVURLAsset *asset = (AVURLAsset *)item.asset;
    [asset loadValuesAsynchronouslyForKeys:@[ @"variants" ] completionHandler:^{
        dispatch_async(dispatch_get_main_queue(), ^{
            if ([asset statusOfValueForKey:@"variants" error:nil] != AVKeyValueStatusLoaded) return;
            double bandwidth = smallerOfTwo(asset);
            if (bandwidth <= 0) return;
            QuayBandwidthHold *next = replaceHold(item, bandwidth);
            next.troubledAt = CACurrentMediaTime();
            checkHold(nil, item, next);
        });
    }];
}

/** Watches every stream this app plays for requests that time out, which AVPlayer notes in the item's error log. */
__attribute__((constructor)) static void watchStreams(void) {
    [NSNotificationCenter.defaultCenter addObserverForName:AVPlayerItemNewErrorLogEntryNotification
                                                    object:nil
                                                     queue:NSOperationQueue.mainQueue
                                                usingBlock:^(NSNotification *note) {
        if ([note.object isKindOfClass:AVPlayerItem.class]) holdForTrouble(note.object);
    }];
}
