@file:OptIn(ExperimentalWasmJsInterop::class)

package quay.web

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.js

/**
 * Plays [url] (an HLS playlist) in a full-page HTML `<video>` laid over the Compose canvas. Safari plays HLS
 * natively; other browsers load the bundled hls.js. [onProgress] fires every few seconds while playing and
 * [onClose] once with the final position when the viewer closes the player (button or Escape).
 */
internal fun openVideoOverlay(
    url: String,
    title: String,
    startSeconds: Double,
    onProgress: (Double, Double) -> Unit,
    onClose: (Double, Double) -> Unit,
): Unit = js(
    """{
    // A second Play while one player is open replaces it, saving its position first.
    window.quayClosePlayer?.();
    const root = document.createElement('div');
    root.id = 'quay-player';
    const video = document.createElement('video');
    video.controls = true;
    video.autoplay = true;
    video.playsInline = true;
    const bar = document.createElement('div');
    bar.className = 'quay-player-bar';
    const label = document.createElement('span');
    label.textContent = title;
    const close = document.createElement('button');
    close.type = 'button';
    close.setAttribute('aria-label', 'Close player');
    close.textContent = '✕';
    bar.append(label, close);
    root.append(video, bar);
    document.body.append(root);

    let hls = null;
    const start = startSeconds > 5 ? startSeconds : 0;
    if (video.canPlayType('application/vnd.apple.mpegurl')) {
        video.src = url;
        video.addEventListener('loadedmetadata', () => { if (start > 0) video.currentTime = start; }, { once: true });
    } else {
        import('hls.js').then((module) => {
            const Hls = module.default;
            if (!root.isConnected) return;
            if (!Hls.isSupported()) { label.textContent = 'This browser cannot play HLS video.'; return; }
            hls = new Hls({ startPosition: start > 0 ? start : -1 });
            hls.loadSource(url);
            hls.attachMedia(video);
        });
    }
    const report = () => { if (video.duration > 0) onProgress(video.currentTime, video.duration); };
    const timer = setInterval(report, 5000);
    video.addEventListener('pause', report);
    let closed = false;
    const finish = () => {
        if (closed) return;
        closed = true;
        if (window.quayClosePlayer === finish) window.quayClosePlayer = null;
        clearInterval(timer);
        document.removeEventListener('keydown', onKey, true);
        const position = video.currentTime;
        const duration = video.duration > 0 ? video.duration : 0;
        if (hls) hls.destroy();
        video.pause();
        video.removeAttribute('src');
        video.load();
        root.remove();
        onClose(position, duration);
    };
    const onKey = (event) => {
        if (event.key === 'Escape' && !document.fullscreenElement) { event.stopPropagation(); finish(); }
    };
    window.quayClosePlayer = finish;
    document.addEventListener('keydown', onKey, true);
    close.addEventListener('click', finish);
    video.focus();
}""",
)
