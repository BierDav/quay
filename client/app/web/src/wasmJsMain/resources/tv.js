/*
 * What the page does before the Kotlin/Wasm app has loaded (which takes seconds on a TV):
 *
 *  - On a Samsung TV, the Quay TV app's launcher shows this page in a frame and says hello (see tizen/launcher). This
 *    answers it and keeps window.quayTvBridge(action, url) for TvWeb.kt: it asks the launcher, a page packaged into
 *    the TV app, to open a link in the TV's browser or to close the app, which this page itself may not.
 *  - In the sign-in window the TV app opens (WebAuth), the identity provider's answer (?code=… or ?error=…) goes back
 *    to the Quay page that opened the window, and the window closes; the app doesn't start there.
 */
(function () {
    'use strict';

    var params = new URLSearchParams(window.location.search);
    var opener = null;
    try {
        // Only a Quay page of this origin may receive the sign-in code; reading another origin's location throws.
        if (window.opener && window.opener.location.origin === window.location.origin) opener = window.opener;
    } catch (e) {
        opener = null;
    }
    // The window's name doesn't tell: a social sign-in on another site clears it on the way.
    if (opener && (params.has('code') || params.has('error'))) {
        window.quaySignInHandedOff = true;
        window.history.replaceState(null, '', window.location.pathname);
        opener.postMessage(
            { type: 'quay-sign-in', code: params.get('code'), error: params.get('error') },
            window.location.origin
        );
        window.close();
        return;
    }

    if (window.parent === window) return;
    var launcher = window.parent;
    window.addEventListener('message', function (event) {
        var data = event.data;
        // A Tizen app's packaged pages have file:// URLs; no web page can say hello from there.
        if (event.source !== launcher || event.origin !== 'file://') return;
        if (!data || data.type !== 'quay-tv-bridge' || data.version !== 1) return;
        window.quayTvBridge = function (action, url) {
            launcher.postMessage({ type: 'quay-tv', action: action, url: url }, '*');
        };
        window.quayTvBridge('ready');
    });
}());
