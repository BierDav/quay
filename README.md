# Quay

A small, private media server for films and shows, with native apps for
Android, Android TV and macOS, and the same app in the browser (Kotlin/Wasm),
served from the server's own address.

Quay keeps metadata (from TMDB and TheTVDB) in PostgreSQL and one web-ready copy of each
video (HLS, fMP4, every audio and subtitle track) in S3. Skip times for intros
and outros come from SkipDB, and can be set in the player and contributed back.
Everyone signs in through OpenID Connect; there are no local accounts and no
anonymous access. Nothing is transcoded while playing: a video is remuxed once,
when it is uploaded.

Enter your own HTTPS server address at sign-in. To prefill it, set `QUAY_SERVER_URL`
on desktop or build Android with `-PquayServerUrl=https://quay.example.org`.
Android and desktop use bundled strings by default. To enable remote translations,
pass `-PschmaehUrl=https://translations.example.org` to Gradle. Release builds
read the optional Actions variables `QUAY_SERVER_URL` and `SCHMAEH_URL`.

**Status:** repository skeleton and standardized data layer in place; core
features under active build.

| Document | Contents |
| --- | --- |
| [docs/design.md](docs/design.md) | data model, API, sign-in, upload and packaging, playback, clients |
| [docs/watch-sync.md](docs/watch-sync.md) | optional SerienStream watch-history sync |
| [docs/data-layer.md](docs/data-layer.md) | standardized Postgres → Go → PowerSync/Room & OpenAPI → KMP data layer |
| [docs/metadata.md](docs/metadata.md) | metadata sources compared; why TMDB, fetched on demand, with TheTVDB for its gaps |
| [docs/telemetry.md](docs/telemetry.md) | bugs, playback metrics, usage data and session replays in Sentry |
| [docs/tizen-dotnet.md](docs/tizen-dotnet.md) | native Samsung TV app, builds, remote controls and playback |
| [docs/samsung-tv.md](docs/samsung-tv.md) | legacy Samsung TV web launcher and browser TV mode |
| [api/openapi.yaml](api/openapi.yaml) | generated OpenAPI 3.1 contract (`quay openapi`) |
| [sync/sync-config.yaml](sync/sync-config.yaml) | PowerSync edition 3 sync streams |
| [sync/local-tables.yaml](sync/local-tables.yaml) | the synced columns the apps read, as Room tables |

## Layout

```
api/       Generated OpenAPI 3.1 contract (code-first from Go Huma handlers)
sync/      PowerSync edition 3 sync streams (sync-config.yaml)
server/    Go server & worker (`quay server | worker | migrate | openapi`), sqlc, schemagen
client/    Kotlin Multiplatform + Compose Multiplatform (Android phone, Android TV, Samsung TV, macOS Nucleus, browser Wasm)
tizen/     Samsung TV (Tizen) launcher packaged as Quay.wgt; opens the hosted web app in TV mode (no longer maintained)
docs/      Architecture, data layer, and metadata specifications
```

## Development

```bash
make generate        # Regenerate sqlc, api/openapi.yaml, PowerSync/Room schemas, KMP SDK
make check           # Drift checks, golangci-lint, squawk, Spotless, Detekt, Go & KMP tests, builds
```

See [docs/data-layer.md](docs/data-layer.md) for the entity, sync, offline
write, and testing conventions enforced across `server/` and `client/`.

### Native updates

The Client workflow publishes a full Android APK and macOS DMG each night
at 01:17 UTC, and after a push to `main` that an update cannot deliver.
Keep both Overdub archives with the release. They identify the builds that
can receive updates.

After checks pass on a push to `main`, the workflow builds cumulative
updates for the latest release, signs them with the repository's
`QUAY_OVERDUB_KEY` secret and publishes them on `overdub.quickme.at` and on
the `overdub` branch. Quay downloads the newest one from the server on
startup and applies it on the next start. The branch keeps all of them for
the choice in Settings.

Updates cover the screens, the players and the rest of the Android app's
code. What they cannot change starts a native release in the same run:
`client/core/api`, `client/core/data`, the manifest, Android resources,
dependencies, Overdub itself and the code around the macOS window. The run
summary says what needed it. Once it is out, later updates build on it.
Development builds and the web app run without Overdub.

In Android, Android TV and macOS releases, open **Settings** and press the
Quay version seven times to open **Developer options**. Choose a signed
update for this build or the bundled version, select **Apply**, then fully
quit and reopen Quay. On Android you can force-stop the app first. The
choice stays on this device until you select **Automatic updates** or install
another release. If a pinned update fails to start, Quay falls back to the
bundled version.

On Android, **Live preview controls** below the version puts Overdub's
controls around the app until it ends. They show a checkout on a computer
that the device trusts.

Android releases also offer newer ones from the server, and **Builds to try**
lists the builds of branches. `overdub share` in a checkout makes one and
prints its link, with a token of `overdub track token`. All Android releases
have one version code, so that Android lets them replace each other. The
token which opens the signing key on the server is the secret
`QUAY_OVERDUB_TOKEN`.

### Testing without a device

Player and TV UI changes can be proved on the JVM, without an Android emulator or a
device. Run these from `client/`:

```bash
# The shared player screen (ui/player) on a fake Nucleus player: playing,
# paused, buffering, failed, controls shown and hidden, and seeking, at phone
# (915×412) and TV (960×540) sizes, with the TV remote's D-pad and Back.
./gradlew :ui:player:jvmTest --tests 'quay.ui.player.PlayerOverlayTest'

# The same player with a server behind it: skipping intros and credits, setting
# skips and contributing them, and moving along the video by its thumbnails.
./gradlew :ui:player:jvmTest --tests 'quay.ui.player.Player*Test'

# The rest of the shared UI headless: screens, TV focus and D-pad, Connect.
./gradlew :ui:shared:jvmTest

# ExoPlayer (Media3) as the Android app builds it, under Robolectric with
# Media3's fake clock and renderers: HLS through the stream cache, 404 segments
# ending in a playback error, and a package still being made that waits on its
# playlist instead of failing.
./gradlew :app:android:testDebugUnitTest
```

The player tests save a PNG of each state to
`client/ui/player/build/screenshots/player/` (`phone-playing.png`,
`tv-controls-shown.png`, `tv-seeking.png`, …), and `:ui:shared:jvmTest` saves its
own to `client/ui/shared/build/screenshots/`. Add `-Dquay.screenshotDir=<absolute dir>`
to either Gradle command to save them elsewhere. Look at them: a test that passes can
still draw the wrong thing.

The shared player screen is the one the macOS and browser apps play on. Android's
own player screen (`client/app/shared`, `PhonePlayerScreen`) is not covered by
these until it moves onto the shared one; only its Media3 wiring is.

To drive the player in a test of your own, pass a `FakePlayer`'s `newPlayer` to
`PlayerScreen(newPlayer = …)` and play the decoder's part through its session
(`ready`, `buffering`, `fail`, `advance`, `end`); `showPlayer` in
`client/ui/player/src/jvmTest/kotlin/quay/ui/player/PlayerOverlayTest.kt` shows how.

These still need a real device (or, last, an emulator) as a final smoke check:

- hardware decoding: codecs, HDR, HEVC and the decoders' limits
  (the fakes take samples without decoding them)
- audio focus, media sessions, picture in picture, Cast and other system services
- Android View focus quirks: the TV's real key dispatch, `AndroidView` and
  Media3's `PlayerView` focus, the system Back gesture
- smoothness: frame pacing, scrolling and animation jank, startup time

### Calling the assistant functions

Assistants on a phone reach Quay through Android's AppFunctions (see
[docs/design.md](docs/design.md#assistants-on-the-phone)). On an emulator with
Android 16 or later and Quay installed, the shell can call them as they do:

```bash
adb shell cmd app_function list-app-functions --package io.github.bierdav.quay
adb shell "cmd app_function execute-app-function --package io.github.bierdav.quay \
  --function 'io.github.bierdav.quay.QuayAppFunctions#searchLibrary' \
  --parameters '{\"query\": \"Home Alone\"}' --brief-yaml"
```

To open the player that `playTitle`, `continueWatching` and `resumePlayback`
return, add
`--pending-intent-path property/androidAppfunctionsReturnValue.property/openPlayer`.

## Data & Licences

This product uses the TMDB API but is not endorsed or certified by
[TMDB](https://www.themoviedb.org/). Metadata is also provided by
[TheTVDB](https://thetvdb.com). Skip times come from
[SkipDB](https://github.com/SkipDB-TV/skipdb) under the
[ODbL 1.0](https://opendatacommons.org/licenses/odbl/1-0/). The apps use the
[Google Sans](https://github.com/googlefonts/googlesans) font under the
[SIL Open Font License 1.1](https://openfontlicense.org); Quay is not
affiliated with Google. Dolby, Dolby Atmos, Dolby Audio, Dolby Vision and the
double-D symbol are trademarks of Dolby Laboratories Licensing Corporation; the
apps show them for videos that carry these formats, and Quay is not affiliated
with, certified or licensed by Dolby.

## Licence

[MIT](LICENSE)
