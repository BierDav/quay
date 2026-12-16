/*
 * On a Samsung TV, the Quay TV app's launcher shows this page in a frame and says hello (see tizen/launcher). This
 * answers it as soon as the page has loaded, before the Kotlin/Wasm app (which takes seconds on a TV), and keeps
 * window.quayTvBridge(action, url) for TvWeb.kt: it asks the launcher, a page packaged into the TV app, to open a link
 * in the TV's browser or to close the app, which this page itself may not.
 */
(function () {
    'use strict';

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
        // The app may have started before this hello (the launcher sends it once the frame has loaded): TvWeb.kt
        // listens for this to offer what needs the bridge.
        window.dispatchEvent(new Event('quay-tv-bridge-ready'));
    });
}());
