/*
 * The rules of the bridge between the Quay web app and the launcher (see launcher.js), kept apart from the page so
 * they can be tested on their own (tizen/test/bridge.test.js). ES5, like the launcher.
 *
 * The web app runs in the launcher's iframe and asks the launcher, with postMessage, for what only a packaged page
 * may do on Tizen:
 *
 *   { type: 'quay-tv', action: 'ready' }               the web app speaks the bridge (answers the launcher's hello)
 *   { type: 'quay-tv', action: 'open', url: 'https://…' }  open the URL in the TV's browser
 *   { type: 'quay-tv', action: 'exit' }                close the app (Back on the web app's Home)
 *
 * The launcher says hello with { type: 'quay-tv-bridge', version: 1 }, sent only to the web app's origin.
 */
(function (root) {
    'use strict';

    var MESSAGE_TYPE = 'quay-tv';
    var MAX_URL_LENGTH = 8192;

    /** The origin (scheme://host[:port], lower case) of an absolute http(s) URL, or null for anything else. */
    function originOf(url) {
        var match = /^(https?):\/\/([^/?#\\@\s]+)(?:[/?#]|$)/i.exec(String(url));
        if (!match) return null;
        var scheme = match[1].toLowerCase();
        var host = match[2].toLowerCase();
        if (scheme === 'http' && /:80$/.test(host)) host = host.slice(0, -3);
        if (scheme === 'https' && /:443$/.test(host)) host = host.slice(0, -4);
        return scheme + '://' + host;
    }

    /** A web address the TV's browser may be given: absolute http or https, nothing else (no file:, javascript:, …). */
    function isOpenableUrl(url) {
        return typeof url === 'string' && url.length <= MAX_URL_LENGTH && originOf(url) !== null &&
            !/[\s<>"]/.test(url);
    }

    /**
     * The request in a message event, or null when it isn't one the launcher acts on: it must come from the web app's
     * frame ([source] is that frame's window) at the web app's origin [appOrigin], and an `open` must name an http(s)
     * URL.
     */
    function parse(event, appOrigin, source) {
        if (!event || event.source !== source || source == null) return null;
        if (event.origin !== originOf(appOrigin)) return null;
        var data = event.data;
        if (!data || typeof data !== 'object' || data.type !== MESSAGE_TYPE) return null;
        switch (data.action) {
            case 'ready':
            case 'exit':
                return { action: data.action };
            case 'open':
                return isOpenableUrl(data.url) ? { action: 'open', url: data.url } : null;
            default:
                return null;
        }
    }

    var api = { originOf: originOf, isOpenableUrl: isOpenableUrl, parse: parse, HELLO: { type: 'quay-tv-bridge', version: 1 } };
    if (typeof module === 'object' && module.exports) {
        module.exports = api;
    } else {
        root.QuayTvBridge = api;
    }
}(this));
