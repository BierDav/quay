# Quay on Samsung TVs (Tizen)

> **No longer maintained.** The Samsung TV app stays as it is and gets no new features or fixes; Quay's TV app is
> the Android TV app. Samsung TVs may come back one day through a Kotlin compiler for the CLR (.NET), which Tizen
> runs natively, instead of the web app in TV mode.

Samsung TVs run Tizen, whose apps are web pages packaged as a `.wgt`. Quay's TV app is a small package,
installed once through the TV's Developer Mode, whose only page is a launcher: it checks the TV's web engine and
shows the Quay web app from the server (`https://quay.quickme.at/` by default) in a frame over the whole screen.
Every deploy of the web app reaches the TV the next time Quay opens on it; the package only needs reinstalling when
the launcher itself changes.

The app's own web view shows **nothing but Quay**, which the remote drives. It has no pointer, so any other page
(a link, the identity provider's sign-in, the pairing page) opens in the TV's own browser, which has one.

On the TV the web app runs in **TV mode**: the same shared screens as in a browser, at 10-foot scale and driven by
the remote (see [TV mode](#tv-mode)).

## What the TV needs

- **Tizen 9.0 or later** (Chromium 120). Quay's web app is Kotlin/Wasm, which needs WebAssembly garbage
  collection (Chromium 119+). Samsung updated its 2024 TVs (Tizen 8.0, Chromium 108) to Tizen 9.0 in 2025. On an
  older engine the launcher says *"This TV's web engine is too old; update the TV's software"* instead of a blank
  screen; update the TV in **Settings → Support → Software Update**.
- The TV and the computer that installs Quay on the same network.

The GQ50Q64DAUXZG this was built for reports `platform_version:9.0` (32-bit ARM) over `sdb capability`.

## Build the package

```bash
make tizen            # or: tizen/build.sh
```

This writes `tizen/build/Quay.wgt`, unsigned: a TV only installs packages signed with a Samsung certificate made
for it, which an install tool such as Apps2Samsung adds (below). Settings, as environment variables:

| Variable | Default | Meaning |
| --- | --- | --- |
| `QUAY_TV_URL` | `https://quay.quickme.at/` | the web app the TV opens |
| `QUAY_TV_ALLOW_NAVIGATION` | the URL's host | hosts the app's own web view may show; only Quay (other pages open in the TV's browser) |
| `QUAY_TV_PACKAGE` | `QuayMedia1` | Tizen package ID (10 letters or digits); the app ID is `<package>.Quay` |
| `QUAY_TV_VERSION` | `1.0.0` | package version; raise it to install a new launcher over an old one |
| `TIZEN_SECURITY_PROFILE` | none | sign with this Tizen CLI certificate profile ([Tizen Studio](#alternative-tizen-studio-cli)) |

The package holds `config.xml` (the `tv-samsung` profile, the `internet`, `tv.inputdevice` and
`application.launch` privileges, the allowed hosts, and a content security policy that lets the web app's
WebAssembly and workers run), the launcher (`index.html`, `launcher.js`, `bridge.js`, `launcher.css`, `config.js`
with the URL) and the icon. Sources are in `tizen/`; `make test-tizen` tests the launcher's bridge rules with Node.

## Turn on Developer Mode on the TV

1. Find the computer's IP address on the home network (macOS: **System Settings → Wi-Fi → Details**, or
   `ipconfig getifaddr en0`).
2. On the TV open **Apps** (the Apps panel from the Home screen).
3. Type **1 2 3 4 5** with the remote's number keys (on remotes without numbers, the on-screen number pad that
   the **123** button opens).
4. In the dialog switch **Developer mode** to **On**, enter the computer's IP as **Host PC IP**, and confirm.
5. Restart the TV: hold the power button until the Samsung logo shows (a plain off and on only sends it to
   standby). **Apps** now shows *Developer Mode* at the top.

## Install with Apps2Samsung (recommended)

[Apps2Samsung](https://github.com/Apps2Samsung/Apps2Samsung) (MIT) finds the TV, creates the Samsung certificate
from your Samsung account (including the TV's DUID), signs the package and installs it.

1. Build `tizen/build/Quay.wgt` (above).
2. Start Apps2Samsung: `nix run nixpkgs#apps2samsung` (the nixpkgs build is the desktop app), or the app from
   its releases page.
3. Pick the TV (found on the network; it is at its fixed IP, e.g. `192.168.6.191`). If Apps2Samsung reports
   Developer Mode off or the Host PC IP pointing elsewhere, fix that on the TV first (above).
4. Choose **your own `.wgt`**, select `tizen/build/Quay.wgt`, and press **Install**. The first install asks you
   to sign in to your Samsung account once; Apps2Samsung keeps the certificate for later installs.

The exact labels differ between Apps2Samsung versions; its README describes the current flow, and any command-line
use it offers.

Quay then shows in **Apps** (and can be added to the Home screen's row from there).

## Alternative: Tizen Studio CLI

Samsung's own tools work too; they need a Samsung certificate made with the Certificate Manager.

1. Install the Tizen Studio CLI: download the *Tizen Studio with CLI* installer for macOS from
   <https://developer.tizen.org/development/tizen-studio/download> and run it (it installs to
   `~/tizen-studio`). In `~/tizen-studio/package-manager/` start the Package Manager and install, under
   **Extension SDK**, **Samsung Certificate Extension** and **TV Extensions** (the latest).
   A standalone `sdb` for macOS alone is at
   <https://download.tizen.org/sdk/tizenstudio/official/binary/sdb_4.2.36_macos-64.zip>. Neither is in nixpkgs.
2. Connect to the TV and read its DUID (the certificate is only valid for the TVs it names):

   ```bash
   ~/tizen-studio/tools/sdb connect <tv-ip>        # e.g. 192.168.6.191; the TV must name this computer as Host PC IP
   ~/tizen-studio/tools/sdb devices                # the TV, with its device name for -t below
   ~/tizen-studio/tools/sdb shell 0 getduid        # the TV's DUID, on TVs that answer this
   ```

   If that prints nothing, the Device Manager (`~/tizen-studio/tools/device-manager/bin/device-manager`) or the
   Certificate Manager (with the TV connected) shows the DUID.
3. Create the certificate: start the Certificate Manager (`~/tizen-studio/tools/certificate-manager/`), **+**,
   choose **Samsung**, device type **TV**, a profile name (say `quay`), a new author certificate (a name and a
   password), sign in with your Samsung account, then a new distributor certificate with privilege level
   **Public** and the TV's DUID (added automatically when the TV is connected, or typed in). Finish.
4. Build, sign, install and start:

   ```bash
   export PATH="$HOME/tizen-studio/tools/ide/bin:$HOME/tizen-studio/tools:$PATH"
   TIZEN_SECURITY_PROFILE=quay make tizen          # tizen package -t wgt -s quay … → tizen/build/Quay.wgt, signed
   tizen install -n tizen/build/Quay.wgt -t <device-name>
   tizen run -p QuayMedia1.Quay -t <device-name>
   ```

## Updates

- **The web app** updates itself: the launcher loads it from the server each time Quay starts, and the server
  serves `index.html` and `quay.js` with `Cache-Control: no-cache`. Restart Quay on the TV (or the TV) to pick up
  a deploy.
- **The launcher** (anything in `tizen/`) needs a new package: raise `QUAY_TV_VERSION`, build, install again the
  same way. A launcher with the [bridge](#how-the-pieces-fit) still opens a web app from before it, as the whole
  page (without links in the TV's browser), so the two can be updated in either order. Moving from a launcher
  without the bridge to one with it signs the TV out once: the framed web app keeps its own storage (below). Keep
  the same certificate, or uninstall Quay first.
- Packages signed for Developer Mode keep working; if the TV ever refuses to start Quay over its certificate,
  sign and install it again.

## TV mode

The web app switches to TV mode when the TV app's launcher opens it (with `?tv=tizen`), and with `?tv=1` in any
browser, to try it with a keyboard (`?tv=0` turns it off again for that tab). Not from the user agent: the TV's own
browser says Tizen too, and shows the normal web app, for its pointer (the pairing page, say).

- **D-pad:** the arrows move focus between everything on screen that can be pressed (rail, hero buttons, cards,
  row headers, buttons on title pages), and **OK** presses it. A white ring with a dark halo marks the focused
  item and glides to the next one; rows jump (in one frame, rather than gliding) to keep it in view, since every
  frame of a glide is a whole screen the TV has to draw. Up and down also leave a text field.
- **Back** (key code 10009; Escape in a browser): closes the player's side card, takes focus from the player's
  controls back to the video, closes the player, a title page or a list, and returns from Search or Account to Home.
  On Home it goes to the top of the page, then to the rail, and only then leaves the app, as on Android TV.
- **Rail:** the remote enters it on the page that is open, and Right returns to the item it came from. OK on the page
  that is open leads into it.
- **Coming back** to a page gives focus to the item that opened the page above it; a title page opens on its
  watch button.
- **Player:** OK plays and pauses, up or down bring up the controls with focus on the play button (from where the
  D-pad reaches every control: audio and subtitles, playback settings, the time, the seeker). During an intro or the
  credits, down goes straight to the button that skips them or starts the next episode. Left or right bring up only
  the timeline, with pictures of the video to move along: by a hundredth of the video a press (5 seconds to a minute)
  and faster while held. The video seeks there once the remote rests, or at once on OK; up brings up the rest of the
  controls. The media keys play, pause and stop; rewind and fast-forward move along the video the same way. The player shows no "Play on",
  picture in picture or full screen button.
- **Quay Connect:** the TV is always where its remote plays, so it shows no Connect bar; phones and computers see it
  as a TV among the profile's devices, and can play on it and control it as before.
- **10-foot scale:** everything is laid out on a 960 dp wide screen (twice as large on a 1080p TV), with a safe
  margin at the edges. The blur behind the rail, the title header and the player's controls becomes a plain tint,
  which a TV's engine draws far more cheaply.
- **Links** (a trailer on YouTube, say, or any page of the Quay server that isn't the app) open in the TV's own
  browser; Quay stays open behind it, and the TV's Back or app bar returns to it. Off the TV, and with `?tv=1` in a
  desktop browser, they open in a new tab as usual.
- **Sign-in:** by pairing ([design.md](design.md#sign-in)), never inside the TV app's web view, which has no
  pointer for the identity provider's pages. The TV shows a code (`XXXX-XXXX`) and a QR code; scanning it opens
  `/pair?code=…` in the browser app, which asks **Sign in on your TV?**. Signed out there, it says a TV is waiting,
  signs in through the identity provider as usual, keeps the code in the tab through that redirect and then asks.
  The Quay app's **Account › Settings › Sign in a TV** takes the code typed in instead. **Sign in on this TV** opens that same
  `/pair` page in the TV's own browser (`openInTvBrowser`), where the remote has a pointer; the TV app keeps waiting
  behind it. It shows only when the launcher hosts the page (`canOpenInTvBrowser()`; `tvExternalOpener` in
  `TvWeb.kt`), since opening the page in the app's own view would stop the TV waiting. The TV app then signs in by
  itself and keeps the session in its storage. Codes last ten minutes and are replaced on their own.
  **Use the sign-in page here** (the identity provider's page inside the app) is offered only where the app can use
  it (`tvInAppSignIn()`): with `?tv=1` in a desktop browser and on Android TV, not in the Samsung TV app. The TV's
  browser couldn't run the usual sign-in for the app either: the identity provider would return there, to a page
  that isn't the TV app and has neither its PKCE verifier nor its storage.

### How the pieces fit

- `tizen/launcher/launcher.js` registers the media keys with `tizen.tvinputdevice`, checks the engine
  (`WebAssembly.validate` on a WasmGC struct type and on legacy `try`/`catch_all`, which Kotlin/Wasm compiles
  exceptions to), checks that the server answers (`/readyz`), and shows `<url>?tv=tizen` in a frame over the whole
  screen, which has the remote's keys.
- The web app runs from the server's origin, where Tizen's device APIs are not available
  ([Tizen Web Runtime](https://docs.tizen.org/application/web/guides/concepts/web-runtime/): "Tizen Device API can
  only be used with a locally packaged page"), and a page from the server can neither navigate to the launcher's
  `file://` page nor leave the app on its own (the runtime drops navigations to hosts outside
  `QUAY_TV_ALLOW_NAVIGATION` and `window.open` of them, without opening the TV's browser). So the launcher stays the
  app's page and the web app asks it over `postMessage` (the **bridge**):
  - The launcher says hello (`{type: 'quay-tv-bridge', version: 1}`) to the web app's origin whenever a page loads
    in the frame. The web app's `tv.js` (loaded before the app) accepts it only from its parent at `file://`, the
    origin of a Tizen app's packaged pages, and answers `{type: 'quay-tv', action: 'ready'}`.
  - `{action: 'open', url}` opens an http(s) URL in the TV's browser with `tizen.application.launchAppControl`
    (operation `http://tizen.org/appcontrol/operation/view`), naming the browser (`org.tizen.browser`) so no other
    app that claims the URL opens instead; only if the browser can't be launched does any app that takes the view
    operation get it. `{action: 'exit'}` closes the app (Back on Home, from the rail). The launcher acts only on messages from
    its frame's window at the web app's origin, and opens only http and https URLs (`tizen/launcher/bridge.js`).
  - A web app that doesn't answer within 3 seconds of loading (one from before the bridge) is opened as the whole
    page instead, as launchers before the bridge did: Back on its Home goes back through the history to the
    launcher page, which closes the app when it shows again (the web app notes the launcher's place in the history
    when it starts with `?tv=tizen`).
- In the frame, the web app is a third party to the launcher's `file://` page, and the TV's Chromium keeps its
  storage (local storage, IndexedDB with PowerSync's database) apart from the same server's storage as a whole
  page; it persists across launches. (The identity provider refuses to show in a frame anyway,
  `X-Frame-Options`.)
- `client/app/web/.../TvWeb.kt` detects TV mode, catches the remote's Back and media keys before Compose (on the
  window, while capturing), keeps the keyboard on Compose's canvas, and scales the density. In the TV app
  (`isTizenApp`) it sends every link (`openLink`, also Compose's `LocalUriHandler`) and Back on Home, from the rail (`exitTvApp`)
  over the bridge when the launcher answered (`hasTvBridge`); its pairing sign-in offers no identity provider's
  page (`tvInAppSignIn`) and opens the pairing page in the TV's browser (`tvExternalOpener`).
- `client/ui/shared/.../tv/` holds TV mode itself, for every platform: `TvRemoteScope` (D-pad focus, the focus
  ring, Back as a `NavigationEventInput`, leaving the app at the root), `TvPageFocus` (each page's first and
  remembered focus, after Android TV's `TvFocusMemory`), `TvLayer` (the same ring and keys in a menu or a dialog, which
  lies in a layer of its own over the page: put each one that a TV can open into it). The shared screens read `LocalTvMode` where TV mode
  changes them; the player reads `LocalTvRemote` for the media keys.

## Troubleshooting

- **"Quay can't be reached"**: the TV can't load `<url>readyz`. Check the TV's network; the launcher retries on its
  own and on OK.
- **"This TV's web engine is too old"**: update the TV's software. The message names the engine it found.
- **Links don't open in the TV's browser**: the launcher is from before the bridge, or the web app is (it then runs
  as the whole page); install the current launcher, deploy the current web app.
- **Debugging**: with Tizen Studio, a web app started in debug mode (Tizen Studio's *Debug As*, or
  `sdb shell 0 debug QuayMedia1.Quay` on TVs that support it) reports a port for Chrome DevTools; forward it with
  `sdb forward tcp:<port> tcp:<port>` and open `chrome://inspect`. (The GQ50Q64DAUXZG answers `closed` to both
  `sdb shell 0 debug` and `sdb reverse`; a test page on a computer of the same network that the TV app loads, and
  that posts what it sees back there, works instead.) Most of the app can also be debugged in a desktop browser with
  `?tv=1`.

## Known limits

- **Speed**: the whole UI is drawn by Compose (Skia) into one WebGL canvas. On a TV's 32-bit ARM chip that is
  slower than on a computer; TV mode leaves out the blur for that reason, but long rows of artwork still cost
  memory and frames. Not yet measured on the TV.
- **Video**: the player streams Quay's HLS (fMP4) through hls.js and Media Source Extensions, which Tizen's
  Chromium supports for H.264 and HEVC video with AAC audio. Surround tracks (AC-3, E-AC-3) depend on what the
  TV's MSE accepts; a track it refuses won't play. Not yet tried on the TV.
- **Sign-in with an old launcher**: a launcher from before the bridge can't open the TV's browser, so the TV app
  offers no **Sign in on this TV**; signing in from a phone with the code still works.
- **Links with an old launcher**: a launcher from before the bridge opens the web app as the whole page, where
  links can't reach the TV's browser; they open nothing.
