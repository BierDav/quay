/*
 * The Quay TV app's launcher. It is the only page packaged into Quay.wgt and runs on whatever web engine the TV has,
 * so it is written for old engines too (ES5, no fetch before the engine check). It:
 *
 *  1. registers the remote's media keys, which reach the app only once registered;
 *  2. checks that the engine can run Quay's Kotlin/Wasm web app (WasmGC, Chromium 119+, and Wasm exception
 *     handling), and otherwise says so instead of leaving the screen blank;
 *  3. checks that the Quay server answers, and says so when it doesn't, retrying on its own and on OK;
 *  4. shows the web app from the server, with ?tv=tizen so it starts in TV mode, in a frame filling the screen.
 *
 * The launcher stays the app's page and the web app runs in its frame, because only a page packaged into the app
 * may use Tizen's device APIs. The web app asks the launcher over postMessage (the bridge, bridge.js) to open links
 * in the TV's browser and to close the app. A web app from before the bridge doesn't answer the launcher's hello;
 * the launcher then opens it as the whole page, as it used to: Back on its Home goes back through the history to
 * this page, which closes the app when it shows again.
 */
(function () {
    'use strict';

    var KEY_BACK = 10009;
    var KEY_ENTER = 13;
    var RETRY_MS = 10000;
    var REACH_TIMEOUT_MS = 8000;
    var LEFT_FLAG = 'quay.launcher.left';
    /** The media keys the app acts on (see TvWeb.kt); the remote's other keys stay with the TV. */
    var MEDIA_KEYS = ['MediaPlayPause', 'MediaPlay', 'MediaPause', 'MediaStop', 'MediaRewind', 'MediaFastForward'];

    /**
     * How long the web app's first page has to answer the launcher's hello before it is opened as the whole page. The
     * web app answers as soon as its page has loaded; one that answers too late still works as the whole page.
     */
    var FRAME_READY_MS = 3000;
    var VIEW_OPERATION = 'http://tizen.org/appcontrol/operation/view';
    var BROWSER_APP_ID = 'org.tizen.browser';

    var config = window.QUAY_TV || {};
    var bridge = window.QuayTvBridge;
    var left = false;
    var retryTimer = null;
    var frame = null;
    var frameTimer = null;
    var bridged = false;

    function byId(id) {
        return document.getElementById(id);
    }

    function show(message, detail) {
        byId('message').textContent = message;
        byId('detail').textContent = detail || '';
    }

    function exitApp() {
        try {
            window.tizen.application.getCurrentApplication().exit();
        } catch (e) {
            window.close();
        }
    }

    /**
     * One key at a time: a TV may refuse a key its remote lacks, and a batch with such a key can fail as a whole
     * (through its error callback, not an exception), leaving the other keys unregistered.
     */
    function registerKeys() {
        var input = window.tizen && window.tizen.tvinputdevice;
        if (!input) return;
        for (var i = 0; i < MEDIA_KEYS.length; i++) {
            try {
                input.registerKey(MEDIA_KEYS[i]);
            } catch (keyError) {
                // This TV's remote has no such key.
            }
        }
    }

    /** A module with a WasmGC struct type: Chromium 119 and later validate it. */
    var GC_MODULE = [0, 97, 115, 109, 1, 0, 0, 0, 1, 5, 1, 95, 1, 120, 0];

    /** A function with try/catch_all (Wasm exception handling, which Kotlin/Wasm compiles exceptions to). */
    var EH_MODULE = [
        0, 97, 115, 109, 1, 0, 0, 0, 1, 4, 1, 96, 0, 0, 3, 2, 1, 0, 10, 8, 1, 6, 0, 6, 64, 25, 11, 11
    ];

    function validates(bytes) {
        try {
            return window.WebAssembly.validate(new Uint8Array(bytes));
        } catch (e) {
            return false;
        }
    }

    /** What this engine lacks to run the web app, or null when it has everything. */
    function missingFeature() {
        if (typeof window.WebAssembly !== 'object') return 'WebAssembly';
        if (!validates(GC_MODULE)) return 'WebAssembly garbage collection (WasmGC)';
        if (!validates(EH_MODULE) || typeof window.WebAssembly.Tag !== 'function') {
            return 'WebAssembly exception handling';
        }
        if (typeof window.fetch !== 'function' || typeof window.Promise !== 'function') return 'fetch';
        return null;
    }

    function engineName() {
        var match = /Chrome\/(\d+)/.exec(navigator.userAgent);
        var tizen = /Tizen\s*([\d.]+)/.exec(navigator.userAgent);
        var parts = [];
        if (tizen) parts.push('Tizen ' + tizen[1]);
        if (match) parts.push('Chromium ' + match[1]);
        return parts.length ? parts.join(', ') : navigator.userAgent;
    }

    function appUrl() {
        var url = String(config.url || '');
        if (url.charAt(url.length - 1) !== '/') url += '/';
        return url;
    }

    function hostOf(url) {
        var match = /^[a-z]+:\/\/([^/]+)/i.exec(url);
        return match ? match[1] : url;
    }

    /** Resolves when the server answers at all (any status), rejects when the network fails or times out. */
    function reachServer(url) {
        var request = window.fetch(url + 'readyz', { mode: 'no-cors', cache: 'no-store', credentials: 'omit' });
        var timeout = new Promise(function (resolve, reject) {
            window.setTimeout(function () {
                reject(new Error('timeout'));
            }, REACH_TIMEOUT_MS);
        });
        return Promise.race([request, timeout]);
    }

    /**
     * Opens [url] (an http or https URL, checked by bridge.js) in the TV's browser, `org.tizen.browser`, by name: an
     * implicit launch could hand it to another installed app that claims the URL. Only when the browser can't be
     * launched (the call throws or reports an error) does whichever app takes the view operation for the URL get it.
     */
    function openInBrowser(url) {
        var control = new window.tizen.ApplicationControl(VIEW_OPERATION, url);
        var fallback = function () {
            try {
                window.tizen.application.launchAppControl(control, null, null, null);
            } catch (e) {
                // Nothing on this TV can show the link.
            }
        };
        try {
            window.tizen.application.launchAppControl(control, BROWSER_APP_ID, null, fallback);
        } catch (e) {
            fallback();
        }
    }

    function onBridgeMessage(event) {
        var request = bridge.parse(event, appUrl(), frame && frame.contentWindow);
        if (!request) return;
        if (request.action === 'ready') {
            bridged = true;
            window.clearTimeout(frameTimer);
        } else if (request.action === 'open') {
            openInBrowser(request.url);
        } else if (request.action === 'exit') {
            exitApp();
        }
    }

    function focusFrame() {
        if (frame) frame.focus();
    }

    /** The web app as the whole page, for a web app from before the bridge (see the top of this file). */
    function leaveForApp(url) {
        left = true;
        try {
            window.sessionStorage.setItem(LEFT_FLAG, '1');
        } catch (e) {
            // Without storage, `left` still catches a return from the back-forward cache.
        }
        // Not replace(): this page stays in the history, so Back on the app's Home can come back here to exit.
        window.location.href = url + '?tv=tizen';
    }

    /**
     * Shows the web app in a frame over the whole screen, says hello to it whenever a page loads there, and falls back
     * to [leaveForApp] when the first page doesn't answer.
     */
    function showApp(url) {
        var origin = bridge.originOf(url);
        frame = document.createElement('iframe');
        frame.className = 'app';
        frame.src = url + '?tv=tizen';
        // The player goes fullscreen, and plays with sound before anyone touches the page.
        frame.setAttribute('allow', 'fullscreen; autoplay; encrypted-media; picture-in-picture');
        frame.setAttribute('allowfullscreen', '');
        frame.onload = function () {
            frame.contentWindow.postMessage(bridge.HELLO, origin);
            focusFrame();
            if (!bridged && frameTimer === null) {
                frameTimer = window.setTimeout(function () {
                    if (!bridged) leaveForApp(url);
                }, FRAME_READY_MS);
            }
        };
        window.addEventListener('message', onBridgeMessage);
        // Back from the browser, or from the web app's own windows (sign-in): the remote's keys go to the app again.
        window.addEventListener('focus', focusFrame);
        document.addEventListener('visibilitychange', function () {
            if (document.visibilityState === 'visible') focusFrame();
        });
        document.body.appendChild(frame);
    }

    function open() {
        var url = appUrl();
        window.clearTimeout(retryTimer);
        retryTimer = null;
        show('Opening Quay…', hostOf(url));
        reachServer(url).then(function () {
            showApp(url);
        }, function () {
            show(
                'Quay can\'t be reached at ' + hostOf(url) + '.',
                'Check the TV\'s network connection. Trying again in a moment; press OK to try now.'
            );
            retryTimer = window.setTimeout(open, RETRY_MS);
        });
    }

    /** True when the app came back here from the web app: Back on its Home, which closes the app. */
    function cameBack(event) {
        var flagged = false;
        try {
            flagged = window.sessionStorage.getItem(LEFT_FLAG) === '1';
        } catch (e) {
            flagged = false;
        }
        return left || flagged || (event && event.persisted);
    }

    function onKeyDown(event) {
        if (event.keyCode === KEY_BACK) {
            event.preventDefault();
            exitApp();
        } else if (event.keyCode === KEY_ENTER && retryTimer !== null) {
            event.preventDefault();
            open();
        }
    }

    function start() {
        document.addEventListener('keydown', onKeyDown);
        registerKeys();
        var missing = missingFeature();
        if (missing) {
            show(
                'This TV\'s web engine is too old; update the TV\'s software.',
                'Quay needs ' + missing + ', which ' + engineName() + ' doesn\'t have. ' +
                'Update it in Settings → Support → Software Update, then open Quay again. Press Back to close.'
            );
            return;
        }
        if (!config.url) {
            show('This build of the Quay TV app has no server address.', 'Rebuild it with QUAY_TV_URL set.');
            return;
        }
        open();
    }

    window.addEventListener('pageshow', function (event) {
        if (cameBack(event)) {
            exitApp();
        }
    });

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', function () {
            if (!cameBack(null)) start();
        });
    } else if (!cameBack(null)) {
        start();
    }
}());
