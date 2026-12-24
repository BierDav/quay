/*
 * Whether the browser player asks the server for surround sound, and how hls.js is set up; WebPlayer.kt calls it.
 * hls.js keeps to the codecs it starts a stream with, so the sound is settled when a stream opens, from what hls.js
 * measured of the streams before it.
 */

/** The bandwidth hls.js last measured, in bits a second. A TV on a slow connection remembers it over a restart. */
const BANDWIDTH = 'quay.stream-bandwidth';
/** What the server keeps surround sound in. A film may have a track in each. */
const TYPES = ['audio/mp4; codecs="ec-3"', 'audio/mp4; codecs="ac-3"'];
/** Seconds without a picture that hls.js skips by itself. */
const GAP = 0.5;
/** Seconds of the film that must be buffered before hls.js goes by average bandwidths. It loads 30 ahead in 1080p. */
const AMPLE = 20;

let following = null;
/** The browser said it plays surround sound, and then did not. */
let failed = false;

function stored() {
    try {
        return Number(localStorage.getItem(BANDWIDTH)) || 0;
    } catch {
        return 0; // A private window may refuse storage.
    }
}

function store(bandwidth) {
    try {
        localStorage.setItem(BANDWIDTH, String(Math.round(bandwidth)));
    } catch {
        // The next stream opens as if nothing was measured.
    }
}

/**
 * What to ask for in the master playlist's address: hls.js needs a single audio group with only codecs it can play, over
 * a connection that reaches `bandwidth` or was never measured. A browser without Media Source Extensions plays HLS
 * itself, which nothing measures, so it gets stereo.
 */
export function sound(bandwidth) {
    const measured = stored();
    const source = globalThis.ManagedMediaSource ?? globalThis.MediaSource;
    if (failed || !source || (measured > 0 && measured < bandwidth)) return '';
    const [eac3, ac3] = TYPES.map((type) => source.isTypeSupported(type));
    if (eac3 && ac3) return 'only';
    if (eac3) return 'eac3';
    return ac3 ? 'ac3' : '';
}

/**
 * Waits for the picture where only sound is loaded, as after a change of resolution or over a slow connection. The
 * player draws its video from an element that isn't on the page, and of such a one Chrome plays the sound on over a
 * still picture. A seek to where it is has it wait for both.
 */
function waitForPicture(video) {
    const { buffered, currentTime, duration, readyState } = video;
    if (video.seeking || readyState < video.HAVE_FUTURE_DATA || duration - currentTime < GAP) return;
    for (let i = 0; i < buffered.length; i++) {
        if (buffered.start(i) - GAP <= currentTime && currentTime < buffered.end(i)) return;
    }
    video.currentTime = currentTime;
}

/** Notes what every hls.js player in the page measures from now on, and whether surround sound fails in it. */
export function follow() {
    following ??= import('hls.js').then(({ default: Hls }) => {
        // A resolution picked by hand stays after a request that failed; hls.js would go back to picking it itself.
        Hls.DefaultConfig.preserveManualLevelOnError = true;
        const Abr = Hls.DefaultConfig.abrController;
        Hls.DefaultConfig.abrController = class extends Abr {
            constructor(hls) {
                super(hls);
                hls.on(Hls.Events.MEDIA_ATTACHED, (event, { media }) => {
                    media.ontimeupdate = () => waitForPicture(media);
                });
                hls.on(Hls.Events.FRAG_BUFFERED, () => {
                    const bandwidth = hls.bandwidthEstimate;
                    // Until it has measured enough, it is what hls.js assumes of any connection.
                    if (bandwidth > 0 && bandwidth !== hls.config.abrEwmaDefaultEstimate) store(bandwidth);
                });
                hls.on(Hls.Events.ERROR, (event, data) => {
                    const surround = hls.url?.includes('surround=');
                    if (data.fatal && data.type === Hls.ErrorTypes.MEDIA_ERROR && surround) failed = true;
                });
            }

            /**
             * Picks a level by its peak bandwidth until AMPLE seconds are buffered, and only then by its average.
             * hls.js does so once twice the last segment is buffered, unless it may stall for a moment (`stall`, in
             * seconds). That is 4 seconds after a 720p segment, but one of the full picture can last 10 and take longer
             * to load.
             *
             * Buffer and bandwidth count in seconds of the film here, as hls.js leaves out that a film played faster
             * takes more bandwidth: double speed is like normal speed on half the connection.
             *
             * This is not part of hls.js's API: compare it with the source of a new version before changing to that.
             */
            findBestLevel(bandwidth, lowest, highest, buffered, stall, ...factors) {
                const speed = this.hls?.media?.playbackRate || 1;
                const ahead = buffered * speed;
                const wait = stall * speed || (ahead < AMPLE ? 0.001 : 0);
                return super.findBestLevel(bandwidth / speed, lowest, highest, ahead, wait, ...factors);
            }
        };
    }, () => {
        following = null; // Offline: the next player loads hls.js itself, and follow() is asked again with it.
    });
}
