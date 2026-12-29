/*
 * Sentry for the browser app; WebTelemetry.kt calls it. The SDK is a chunk of its own that loads only when the server
 * has a Sentry project for this app.
 *
 * Compose draws the whole app into one canvas, which a replay records as pictures of it. They are taken once a second
 * while the user does something and shortly after, and not at all otherwise, so a film someone watches is not in them.
 */

/** How long after the last touch, key or pointer move the replay goes on: what it led to is seen too. */
const TAIL_MS = 5000;
const FRAME_MS = 1000;
const INPUT = ['pointerdown', 'pointermove', 'wheel', 'keydown', 'touchstart'];

let sdk = null;
let canvasReplay = null;
/** What was reported while the SDK still loaded. */
let waiting = [];
let started = false;
/** The SDK records replays only once per page load. */
let used = false;
let canvasKept = false;
let recordUntil = 0;
let frameTimer = null;

function redacted(text) {
    return text
        .replace(/(\/stream\/)[^/\s"'\]]+/g, '$1[redacted]')
        .replace(/([?&](?:code|code_verifier|code_challenge|state|token|access_token|signature|sig)=)[^&#\s"'\]]+/g, '$1[redacted]');
}

/** `value` with every text in it redacted. */
function redactedDeep(value) {
    if (typeof value === 'string') return redacted(value);
    if (Array.isArray(value)) return value.map(redactedDeep);
    if (value && Object.getPrototypeOf(value) === Object.prototype) {
        return Object.fromEntries(Object.entries(value).map(([key, item]) => [key, redactedDeep(item)]));
    }
    return value;
}

/**
 * Has a WebGL canvas keep its picture after the browser showed it; a copy taken between two frames would be empty
 * otherwise. It has to be asked for as the canvas is made, before Compose starts.
 */
function keepCanvasPictures() {
    if (canvasKept) return;
    canvasKept = true;
    const getContext = HTMLCanvasElement.prototype.getContext;
    HTMLCanvasElement.prototype.getContext = function (type, attributes) {
        if (type === 'webgl' || type === 'webgl2') {
            return getContext.call(this, type, { ...attributes, preserveDrawingBuffer: true });
        }
        return getContext.apply(this, arguments);
    };
}

/** Compose's canvas, which sits in a shadow root. */
function appCanvas() {
    const roots = [document];
    for (let root = roots.pop(); root; root = roots.pop()) {
        const canvas = root.querySelector('canvas');
        if (canvas) return canvas;
        for (const element of root.querySelectorAll('*')) if (element.shadowRoot) roots.push(element.shadowRoot);
    }
    return null;
}

const recording = () => performance.now() < recordUntil;

/** The app takes a sign-in code out of the address as it starts; a replay would show the address with it. */
async function signInCodeGone() {
    while (new URLSearchParams(window.location.search).has('code')) {
        await new Promise((resolve) => setTimeout(resolve, 100));
    }
}

function onInput() {
    recordUntil = performance.now() + TAIL_MS;
    if (frameTimer === null) takeFrame();
}

function takeFrame() {
    if (!canvasReplay || !recording()) {
        frameTimer = null;
        return;
    }
    const canvas = appCanvas();
    if (canvas) canvasReplay.snapshot(canvas);
    frameTimer = setTimeout(takeFrame, FRAME_MS);
}

function withSdk(report) {
    if (!started) return;
    if (sdk) report(sdk);
    else waiting.push(report);
}

/**
 * Starts reporting; `beforeApp` when Compose has not made its canvas yet, without which there are no replays. After a
 * `stop`, the next page load starts it again.
 */
export function start(dsn, environment, release, beforeApp) {
    if (used) return;
    used = true;
    started = true;
    if (beforeApp) keepCanvasPictures();
    Promise.all([import('@sentry/browser'), signInCodeGone()]).then(([sentry]) => {
        if (!started) return;
        const integrations = [];
        if (canvasKept) {
            recordUntil = performance.now() + TAIL_MS;
            canvasReplay = sentry.replayCanvasIntegration({ enableManualSnapshot: true, quality: 'medium' });
            integrations.push(
                sentry.replayIntegration({
                    maskAllText: false,
                    blockAllMedia: false,
                    // A video's address opens the stream.
                    block: ['video'],
                    // The requests and log lines of a film nobody touches are left out like its pictures.
                    beforeAddRecordingEvent: (event) => (recording() ? redactedDeep(event) : null),
                }),
                canvasReplay,
            );
        }
        const client = sentry.init({
            dsn,
            environment,
            release,
            integrations,
            // Else Sentry keeps the address each report comes from. Whose they are, `user` says.
            dataCollection: { userInfo: false },
            replaysSessionSampleRate: 1,
            replaysOnErrorSampleRate: 1,
            beforeSend: (event) => {
                if (!started) return null;
                for (const part of ['message', 'exception', 'request', 'extra', 'contexts', 'tags', 'breadcrumbs']) {
                    if (event[part]) event[part] = redactedDeep(event[part]);
                }
                return event;
            },
            beforeBreadcrumb: (breadcrumb) => {
                // Every few seconds of a film are a request of their own.
                const segment = String(breadcrumb.data?.url ?? '').includes('/stream/');
                if (segment && breadcrumb.data.status_code < 400) return null;
                return redactedDeep(breadcrumb);
            },
        });
        // A replay lists the addresses it was at, and passes no `beforeSend`.
        client?.addEventProcessor((event) => {
            if (event.request) event.request = redactedDeep(event.request);
            if (event.urls) event.urls = redactedDeep(event.urls);
            return event;
        });
        sdk = sentry;
        waiting.splice(0).forEach((report) => report(sentry));
        if (canvasReplay) {
            INPUT.forEach((type) => window.addEventListener(type, onInput, { capture: true, passive: true }));
            // The app coming up, too.
            onInput();
        }
    }).catch((error) => {
        // Blocked or offline: the app works without.
        started = false;
        waiting = [];
        console.warn('Telemetry did not load', error);
    });
}

/** The page's version, once the server said; what was saved is the last visit's. */
export function release(name) {
    withSdk((sentry) => {
        const client = sentry.getClient();
        if (client) client.getOptions().release = name;
    });
}

export function stop() {
    started = false;
    waiting = [];
    canvasReplay = null;
    INPUT.forEach((type) => window.removeEventListener(type, onInput, { capture: true }));
    const ended = sdk;
    sdk = null;
    // What a replay recorded until now is sent first.
    Promise.resolve(ended?.getReplay()?.stop()).finally(() => ended?.close());
}

export function distribution(name, value, unit, attributes) {
    withSdk((sentry) => sentry.metrics.distribution(name, value, { unit, attributes: JSON.parse(attributes) }));
}

export function problem(kind, title, attributes) {
    withSdk((sentry) => sentry.captureMessage(title, {
        level: 'warning',
        fingerprint: [kind],
        tags: JSON.parse(attributes),
    }));
}

/** Whose reports the next ones are; an empty `id` is nobody's. */
export function user(id, username) {
    withSdk((sentry) => sentry.setUser(id ? { id, username } : null));
}
