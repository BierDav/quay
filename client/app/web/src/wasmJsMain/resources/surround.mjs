/*
 * Whether the browser player asks the server for surround sound; WebPlayer.kt calls it. hls.js keeps to the codecs it
 * starts a stream with, so that is settled when a stream opens, from what hls.js measured of the streams before it.
 */

/** The bandwidth hls.js last measured, in bits a second. A TV on a slow connection remembers it over a restart. */
const BANDWIDTH = 'quay.stream-bandwidth';
/** What the server keeps surround sound in. A film may have a track in each. */
const TYPES = ['audio/mp4; codecs="ec-3"', 'audio/mp4; codecs="ac-3"'];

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

/** Whether to ask for surround sound: the browser plays it, and the connection reaches `bandwidth` or was never measured. */
export function plays(bandwidth) {
    const source = globalThis.ManagedMediaSource ?? globalThis.MediaSource;
    if (failed || !source || !TYPES.every((type) => source.isTypeSupported(type))) return false;
    const measured = stored();
    return measured === 0 || measured >= bandwidth;
}

/** Notes what every hls.js player in the page measures from now on, and whether surround sound fails in it. */
export function follow() {
    following ??= import('hls.js').then(({ default: Hls }) => {
        const Abr = Hls.DefaultConfig.abrController;
        Hls.DefaultConfig.abrController = class extends Abr {
            constructor(hls) {
                super(hls);
                hls.on(Hls.Events.FRAG_BUFFERED, () => {
                    const bandwidth = hls.bandwidthEstimate;
                    // Until it has measured enough, it is what hls.js assumes of any connection.
                    if (bandwidth > 0 && bandwidth !== hls.config.abrEwmaDefaultEstimate) store(bandwidth);
                });
                hls.on(Hls.Events.ERROR, (event, data) => {
                    const surround = hls.url?.includes('surround=only');
                    if (data.fatal && data.type === Hls.ErrorTypes.MEDIA_ERROR && surround) failed = true;
                });
            }
        };
    }, () => {
        following = null; // Offline: the next player loads hls.js itself, and follow() is asked again with it.
    });
}
