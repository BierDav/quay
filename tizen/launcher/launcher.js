/*
 * The Quay TV app's launcher. It is the only page packaged into Quay.wgt and runs on whatever web engine the TV has,
 * so it is written for old engines too (ES5, no fetch before the engine check). It:
 *
 *  1. registers the remote's media keys, which reach the app only once registered;
 *  2. checks that the engine can run Quay's Kotlin/Wasm web app (WasmGC, Chromium 119+, and Wasm exception
 *     handling), and otherwise says so instead of leaving the screen blank;
 *  3. checks that the Quay server answers, and says so when it doesn't, retrying on its own and on OK;
 *  4. opens the web app from the server, with ?tv=tizen so it starts in TV mode.
 *
 * The web app runs as a page from the server's own origin, where Tizen's device APIs are not available, so it
 * cannot close the app. Back on its Home goes back through the history to this page instead, and this page closes
 * the app when it shows again.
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

    var config = window.QUAY_TV || {};
    var left = false;
    var retryTimer = null;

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

    function open() {
        var url = appUrl();
        window.clearTimeout(retryTimer);
        retryTimer = null;
        show('Opening Quay…', hostOf(url));
        reachServer(url).then(function () {
            left = true;
            try {
                window.sessionStorage.setItem(LEFT_FLAG, '1');
            } catch (e) {
                // Without storage, `left` still catches a return from the back-forward cache.
            }
            // Not replace(): this page stays in the history, so Back on the app's Home can come back here to exit.
            window.location.href = url + '?tv=tizen';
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
