# Quay on Samsung TVs through Tizen .NET (DotKt)

Status: **all of Quay's shared code compiles to .NET, and its pages open there:** signing in, profiles, Home, films and series, Search,
Account and Settings, and the player, all with the TV's remote. The library and the watch progress come through PowerSync, as in the
other apps. On a Samsung TV with Tizen 9.0 it runs against a real server: signed in, with a synced library, playing films
([what it showed](#the-player-on-a-tv)).
The tests of sync and playback use a fake service and player ([next steps](#next-steps)).

- `client/app/tizen/clrLib/` compiles PowerSync's Kotlin SDK, and Room 3 comes as packages. They run Quay's own `QuayDatabase` and sync it
  with a fake sync service ([data layer](#powersync-and-room)). On a TV they sync with a real one.
- `client/app/tizen/tests/Api/` signs in, browses, uploads progress and follows Quay Connect with Quay's own core/api and
  core/data, against a fake server on the same machine ([results](#what-ci-shows-today)).
- `client/app/tizen/tests/Screens/` draws the pages into pictures and operates them with the remote's keys
  ([how to run it](#running-the-screens)).
- Every library Quay needs has a CLR port in the BierDav forks. `.github/workflows/tizen-dotnet.yml` compiles Quay against them.
- The TV build uses Gradle to generate shared sources and DotKt to compile them for .NET.

This route runs the shared Compose UI natively on the TV. Kotlin is compiled to .NET IL by DotKt (0.9.42-bierdav.6), Compose
renders through skiko (Skia) into a GL surface, and video plays through Tizen's own player. The earlier web launcher
is no longer maintained ([samsung-tv.md](samsung-tv.md)).

## Architecture

```
┌──────────────────────────── Tizen .NET TPK (net6.0-tizen9.0, armel) ─────────────────────────┐
│ C# host (BierDav/dotktx.compose.tizen), run by the TV's own .NET                             │
│   window + EGL/GLES surface, frame clock, remote keys (EFL key names), Tizen player (HLS)    │
│        │  C ABI (tvscene.h): P/Invoke down, function pointers up                             │
│        ▼                                                                                     │
│ one native library (.so), compiled ahead of time by NativeAOT with its own .NET runtime      │
│   Quay.Tizen.dll ← DotKt (FIR → BIR → CIR → CIL), DotKt.Sdk.Mpp                              │
│     common:  Quay's commonMain of core/api, core/data, core/telemetry, core/player,          │
│              core/ui, ui/shared, ui/player + Gradle-generated sources (OpenAPI, …)           │
│     clrMain: CLR actuals + TV wiring (QuayTizenRemote, TvHost, QuayTizenApp)                 │
│   clrLib:    PowerSync's Kotlin SDK, a driver for androidx.sqlite over SQLite                │
│   DotKtX.*:  Compose, Room, paging, navigation3, ktor, koin, coil, kotlinx.serialization, …  │
│        │  P/Invoke                                                                           │
│        ▼                                                                                     │
│ libskiko.so (armel, in the TPK); SQLite and PowerSync's core are part of libtvscene.so       │
└──────────────────────────────────────────────────────────────────────────────────────────────┘
```

### Runtime on the TV

**The Kotlin code runs as a NativeAOT library inside the TV's own .NET 6.** Quay has run this way on a Samsung TV
with Tizen 9.0 and in Tizen's public packages under QEMU.

- **The TV we tested has .NET 6.0.9.** DotKt's output needs .NET 10, so
  the TV's runtime cannot load it as a managed assembly. A NativeAOT library brings its own runtime, and the .NET 6
  host only sees C functions.
- **The TV runs armel**, 32-bit ARM with the soft-float calling convention (`ld-linux.so.3`). SkiaSharp's
  library for Tizen is built that way. Hard-float libraries (`linux-arm`, armhf) cannot be loaded there. Every native
  library must be soft-float and need glibc 2.30 or older.
- **Garbage collection with both runtimes in one process on armel: settled on a TV.** 0.3.0 died at random there, such as on the page with
  the sign-in code after 4 s to 3 minutes: both runtimes stop their threads with the same signal, and the TV's CoreCLR crashes when it gets
  it on a thread of the library's. QEMU has another build of CoreCLR and never showed it. With signal 35 for the library and 34 for
  the host, the app survived 20 starts with forced collections and 15 minutes on the code page. See "Two .NET runtimes in one
  process" in dotktx.compose.tizen's docs/clr-notes.md.
- **Still open: a null dereference in the library ends the app on a TV** instead of becoming an exception, because the TV's kernel lets
  nobody but CoreCLR handle it.
- **Publish with .NET 11 and its compiler (ilc) 11.0.1 or newer.** ilc 10.0.x crashes on `DotKtX.Coroutines`. A program built with
  ilc 11.0.0 ends with SIGTRAP when it compares two maps (dotnet/runtime#136073, a .NET bug), which every
  `MutableStateFlow` with a map does at each update; Quay has 12 of those. `eng/NativeAot.targets` asks for 11.0.1 and fails the
  build on an older one. Every project that publishes a native program has to import it. .NET publishes no
  NativeAOT runtime for armel, so the `aot` lane builds it from source.
- **Root what is only reached through reflection.** DotKt calls some generic helpers through `MakeGenericMethod`, which
  the compiler cannot see. Without rooting, the first `runBlocking` of the data-layer tests hangs. `clrLib/tests/Aot`
  roots whole assemblies, which makes the test program 17 MB instead of 7 MB. `samples/kotlin-hello/AotRoots`
  (from the same revision of dotktx.compose.tizen as the TV host) lists the helpers and the members of collection interfaces in an rd.xml. Without it,
  opening a profile's database fails with "Missing projected member Contains", and `sortedBy`, `last { … }`, `removeAll { … }` and
  many more throw too, all only in the native program.
  - `eng/AotRoots.targets` runs the tool for the TV's library and all three native test programs. It names Quay's own assemblies and
    kotlinx.serialization's, whose enums and value classes then get code of their own in lists and maps. Naming all libraries only
    makes the program bigger.
  - `eng/MissingMembers.cs` ends a native test program with an error on any "Missing … member" and "missing native code" message,
    also when the code caught the exception.
  - **Sizes on Linux x64:** `ScreensAot`, which has all of Quay and Compose, is 68.4 MB (debug build). With the tool before
    dotktx.compose.tizen#9 it was 58.2 MB: the fix keeps 4,991 methods instead of 2,237, nearly all for Quay's own enums and value
    classes in helpers with several type parameters. `ApiTestsAot`, which roots every Kotlin assembly, is 43.5 MB, and `DataTestsAot`
    18.7 MB. Nothing has been built for the TV's armel yet.
  - Sorting a list or set *of an enum* threw until dotktx.compose.tizen#9. Quay's shared code never does that (searched on
    2026-12-22): its 8 places that sort take classes or map entries.

### Parts

- **Packaging.** Third parties may ship a .NET TPK with its own native `.so` files, called through P/Invoke.
  flutter-tizen and Avalonia's Tizen backend ship this way.
- **Host contract.** The C# host owns the window, the GL context, the frame clock, the remote and the player. The C ABI
  between it and the library is `native/include/tvscene.h` (dotktx.compose.tizen, branch `clr/scene-v3`), version 3. Quay's side is
  in [`app/`](../client/app/tizen/app/README.md):

  | `tvscene.h` | Quay |
  |---|---|
  | `tvs_init` (`data_dir`, `cache_dir`, `locale`, `density`, callbacks) | `QuayScene.kt`: `QuayTizenRemote(exitApp, openInBrowser)` from the `exit` and `open_browser` callbacks, a `TizenAuth` that outlives the GL context, and `QuayTizenApp(remote, auth, scope)`; `data_dir` goes to `QuayConnectionFactory`, `ProfileStore` and `ServerAddress`, `cache_dir` to `installImageLoader` |
  | `tvs_key_event_received` | Back and the media keys: `QuayTizenRemote.onKey`; all others: Compose |
  | `tvs_frame`, `tvs_resize`, `tvs_dispose` | the `ComposeScene` |
  | `player_command`, `video_rect`, `tvs_player_state_changed` | the Nucleus player API (`TvPlayers`), which Quay's `PlayerScreen` uses (`TizenPlayer.kt`); `PlayerVideoSurface` places the video |

  All `tvs_*` calls come on the GL thread, so they must not wait for the database or the network.

- **TV mode.** This mirrors `client/app/web/.../TvWeb.kt`, except for the size:
  - `TvHost` lays the window out 1280 dp wide (`TV_WIDTH_DP`), so that every page has its desktop layout. The browser app
    still has Android TV's 960 dp, which leaves its pages a phone's. It also provides a `LocalUriHandler` that opens
    the TV's browser, and wraps the content in `TvRemoteScope`.
  - `TvRemoteScope` provides `LocalTvMode`, `LocalTvRemote` and the focus root, and registers a
    `NavigationEventInput`. Back (`XF86Back`) calls `TvRemote.back()`, which dispatches through that input.
    It closes the player, then a page, then returns Home; at the root it calls `onExit`, which runs the host's
    `exitApp`.
  - Media keys become `RemoteMediaKey`s. The D-pad and OK reach Compose as ordinary key events.
  - This is for the shared pages. The app shows [Android TV's own screens](#android-tvs-screens) unless the build asks for these.
- **Build.** The project is a `DotKt.Sdk.Mpp` `.ktproj` that reads Quay's `commonMain` sources in place and
  compiles them in one kotc call:
  - Each module's `src/commonMain/kotlin/**/*.kt` goes into `DotKtCommon`, which becomes `-Xcommon-sources`.
    Those files are also added to `KotlinCompile`, because kotc takes every source positionally and the
    SDK's default glob covers only the project directory.
  - `clrMain/**/*.kt` holds the actuals.
  - The Compose and kotlinx.serialization compiler plugins come with `DotKtX.AndroidX.Compose.Compiler` and
    `DotKtX.Serialization.Core`.
  - The result is one assembly, `Quay.Tizen.dll`. DotKt's MPP is single-target and flat (no `-Xfragments`),
    so all seven modules become one module. `internal` spans them, which is harmless, but two modules must not
    declare the same top-level file-facade class (same package and file name). None do today.
  - DotKt has no stable binary interface: every library in the app must be built with the same DotKt version, now
    0.9.42-bierdav.6, and `eng/fetch-ports.py` skips packages built with another one.

### Android TV's screens

The app has two sets of pages, and the build chooses the one it shows; both are always compiled and tested:

| `-p:QuayTvScreens=` | Pages | Width | Focus |
|---|---|---|---|
| `android` (default) | Android TV's own (`ui/tv`) | 960 dp, as on Android TV | the pages', as on Android TV |
| `shared` | the desktop's (`ui/shared`) in TV mode | 1280 dp | `TvRemoteScope` moves it, draws the ring and scrolls |

The property also works as an environment variable, and `tizen-app.yml` asks for it when it is started by hand.

- **`ui/tv` stays an Android library.** `Quay.Tizen.ktproj` compiles its sources where they are, without a change; what they take from
  Android has a stand-in of the same name. `AndroidTvScreens.kt` does here what `TvActivity` does there.
- **tv-material** is `clrLib/TvMaterial`: eighteen files unchanged from Google's source archive, which the build downloads,
  and `Surface.kt` and `CarouselDefaults.kt` cut from longer ones. It is compiled into `Quay.Tizen.dll`, not beside it: DotKt evaluates
  default arguments in the assembly that calls, where the library's internal ones can't be reached (tmyt/dotkt#2723).
- **`TvOwnPages`** (ui/shared) switches off what `TvRemoteScope` does for the shared pages: a key comes to what has focus first, there is no
  ring and no scrolling of its own. Only the remote's Back and the player's controls stay as they are.
- **`eng/adapt-sources.py`** changes two things in the TV build's copy: one line for a DotKt bug, and the text that tells people without a
  server's address to fill in the sign-in page with the remote.

What the shared pages have and Android TV's don't:

- on Home the button that plays the first picture's title at once, its ratings, and a page for each row of the feed;
- translations of several texts, which are English in `ui/tv`.

The title page uses the same watchlist, like, dislike and watched actions and the same ratings as Android TV.
Focus follows the selected button when the row scrolls and returns to it from the episodes.

### Home previews

The desktop and Samsung builds share `PreviewPlayer.kt`. The player opens paused, seeks to the start of the
preview and plays a 25-second loop. Android TV's layout plays sound. The shared layout mutes the preview.
The poster stays visible while the stream opens. The TV displays video through the same transparent rectangle
as the main player, cropped to the featured title. Leaving the slide releases the preview.

The TV has one video plane. Both layouts stop the preview when a film, episode or trailer opens, including
playback started through Connect. A docked player keeps the plane and the audio while the viewer browses Home.

### Quay Connect

Both layouts use the shared `PlayerConnect` receiver. The app keeps one device ID across restarts. Choosing a
profile starts an authenticated WebSocket for that profile. The profile picker has no connection. To find the TV
from another device, open the same profile on both devices and keep Quay in front on the TV. Tizen pauses the
receiver when Quay is hidden. Returning to Quay starts it again.

The socket also carries processing updates. An unfinished title becomes playable once the server reports
playable segments. The player uses the full duration for the timeline and limits seeks to the available range.

On a 2024 Samsung TV, the native library from `f68e556d` running in the diagnostic host registered with Connect,
reported playback and handled Play, Pause, Resume, Seek and Stop. The test profile's saved positions matched
afterwards. No playable unfinished stream was available during that visit. The screen tests use a fake service
to check the transition from zero playable seconds to a playable film.

### Trailers

On both sets of pages, OK on Trailer opens Quay's player. The TV resolves the YouTube ID itself with the shared
`core/youtube` resolver and its own HTTP client. The stream URL only works from the address that requested it.
The native player receives the complete HLS master URL or progressive MP4 URL, with no Quay credentials or changes
to the query. Library playback's HEVC and surround settings stay separate.

The player starts a new trailer at zero and leaves the title's progress alone. It offers no skips, next episode or
preview thumbnails and does not restore a trailer after a restart. Back while playing docks it and returns focus to
Trailer. Play brings it back full screen. A failed lookup shows the player's error and retries as on Android TV.
When the server has no trailer, Android TV's pages omit the button and the shared pages keep their YouTube search.

A public film trailer checked on macOS offered 16 SDR variants from 144p through 1080p, with H.264 and VP9 video,
separate HE-AAC and AAC-LC audio groups and English WebVTT subtitles. The 720p H.264 video used MPEG-TS segments.
Samsung lists [HLS v10, multiple audio tracks and the rendition tags](https://developer.samsung.com/smarttv/develop/specifications/general-specifications.html)
for Tizen 9. Its [video specifications](https://developer.samsung.com/smarttv/develop/specifications/media-specifications/2025-tv-video-specifications.html)
list both video codecs but guarantee seamless switching only for bitrate and resolution changes. The master keeps
the audio renditions available. A single video playlist would lose them. If the TV reports a source or codec error
on HLS, the next retry asks for progressive MP4 first for that playback. A network error keeps the usual HLS preference.

On the same TV, the player opened a public trailer in Quay and reported advancing 640×360 H.264 video and
stereo AAC audio. Connect showed no library playback during the trailer. Check the following on a film and a series.

1. Press OK on Trailer. Check that the browser stays closed and that the picture moves with synchronised sound.
   Watch through quality changes and seek in both directions. Check for a frozen picture while the sound continues.
2. Once the controls hide, press Back. Check that the trailer plays in the corner with Trailer focused. Press Play
   to expand it, then Stop. Check that Trailer has focus again and the arrows reach the episodes.
3. Open the trailer again and check that it starts at zero. Check that no skip, next episode or preview pictures
   appear. Restart Quay during playback and check that the trailer stays closed and the title's progress is unchanged.
4. Check that a refused trailer shows the error card and retries in Quay. If the native player rejects HLS, check
   that the MP4 retry has picture and sound. Play a library video afterwards and check its sound and resume point.

Two things look like faults of the port and are the same on Android TV: when the player closes or docks over Home, the focus is on the
sidebar, and Back from Settings leads to the open profile, not to the button that opened them.

## Dependency matrix

Every library in `client/gradle/libs.versions.toml` that the shared modules (`core/api`, `core/data`,
`core/telemetry`, `core/player`, `core/ui`, `ui/shared`, `ui/player`) or a TV app use. Owner means the workstream porting it in
the current program. Package ids follow `DotKtX.<PascalCase root package>`, and
`client/app/tizen/Directory.Build.props` lists them as `QuayClrPackage` items. The status is that of 2026-12-22; the
summary of each CI run lists the packages that exist and the DotKt version they were built with. A port built with
another version counts as missing until it is rebuilt.

| Library (version) | Used by (commonMain) | CLR status / owner | CLR replacement / package |
|---|---|---|---|
| kotlin stdlib (2.5.0) | everything | patched DotKt 0.9.42-bierdav.6; its frontend is Kotlin 2.4.21 | DotKt.Stdlib (implicit) |
| kotlinx-coroutines-core (1.11.0) | everything; since the merge also `channels.ReceiveChannel` and `Flow.debounce` | ✅ published upstream (0.9.19) | `DotKtX.Coroutines` |
| compose-runtime (1.13.0) | everything UI | ✅ **dotktx.compose** (0.2.0-bierdav.91, from the release `ci-clr-compose-ui-91`); compiler plugin 2.4.21 from upstream | `DotKtX.AndroidX.Compose.Runtime`, `….Compose.Compiler` |
| compose-ui (1.13.0) | core/ui, core/player, ui/* | ✅ **dotktx.compose**, with text and skiko. skiko's native library must be armel. | `DotKtX.AndroidX.Compose.Ui`, `DotKtX.JetBrains.Skiko` |
| compose-animation, compose-foundation (1.13.0) | ui/* | ✅ **dotktx.compose** | `DotKtX.AndroidX.Compose.Animation`, `…Foundation` |
| compose-material3 (1.13.0) | core/ui, ui/* (39 files) | ✅ **dotktx.compose**, since build 83 | `DotKtX.AndroidX.Compose.Material3` |
| compose-material-icons-extended (1.7.3) | ui/shared (19 files), ui/player (3); 53 icons | ✅ taken from upstream: `eng/material-icons.py` copies the icons the shared code imports from Google's sources (Apache 2.0) and fails if one is missing | none; compiled into the app |
| compose-material3-adaptive (+layout, +navigation), navigation-suite (1.3.0 / 1.13.0) | declared on ui/shared, but **no commonMain imports** | not needed | drop from the TV build |
| compose-components-resources (1.13.0) | core/ui (`Res`, strings, fonts, drawables), ui/shared | ✅ **dotktx.compose** | `DotKtX.JetBrains.Compose.Components.Resources`. The generated `Res` comes from Gradle in CI, and the JVM resource collectors serve as the CLR actuals. `Quay.Tizen.ktproj` puts the files (strings, font, logo) in `composeResources/` beside the program; the TPK needs that folder in `res/`. |
| compose-ui-test, compose-ui-tooling-preview, compose-desktop-jvm | tests / JVM only | not needed | — |
| navigation3-ui (1.2.0) (+ navigation3-runtime, transitive) | ui/shared (5 files), which only use the runtime | ✅ **dotktx.compose** has the runtime | `DotKtX.AndroidX.Navigation3.Runtime` |
| androidx.savedstate (transitive, through lifecycle/navigation3) | ui/shared (`androidx.savedstate.serialization`, 1 import) | ✅ **dotktx.compose** | `DotKtX.AndroidX.SavedState` |
| kotlinx-io (transitive, through ktor) | core/data downloads and caches (3 files: `SystemFileSystem`, `Path`, `buffered`) | ✅ BierDav/ktor `ci-clr-dotkt` (0.9.3-clr.0.1.0-bierdav.19). `atomicMove` only renames, which suits Quay: a download's `.part` file is beside the final one. | `DotKtX.Kotlinx.Io`, `.Io.Bytestring` |
| navigationevent-compose (1.1.1) | ui/shared (6 files), ui/player (1), TV Back | ✅ **dotktx.compose** | `DotKtX.AndroidX.NavigationEvent.Compose` |
| lifecycle-viewmodel, -viewmodel-compose, -runtime-compose, -viewmodel-navigation3 (2.11.0) | ui/shared (14 files), ui/player (2) | ✅ **dotktx.compose** | `DotKtX.AndroidX.Lifecycle.*` |
| kotlinx-serialization-json (1.13.0) + compiler plugin | core/api (also `JsonElement`), core/data, ui/shared (routes: polymorphic `NavKey`) | ✅ published upstream (0.1.0; Core brings the compiler plugin). The fork's packages are no longer used. | `DotKtX.Serialization.Core`, `.Json` |
| kotlinx-datetime (0.8.0) | ui/shared `EpisodeRelease.kt` only; everything else uses `kotlin.time` | ✅ `clrLib/DateTime`, about 120 lines over .NET's dates and time zones: `LocalDate` (`year`, `month`, `day`, comparison, `Formats.ISO.parseOrNull`), `TimeZone.currentSystemDefault()`, `Clock.todayIn`, `LocalDate.atStartOfDayIn`. Porting the library is only worth it once Quay uses much more. | none; `Quay.DateTime` |
| ktor-client-core, content-negotiation, websockets, serialization-kotlinx-json (3.6.2); auth and logging for the generated client | core/api (WebSockets for Quay Connect), core/data (HLS downloads), the generated OpenAPI client | ✅ BierDav/ktor `ci-clr-dotkt` (3.6.2-clr.0.1.0-bierdav.19) | `DotKtX.Io.Ktor.Client` (with the WebSockets plugin and a CLR engine that `HttpClient { }` finds by itself), `….Client.Plugins.Contentnegotiation`, `….Serialization.Kotlinx.Json`. The engine has no WebSocket `pingInterval`; Quay sets none. |
| ktor-client-okhttp / cio / js | engines for the other targets | replaced | the CLR engine in `DotKtX.Io.Ktor.Client` |
| ktor-client-mock (3.6.2), paging-testing, turbine, kotlinx-coroutines-test | core/data's tests | ✅ the first from its authors' sources with a patch for a DotKt bug, paging-testing as a package, the others as a few lines | `clrLib/tests` |
| koin-core, koin-compose, koin-compose-viewmodel (4.2.2) | core/data (2 files), ui/shared (1) | ✅ BierDav/koin `ci-clr-dotkt` (0.1.0-bierdav.16) | `DotKtX.Koin.*` |
| coil-compose, coil-network-ktor3, coil-svg (3.7.0) | ui/shared (5 files) | ✅ BierDav/coil `ci-clr-dotkt` (0.1.0-bierdav.22) | `DotKtX.Coil3.*`. `clrMain/…/tizen/TizenImages.kt` adds the network fetcher and the SVG decoder, which Coil doesn't find by itself on .NET, and keeps 32 MB in memory instead of the default 77 MB. |
| haze, haze-blur (2.2.0) | ui/shared (3 files), ui/player (2) | ✅ BierDav/haze `ci-clr-dotkt` (0.1.0-bierdav.9) | `DotKtX.Haze`, `DotKtX.Haze.Blur` |
| materialkolor material-color-utilities (6.0.0) | ui/shared (1 file) | ✅ BierDav/MaterialKolor `ci-clr-dotkt` (6.0.0-bierdav.17) | `DotKtX.MaterialKolor.Utilities` |
| powersync-core, powersync's integration-room (1.16.3) | core/data (schema, connector, `ProfileSyncStore`, `ActiveProfileHost`, `QuayConnectionFactory`) | ✅ `clrLib/PowerSync`, upstream's own sources with a patch each, both for one DotKt bug | [PowerSync and Room](#powersync-and-room) |
| room3-runtime, room3-paging (3.0.3) | core/data, ui/shared, ui/player | ✅ BierDav/dotktx.compose `clr/room` (3.0.3-dotkt.0.2.0-bierdav.2); `docs/clr-notes-room.md` there has the differences | `DotKtX.AndroidX.Room3.Runtime`, `….Paging` |
| paging-common, paging-compose (3.5.3) | core/data, ui/shared (the lists on Home and in the library) | ✅ the same branch (3.5.3-dotkt.0.2.0-bierdav.2) | `DotKtX.AndroidX.Paging.Common`, `….Compose` |
| nucleus media-player, media-hls (3.0.6) | ui/player commonMain (`VideoPlayerState`, `createVideoPlayerState`, `MediaTrack`, `TrackType`, `InitialPlayerState`) | ✅ dotktx.compose.tizen `ci-clr-player-patched` (0.3.1-bierdav.21); Quay's `PlayerScreen` runs on it with a fake player | `DotKtX.Nucleus.MediaPlayer`: Nucleus' common player API over the Tizen player, which plays HLS natively. `docs/player.md` on its branch `clr/player-patched` lists what Quay uses. |
| media3 exoplayer/-hls/-ui/-session/-cast (1.11.1), mediarouter | Android actuals only | replaced | the Tizen player (**tizen-host**) |
| hls.js (1.7.4, npm) | browser actuals only | replaced | the Tizen player plays HLS natively |
| Schmäh compose SDK | core/ui (Gradle plugin and `quayString` actuals) | no CLR SDK | its runtime's common sources compiled unchanged (`clrLib/Schmaeh`), with the TV's own provider ([translations](#translations)) |
| tv-material (1.1.0) | `ui/tv` | ✅ `clrLib/TvMaterial`: the files `ui/tv` needs, from Google's sources (Apache 2.0) | none; compiled into the app ([why](#android-tvs-screens)) |
| androidx activity-compose, appcompat | Android apps; of activity-compose, `ui/tv` uses `BackHandler` | ✅ `BackHandler` in `clrMain/kotlin/androidx`, over navigationevent; the rest isn't needed | none |
| Kermit 2.2.0 (transitive through PowerSync) | wasm actual only | ✅ compiled into `clrLib/PowerSync`, with a writer for the console | — |
| androidx.sqlite, sqlite-async (2.7.1) | core/data (nonWebMain) | ✅ the same branch (2.7.1-dotkt.0.2.0-bierdav.2); `clrLib/Sqlite` has the driver, over SQLitePCLRaw | `DotKtX.AndroidX.Sqlite`, `….Async` |

### PowerSync and Room

The TV app uses the same two libraries as the other apps, **Room 3 and PowerSync's Kotlin SDK,** and the same code around them: core/data's
`nonWebMain`, where Room owns the connections and PowerSync works on them ([data-layer.md](data-layer.md)).

- **Room, paging and androidx.sqlite** are packages from [BierDav/dotktx.compose](https://github.com/BierDav/dotktx.compose/tree/clr/room),
  made from their authors' sources and tested with Room's and paging's own tests, on .NET and as native programs.
- **Room's code for `QuayDatabase`** comes from KSP. It is the same for every platform without reflection, so the TV build compiles what
  Gradle generates for the browser (`:core:data:kspKotlinWasmJs`). A row, a query or a table needs nothing more on the TV.
- **PowerSync** is compiled here, from the source JARs its authors publish. `eng/MavenSources.targets` downloads them and checks their SHA-256.

`client/app/tizen/clrLib/` holds:

- **`Sqlite`**: a driver for androidx.sqlite's interfaces over SQLitePCLRaw (`NativeSqlite.kt`).
- **`PowerSync`**: the SDK's `common` and its integration with Room, 1.16.3, and the logger Kermit. `clrMain/` has the platform's part,
  such as `DatabaseDriverFactory`. `POWERSYNC_DEBUG=true` in the environment makes it log what it syncs.
  - `powersync.patch` changes four files and `integration-room.patch` one, each for one DotKt bug ([below](#dotkt-bugs-that-quays-code-runs-into)), and nothing else.
  - Not compiled: attachments, and RSocket, which is for HTTP clients that can't hold back a stream. ktor's CLR engine can: while the
    database couldn't store anything, less than half of 40 MB left the service.

The sync's logic is in **PowerSync's core extension for SQLite,** in Rust, which the SDK calls through SQL. On the .NET runtime it is
upstream's library beside the program (`eng/PowerSyncCore.targets`). In a native program it is linked in, with SQLite itself
(`eng/Sqlite.targets`, `eng/sqlite.c`), and every connection has it from the start.

- **The TV's comes from [BierDav/powersync-sqlite-core](https://github.com/BierDav/powersync-sqlite-core/tree/tizen-armel).** Upstream's
  library for ARMv7 is hard-float, and the TV's programs are soft-float. The fork builds upstream's unchanged 0.5.5 for
  `armv7-unknown-linux-gnueabi`; its release `ci-armel-0.5.5-1` is pinned by SHA-256 in `eng/fetch-ports.py`.
- **Moving to another version of the SDK** means the core that this version pins: `PowerSyncCore.targets`, `fetch-ports.py` and a
  build in the fork, all three.
- The core and the SDK are under the Apache License 2.0 (core: "Copyright 2023 Journey Mobile, Inc."). The TPK has the core's licence
  and notice in `res/powersync-license.txt`.

**An update keeps the database of 0.4.0 and later,** the first version with Room. `tizen-app.yml` tests that with the published 0.4.0. It
syncs a library, plays a film while the server refuses what it uploads, and ends. Then this version starts without the server,
`app/test/compare-databases.py` compares every table row by row, and with the server back it uploads what waited.

Two others were considered. PowerSync's .NET SDK uses Newtonsoft.Json and reflection throughout, and NativeAOT removes what only
reflection reaches. A client of our own on the core would repeat what the Kotlin SDK does.

**SQLite on the TV.** Native programs compile SQLite's own source, with the version and options of SQLitePCLRaw's package. That package
(`lib.e_sqlite3` 2.1.14) has a `libe_sqlite3.so` for `linux-armel` too, but it is code for ARMv5 and calls the helpers an ARM kernel can
map at `0xffff0fc0`. A kernel built without `CONFIG_KUSER_HELPERS` ends such a process, and QEMU always has them, so no test here would
show it. The fork's build of the core looks for them in every way that code can get such an address (`tool/check_kernel_helpers.py`:
literals, `movw` with `movt`, `mvn`), and finds none.

### Translations

Quay's texts come from Schmäh, as in the other apps (docs/design.md). `clrLib/Schmaeh` compiles the runtime of its Kotlin SDK, in the
version that `gradle/libs.versions.toml` names, from the archive that Gradle has fetched and checked.

- **What the TV has kept shows first** (`TvTranslations.kt`), then Schmäh is asked. The SDK's own `SchmaehProvider` asks first and waits
  up to four seconds, so each start would begin in English. Reading, checking and asking happen off the thread that draws.
- **Schmäh is asked** at the start and every 15 minutes, or every minute until it answers. A translation that is published meanwhile
  shows without a restart.
- **The language** is the TV's or the one chosen in the settings, which `language.txt` in the app's data folder keeps.
- **Without a translation** a text is in the English that is built in. The page after an error always is, and so is all that is
  written in the code instead of `strings.xml`.
- **The catalogue must be main's.** The TV asks for translations of exactly the texts it was built with, named by a digest that Gradle
  computes from `strings.xml`, and only main's builds upload theirs. With texts that main never had, all of the app would be English.
  So new texts go to main first; `eng/check-texts.sh` compares the file with main's history, and "Texts are main's" in the TV app's
  workflow fails otherwise.

`tests/Screens` has the tests, against `FakeSchmaeh`.

## expect/actual inventory

Every `expect` in Quay's client modules (`grep -rn 'expect ' client --include='*.kt'`), with its actuals and the
CLR decision. The CLR actuals live in `client/app/tizen/clrMain/kotlin/` (✅ written, 🚧 stub). Those of core/data,
core/player and core/ui, ui/shared and ui/player compile with Quay's code; only those of core/data have run.

| expect (module, file) | Android | JVM (macOS) | Wasm (browser) | CLR (Tizen) |
|---|---|---|---|---|
| `val IoDispatcher: CoroutineDispatcher` (ui/shared, `IoDispatcher.kt`) | `Dispatchers.IO` | `Dispatchers.IO` | `Dispatchers.Default` | ✅ `Dispatchers.Default` (thread pool; switch to `IO` if DotKtX.Coroutines adds it) |
| `internal fun ImageRequest.Builder.readablePixels()` (ui/shared, `connect/ConnectTint.kt`) | `allowHardware(false)` | `this` | `this` | ✅ `this` (Skia bitmaps are readable) |
| `internal fun formatEpisodeDate(date: LocalDate, tag: String): String` (ui/shared, `screens/EpisodeRelease.kt`) | `DateFormat` best pattern | `ofLocalizedPattern("MMMd")` | `Intl.DateTimeFormat` | ✅ own English and German patterns, English for any other language ([below](#what-the-app-takes-from-the-tv)) |
| `internal val wheelStep: Dp` (ui/shared, `connect/WheelStep.kt`) | 64 dp | 10 dp on macOS, 32 dp elsewhere | 1 dp | ✅ 32 dp (only a USB mouse scrolls on a TV) |
| `@Composable internal fun PlayerVideoSurface(player, contentScale, modifier)` (ui/player, `PlayerVideoSurface.kt`) | Nucleus `VideoPlayerSurface` (Nucleus plays through media3 there) | Nucleus texture view (`TextureView`) | `<video>` → WebGL texture | ✅ a transparent hole: the TV plays on a plane under the GL window, and the `Box` tells it where (`TvVideoOutput`) |
| `internal val playerOwnsSubtitles: Boolean` (ui/player) | false | `textureSink != null` | true | ✅ true (Compose draws subtitles over the HUD) |
| `internal fun displayLanguage(tag: String): String` (ui/player) | `Locale.forLanguageTag(tag).displayLanguage` | same | `Intl.DisplayNames` | ✅ own table of 42 languages in English, else the tag; .NET would need ICU for it ([below](#what-the-app-takes-from-the-tv)) |
| `@Composable internal fun ProvideTranslations(uiTag, content)` (core/ui, `i18n/QuayLocalization.kt`) | Schmäh | Schmäh | `content()` (no Schmäh wasm SDK) | ✅ Schmäh, what the TV has kept first |
| `@Composable fun quayString(resource, vararg args)` (core/ui) | Schmäh lookup | Schmäh lookup | `stringResource` | ✅ Schmäh lookup |
| `expect interface QuayConnectionFactory` (core/data, `sync/QuayConnectionFactory.kt`) | typealias `PersistentConnectionFactory` | typealias `PersistentConnectionFactory` | interface → `WebConnectionFactory` | ✅ typealias `PersistentConnectionFactory`, made with the data directory (`Application.Current.DirectoryInfo.Data`) |
| `internal fun openDatabase(...)` (core/data) | Room, with PowerSync on its connections | the same (`nonWebMain`) | SQLite's web worker | ✅ the same `nonWebMain` as Android and the JVM ([above](#powersync-and-room)) |
| `expect object QuayDatabaseConstructor` (core/data, `db/QuayDatabase.kt`) | KSP | KSP | KSP | ✅ KSP's code for the browser |
| `@Composable fun PreviewPlayerSurface(streamUrl, startPositionSeconds, muted, active, onFirstFrame, modifier)` (core/player) | media3 ExoPlayer | Nucleus `VideoPlayerSurface` | `<video>` | Nucleus with the TV's video plane, shared with the main player. See [Home previews](#home-previews). |
| Compose resources' generated `expect` resource collectors (core/ui, generated) | generated | generated | generated | ✅ Gradle's `jvmMainResourceCollectors`, read in place |

## Signing in on the TV

The app has no web page to sign in on, so another device approves the TV's code, as for Android TV and the browser app on a TV:

1. The TV asks `POST /v1/auth/pairings` for a code and shows it with a QR code of `/pair?code=…`.
2. Someone opens that on a phone, signs in there and approves the TV.
3. The TV polls `POST /v1/auth/pairings/poll` and gets its own session once.

| Part | State |
|---|---|
| codes, polling, new codes after a declined or expired one, retrying (`TvPairing`, `TvPairingRunner` in ui/shared) | ✅ shared code, tested on .NET |
| which profile is signed in; several profiles and their photos, a default one, switching, signing any of them out (`clrMain/…/tizen/auth/TizenAuth.kt`, WebAuth's counterpart) | ✅ tested against the fake server |
| keeping the sessions (`ProfileStore.kt`) | ✅ `profiles.json` in the app's data folder, readable by the app only, replaced in one step |
| the screens (`SharedTvSignInScreen`, `SharedSignInScreen`, `SharedProfilePickerScreen`) | ✅ shared; drawn and operated in `tests/Screens` |
| wiring in `QuayTizenApp` and `TizenSignIn`, as `WebApp` in app/web's `Main.kt` | ✅ the same; once signed in, a message says that films don't show yet, until `QuayApp` is wired |
| the server's address (`ServerAddress.kt`) | ✅ tested; [below](#the-servers-address) |
| the TV's name for the approval question | ✅ from the host ([list](#what-the-host-provides)) |

- **The token is not encrypted.** Tizen keeps other apps out of the data folder. `Tizen.Security.SecureRepository` could encrypt the
  file's key; the host passes one that nothing uses yet ([list](#what-the-host-provides)).
- **After a screen with nothing to focus, the arrow keys do nothing.** `TvRemoteScope` (ui/shared) passes focus on once. If nothing
  can take it then, as on the loading screen or while every button of `SharedTvSignInScreen` waits for the code, it stays on the
  root, from where Compose's arrow keys don't lead to a child. The TV build avoids it: `QuayTizenApp` gives focus to each new screen,
  and `TizenSignIn`'s own button is always enabled. The page with the address counts as a screen of its own: its field and button
  are disabled while it saves, and when that took longer than about two frames, the page with the code had no focus and no key
  did anything (seen once in CI; `tests/Screens` has a slow save for it). By its code the browser app on a TV has the same problem
  with "Sign in on this TV"; nobody has tried that yet.
- **There is no token refresh.** A session ended on the server shows as failing requests, as in the browser app. Signing out
  still works then.
- **HTTPS** works without anything from the TV ([below](#what-the-app-takes-from-the-tv)).
- **Starting needs no server:** a TV with one profile opens it from the file.

### The server's address

As in the Android app: the address saved on the TV, else the one built in, else the app asks for it.

- **Built in:** the MSBuild property `quayServerUrl`, named like Android's Gradle property and empty by default. Give it as
  `-p:quayServerUrl=https://…` or in the environment; it must not be committed. The build refuses anything but an HTTPS address
  without a path, and leaves the address out of the message.
- **Saved:** `server.txt` in the app's data folder, written when someone types an address and when a sign-in succeeds. So an update
  that builds in another address leaves a TV on the server it uses.
- **Asked for:** ui/shared's `SharedSignInScreen` has the address field. The screen with the code, `SharedTvSignInScreen`, has
  neither a field nor a button to change the address, so `TizenSignIn` puts a button below it; the remote's Back returns to the
  code. Android TV has both on one screen (ui/tv `TvSignIn.kt`), which isn't shared.
- **Typing** uses the TV's keyboard ([below](#what-the-host-provides)). Go on the keyboard continues with the address.
- Each profile keeps its own server, so no session is ever sent to another one.

### What the app takes from the TV

Tizen 9.0's public packages have all of this, but Samsung's build may differ, so the app works without it. CI runs it both ways,
in Tizen's own .NET under QEMU: with nothing but Tizen's .NET, and with Tizen's OpenSSL, certificates and time zones.

| | On Tizen 9.0 | In the app | Costs |
|---|---|---|---|
| OpenSSL | 3.0.13, which Tizen's .NET links with | the TV's if it has version 3, else its own copy (Tizen's package) | 2.9 MB |
| certificates | `/etc/ssl` | Mozilla's (2026-12-03), and the TV's as well if they can be read | 0.2 MB |
| ICU | 74 (35 MB) | not used: `InvariantGlobalization`, and own tables for the short date of an episode (English, German) and the names of 42 languages (English) | nothing |
| SQLite | not used | 3.54.0, compiled into `libtvscene.so` | about 1.5 MB |
| time zones | `/usr/share/zoneinfo`, `/etc/localtime` | the zone from the host, with the TV's rules for it, else a fixed offset from UTC until the next start | nothing |

**`dlopen` is not in `libc.so.6` before glibc 2.34**, and the TV has 2.30: `DllImport("libc")` finds it on a PC and not on the TV.
`NativeLibrary.TryLoad` works on both.

**.NET misses the skipped midnight in Chile** (2026-09-06) with Tizen's time zone files, which only have the rule for it, and is an hour
off for that day. With a PC's files, which list every change, it is right. An episode may come an hour early there; nothing else.

**Under QEMU**, with nothing but Tizen's .NET 6.0.9 and at 960 × 540, all parts of `app/test` pass, and so they do with Tizen's OpenSSL,
certificates and time zones: typing the server's address, signing in two profiles over HTTPS with the remote, choosing one, a refused and a public certificate, a lost GL context, starting
again. At rest no frame is drawn, and the process has about 400 MB, of which 124 MB are there before the library is loaded; both
include QEMU and Mesa's software renderer. It is a measure of growth, not of what a TV will show.

## What the host provides

Version 3 of `tvscene.h` (dotktx.compose.tizen, `clr/scene-v3`; its `docs/clr-notes.md` describes the text input) was made from Quay's
list. On the TV we tested the window, rendering, key input and keyboard while entering the server address and requesting a code.

| | Quay's use | Without it | Host's source |
|---|---|---|---|
| TV's name | the approval question on the phone, and the reports to Sentry; later the device list of Quay Connect | "Samsung TV" | `SystemSettings.DeviceName`, else the model |
| text input | the server's address; later Search | nothing can be typed | a hidden `TextField`, which brings up the TV's keyboard |
| hidden, shown, low memory | low memory empties the image cache; the UI's lifecycle goes to CREATED and back, and the player pauses | | `OnPause`, `OnResume`, `OnLowMemory` |
| time zone, offset from UTC | when an episode stops being announced as coming (`TimeZone.useAsDefault`) | .NET's own lookup, which may give UTC on a TV | `SystemSettings.LocaleTimeZone` |
| key for the saved sessions | not used yet; could encrypt `profiles.json` | the file is only protected by its folder | 32 random bytes in `SecureRepository.DataManager` |

- **OK opens the keyboard, focus alone doesn't:** it takes the arrow keys, so nobody could get past a field. Back closes the keyboard only.
- **A key that is missing at one start may be back at the next,** so data that can't be decrypted must not be deleted.
- **After "hidden" the system may end the app** without another call. What must be saved starts before the call returns.
- **The sync pauses a minute after "hidden"** and goes on with "shown", as on Android's phones (`SyncWhileInUse.kt`). Until then it
  uploads what was just written, such as how far a film was watched. A video that plays keeps the app in sight; when something else comes
  in front, the player pauses. An Android TV never pauses its sync, because it stays a target for Quay Connect; once this app is one too,
  that has to change here.

**HEVC and surround sound.** The app plays the server's HLS stream as it is; the TV's player gets every picture size in it. By Samsung's
[table for 2024 TVs](https://developer.samsung.com/smarttv/develop/specifications/media-specifications/2024-tv-video-specifications.html)
they decode HEVC up to level 5.1 or 5.2, AC-3 and E-AC-3 5.1, but no DTS, which the server doesn't store either. The table is for web
apps, and lists Main 10 for some TVs only. A 2024 TV played AC-3 and E-AC-3 5.1 with this app on 24 December 2026: a clip of
each, in which one speaker after the other says its name, and a film in HEVC with AC-3. A person in front of it saw and heard that.

- **Surround sound has to be asked for** (`TizenPlayer.kt`): with `?surround=only` the server lists each language once, in surround
  sound where the film has it. The player can't be asked whether it plays that. If it says that it lacks the codec, and the title has
  surround sound, the stream opens again in stereo, and so does every later one while the profile is open. After any other error, and
  after standing still for 15 seconds, just that video goes on in stereo: then it is more often the network, or another app that took
  the player. A lost connection changes nothing. The library knows only which titles have surround sound, not which stream of a series.
- **A picture the TV can't decode** is tried again without end. After the second such error in a row the player says "This device can't
  play the video's format" (`PlayerSession`, ui/player).
- **The player's settings have no choice of resolution on a TV.** The TV's player reports its audio and subtitle tracks only, so there is
  nothing to choose from, and `tests/Screens` checks that the menu stays away. Offering it would take a server that lists one resolution
  only, as `?video=hevc` does for the codec.

**The player on a TV** <a id="the-player-on-a-tv"></a>was tried on a 2024 TV with Tizen 9.0 on 24 December 2026, with a build that also
had the test port and surround sound. A person in front of it said what it showed and played: the app can't see the video.

- **H.264 with stereo AAC and HEVC** (8 bit, 1080p, 6.8 Mbit/s) play with picture and sound. The HEVC film changed from its 720p to its
  1080p version without a fault; both are HEVC.
- **From H.264 to HEVC in one stream the picture freezes.** The server lists that for a film uploaded in HEVC until its converter has made
  the 720p version HEVC too. A film stays that way if the conversion failed three times, while S3 has no room for it, or if it was ready
  before migration 00017, which queues only what comes after it. In a test clip the old picture stood still while the position ran on for 26
  seconds; then the player buffered without end, and reported no error. So the app asks for `?video=hevc` (`TizenPlayer.kt`), and the server
  then lists one codec only. A film that has only H.264 stays as it is. So does every film on a server that doesn't know the question yet.
  The price: such a mixed film has no 720p version, so on a slow connection the TV has no smaller picture to fall back to.
- **A stream that stands still opens again** where it stood, after 15 seconds of buffering without progress: `PlayerSession` (ui/player)
  does that on every platform. The new stream loads from nothing and drops what the old one had buffered. So on a connection too slow for
  the only picture there is, that can go on without end. It doesn't notice a frozen picture while the position runs on.
- **HDR10 showed no picture.** Two test clips (Main 10, PQ, 1080p and 4K) played with sound, and the position ran on. The cause isn't
  known; the clips didn't go through Quay's own player page.
- **A film opens in 5 to 8 seconds, and at other times in 11 to 15,** probably because of the connection. Of 14 seconds, about 5 went by
  until the server's list was there, and 8 while the player filled its buffer with the 720p version. With one second of buffer
  (`Player.BufferingTime`) a clip opened in 1.9 seconds instead of 4.9. The app doesn't set that yet.
- **`?video=hevc` leaves one codec in the list:** 720p and 1080p in HEVC, both with AC-3. The TV began with 720p and went to 1080p within
  two minutes, without standing still.
- **Down in the credits puts the focus on "Next episode".** The player's buttons show focus by their fill, without the ring.
- **After a restart the app opens where it was,** at the page and the scroll position. Going back up to the big picture's button with the
  arrow keys left Home scrolled: the picture's upper half stayed off the screen. Since then Up leads to the very top, on the pages of
  titles as well, and also when the button has the focus from the start (`tvPageTop` in `TvSnapScroll.kt`).

**The screen stays on while a video plays,** also while it waits for more of the stream, as Android's app asks for. The host knows the
player's state itself (`app/host/AwakePlayer.cs`) and lets go on pause, at the end, on an error, when the video closes and when the app
ends; `tests/Host` checks that. `ScreenSaver.cs` then calls `screensaver_reset_timeout` of the TV's `libcapi-screensaver.so` every 30
seconds, as Samsung's own Flutter plugins do. That library is on no computer, so whether a TV obeys is open; the log says if it refuses.

**A TV where Compose finds no font must not end the app.** Quay's texts have their own font, but the player's subtitles name none
(`ui/player` `PlayerScreen.kt:140`, with the player's own style). Compose then looks for "Noto Sans", "DejaVu Sans" and "Arial". If
there are none of these, Skia takes the system's default, but only if its name is one that the system's font configuration asks for.
Otherwise Compose throws "Could not load font", also when other fonts are installed. A TV's own fonts and configuration are not public.
So `TvHost` gives Quay's font the names that Compose looks for last. A font of the system still comes first where it has one of the
other names. Letters that neither has show as boxes: Quay's lacks Chinese, Japanese and Korean, but has Arabic, Hebrew, Hindi, Thai,
Greek and Cyrillic.

`tests/Screens` tries all kinds of fonts natively, first without any font, then with those of Tizen's emulator (`default-fonts-sdk`),
where Chinese and Korean letters must show too. Tizen's font configuration has links to absolute paths. QEMU follows them on the
computer it runs on, so the test puts the files in their place.

**Not needed:** the network's state (only downloads ask whether it is metered, and the TV has none), the app's version (no screen
shows it), a safe area (`TvWindowInsets` is fixed), links into the app, and a second player for Home previews.

## Kotlin features Quay uses that DotKt marks unsupported or different

Checked against `docs/user/supported-features.md` and `docs/user/kotlin-on-clr-differences.md` in tmyt/dotkt
(SDK 0.9.37), over the six common source sets. The bugs below are those of the patched 0.9.42-bierdav.6.

| Feature in Quay | Where | DotKt | Impact / action |
|---|---|---|---|
| Kotlin **2.5** language/stdlib (Quay builds with 2.5.0) | everywhere | frontend is 2.4.21 | Quay's commonMain uses no 2.5-only syntax: no `when` guards, `$$` strings or explicit backing fields were found. |
| Kotlinx libraries other than coroutines/atomicfu | everywhere | ❌ "each needs its own CLR port" | the [matrix](#dependency-matrix) |
| `kotlin.time.Instant`, `Clock`, `Duration`, `TimeSource`, `TestTimeSource` | 18 files (core/*, ui/*) | not listed in the matrix | **Resolves.** `Instant.parse` and `Instant` columns work in the data-layer tests. |
| `kotlin.concurrent.atomics` (`AtomicBoolean`, `AtomicLong`, `incrementAndFetch`) | ui/shared | not listed | unverified until ui/shared compiles |
| `kotlin.uuid.Uuid` (`@OptIn(ExperimentalUuidApi)`) | core/data `ProgressSlotId.kt`, `ProfileSyncStore.kt` | not listed | **Resolves**, and works in the data-layer tests. |
| `@kotlin.concurrent.Volatile` | core/data `StreamCache.kt`, ui/shared `QuayConnect.kt` | not listed | **Resolves** (CI run 3). Whether it emits the CLR volatile modifier is unverified. |
| `KClass.simpleName` (`failure::class.simpleName`) | core/data `HlsHttp.kt` (timeout detection by exception class name) | reflection not listed | **Resolves** (CI run 3). It only matches if DotKt keeps ktor's Kotlin class names; untested, switching the check to `is HttpRequestTimeoutException` is more robust. |
| `::class` in kotlinx.serialization `polymorphic(NavKey::class) { subclass(...) }` | ui/shared `QuayApp.kt` | class literals ✅ (generics are reified) | Depends on the serialization port's `KClass` support. |
| `@JvmInline value class` | core/data `model/Types.kt` (6 ids) | ✅ "value class is a real class", `@JvmInline` not required | Ids are boxed objects on the CLR. That costs allocation, not correctness, and `@JvmInline` must still resolve as an annotation. |
| `Double`/`Float`/`Boolean` → `String` (`toString()`, templates) | see [below](#booleans-and-decimals-as-text) | ⚠️ .NET formatting: `4.0` prints as `4`, `true` as `True` | One request parameter, fixed for the TV build, and one label. |
| `String.format` (Java `%d` style) | **none** in commonMain (tests only) | ⚠️ .NET composite format | No impact. |
| `Regex` | 6 files | ✅, with documented option differences | Check the patterns used for HLS playlist parsing (`core/data/download`). |
| User `CharSequence`/`Appendable` implementations | none | ❌ | No impact. |
| `internal` across modules | 7 modules in one assembly | `internal` = assembly | No impact: everything compiles into one assembly. |
| Flat MPP (no intermediate source sets) | Quay uses `commonMain` + per-platform sets only | ✅ flat split only | No impact (no `nonWebMain`-style intermediate sets in these modules). |

### Booleans and decimals as text

DotKt prints `true` as `True` and `2.0` as `2`, by design. A search of the compiled code of all seven modules (JVM bytecode, where
every conversion names its type, boxed values included) found two places outside logs and `toString()` of data classes:

- **`CatalogApi.listTitles`** in the generated client sent `available=True`. The server's Go parser happens to accept
  that, but `api/openapi.yaml` only allows `true` and `false`. `eng/adapt-sources.py`
  makes the TV build's own copy of the client, which writes `true` or `false`. The other apps compile the client Gradle
  generates. The script fails if a new API brings another such parameter.
- **`PlayerOptions.kt:355`** (ui/player) shows the speed as `"$rate×"`: `2×` instead of `2.0×`, which is harmless.

JSON is not affected: kotlinx.serialization writes `true` and `90.0`.

### DotKt bugs that Quay's code runs into

The TV build uses the owner's patched DotKt, 0.9.42-bierdav.6
([what it fixes](https://github.com/BierDav/dotkt/blob/patched-0.9.42-bierdav.6/eng/patched/README.md)). Every package has to come
from a build with the same version. ILVerify finds nothing wrong in all seven modules any more, and no page needs a change to the
shared code. What 0.9.41 got wrong and this one doesn't, checked by running it: a suspend call inside `try` in a loop, `?:` with
nullable numbers, mixed widths in a comparison, the order of statements in suspend functions, `takeIf` on a function value, and
navigation's `entry<T> { … }`, and `containsAll` with an inlined lambda in its argument.

Five patterns are still wrong. The shared code stays as it is, because the fixes should go into DotKt. The TV build changes these
places in a copy that only it compiles (`WORKAROUNDS` in `eng/adapt-sources.py`):

| Pattern | Places | What happens |
|---|---|---|
| function reference passed as a `fun interface`: `flow.collect(keeper::setStack)` | core/player `PlaybackTelemetry.kt:47`, ui/shared `restore/UiStateKeeper.kt:308`, ui/player `ConnectPlayerReceiver.kt:116`, `PlayerRestore.kt:27` | does not compile |
| suspend lambda in the arguments of `this(…)` | ui/shared `connect/ConnectServer.kt:43` | does not compile |
| function reference passed as a suspend function: `flow.onEach(writer::reconcile)` | ui/shared `screens/TitleActions.kt:120` | silent: `NotImplementedError` when it runs, on every page |
| suspend override with a type parameter of its own that drops a generic result: `override suspend fun <R> withAllConnections(action: suspend (…) -> R) { write { action(it, …) } }` ([tmyt/dotkt#2678](https://github.com/tmyt/dotkt/issues/2678)) | core/data `sync/QuayConnectionFactory.nonWeb.kt` (`ClosingRoomPool`), and PowerSync's `RoomConnectionPool` | does not compile |
| suspend lambda (`withContext`, `async`, `mapLatest`, …) that ends in a call or property declared `T?`, when the function around it returns another type | none at the moment; it was in ui/shared `connect/ConnectControls.kt` | silent: the result is cast to the return type of the function around it, `InvalidCastException` |

A suspend lambda with two unnamed parameters, as in `onRequest { _, _ -> … }`, is wrong, too, and silent: it gets the wrong values and throws
`InvalidCastException`. Naming one of them avoids it (`TvTranslations.kt`).
The shared code has one, in `awaitOnline` of ui/shared's `connect/PlayingNow.kt`, which nothing on a Samsung TV calls.

PowerSync's SDK meets a sixth, `nullable-body-suspend`: a suspend call with `T?` or `List<T>` of a type parameter as its type argument, as
in `readLock { it.getOptionalAsync(…) }`, does not compile ("Unconsumed lowering fact on BirCallInstance"). `clrLib/PowerSync/powersync.patch`
avoids it, with a remark at each place.

What avoids them: a lambda in place of the reference, a function in place of the lambda in `this(…)`, and for the last one a `val` with its type for the lambda's
result, or a suspend function of its own where that type is a type parameter.

Three more are wrong and not used: a string straight from a C# method as a `CharSequence`, as in `reader.ReadToEnd().split("\n")`
(`EntryPointNotFoundException`; a `String` variable avoids it), `substring(n)` passed directly to a `CharSequence` parameter, as in `s.substring(2).split(' ')`
(`EntryPointNotFoundException`), and a function value turned into a `fun interface`, `Handler(f)` (`InvalidCastException`). CI looks for
the last two with `eng/find-dotkt-bugs.py`. ILVerify can't see any of the silent ones, so a page counts as working only once it has run.

**Finding a serializer by type at run time** (`serializer<T>()`) needs rooting under NativeAOT. It failed in the `aot` lane.
In the data-layer and API tests, which root every Kotlin assembly, it works. Quay relies on such lookups here:

- **every typed API response:** all 54 operations of the generated client read their body through `typeInfo<T>()`;
- **request bodies** of the generated client: `setBody(body)` with a body typed `Any?`, so ktor looks up the serializer of the
  object's class;
- the generated `ProgressApi.kt`: `serializer<List<ProgressUpdateDTO>>()`;
- core/api `connect/ConnectEvents.kt:109`: `decodeFromString<List<ConnectVideoProcessing>>(data)`.

Everything else names its serializer: the database adapters, saved profiles, saved UI state, the other Connect events and
the `NavKey` routes (`subclass(…, serializer())`).

**Not used in Quay's commonMain:** extension properties on `CharSequence`, `suspendCancellableCoroutine`, `.name` on
function references, constructor references to private nested classes, and `try { return … }` in an inline function
(the last one was found in `clrLib`, see [clr-notes.md](clr-notes.md)).

## What CI shows today

Runs of 2026-12-23 with DotKt 0.9.42-bierdav.6.

**Data layer**: PowerSync's SDK against a fake sync service in C# (`clrLib/tests/FakeSync`), and 168 of core/data's own 170 tests:

| | .NET runtime | NativeAOT |
|---|---|---|
| Linux x64 | ✅ | ✅ |
| Linux arm64 | ✅ | not tested |
| macOS arm64 | ✅ | ✅ |
| Linux armel (soft-float), under QEMU with Tizen 9.0's glibc | not tested | ✅ |

The sync tests cover the first sync and live changes over one stream, uploads and the server's version coming back, refused and expiring
tokens, a network that refuses, breaks or goes silent, two profiles at once, a stream held back while nothing can be stored, disconnecting
and clearing, and the end of the app's scope. The native programs keep only what the app keeps whole, so they fail where the app would.

**core/data's tests** are those in its `src/jvmTest`, the same ones that check the other apps. `eng/adapt-tests.py` copies them, replaces the few
things that Java has and .NET doesn't, and lists them, since DotKt has no test framework. Among them are the update from the version before
Room with a database that version wrote, also when it is killed at any statement, first syncs that break off, and closing a profile while its
pages still show. The downloads are tested too, although a TV has none. Left out are two tests that read files of the computer they run on:

- `LocalTablesTest`, "no query writes to them": reads the source code of the DAOs, which is the same for every app.
- `CarryOverTest`, "a database of one's own is carried over": takes a database from `QUAY_DATABASE`, and does nothing without one.

**core/api and core/data** compile, and `tests/Api` runs them against a fake server, on real sockets, through ktor's CLR engine.
The server is C#, so that DotKt can't make the same mistake on both ends. `eng/check-contract.py` then compares its answers and
all requests with `api/openapi.yaml`.

| Test | Result |
|---|---|
| pairing sign-in; an expired session (401) and signing in again; sync tokens | ✅ |
| home page, title, ratings, library, search | ✅ |
| reading and writing progress, and a sync transaction, over the API | ✅ |
| Connect: events, pings, the server closing, a refused token (401), leaving and reconnecting, commands | ✅ |
| TV sign-in: pairing, declined and expired codes, several profiles and their photos, a default profile, restarting without the server, signing out; the server's address built in, saved, typed wrongly and changed | ✅ |
| saving progress in the profile's database and watching it | ✅ |
| saved progress uploads by itself, comes again after a 503, 429 or 401 and is dropped after a 422; the server's version comes back | ✅ |
| each profile syncs its own data; pausing, switching profiles and signing out end the stream; starting without the network | ✅ |

Quay has no token refresh: a session that ends means signing in again. The Connect socket is not in `api/openapi.yaml`, so the
fake follows `server/internal/api/connect.go`.

**The TV app for the TV's processor,** in Tizen 9.0's own .NET 6.0.9 under QEMU: `app/test` signs in two profiles, opens Home and
Account, hides and shows the app and replaces the GL context, then syncs a library over HTTPS, plays its film and uploads how far it was
watched, also when another app comes in front; `tests/Screens` goes through all pages, the player and the error page as a
native program. Only a rough guide to a TV, which has a GPU and a slower processor:

| | under QEMU (ARM) | Linux x64 |
|---|---|---|
| `libtvscene.so` | 80.2 MB | |
| start until the first picture | 3 to 6 s | 0.25 to 0.8 s |
| memory at rest on Home, less what the process has without the library | 276 to 308 MB | 331 to 365 MB |
| pictures drawn while nothing happens | 0 of 200 | 0 of 200 |

Home's first picture zooms for ten seconds, which redraws the whole screen each time. In software that takes about ten seconds a picture
under QEMU; whether a TV's GPU keeps up is the first thing to look at there.

**All seven modules** compile, with the TV wiring in `clrMain`, and must. ILVerify finds nothing wrong in them.

### How long a key takes

Measured with a build that times itself (branch `t3/tizen-trace`, `app/trace`, never merged), which walks through Home, a page and
Search with the remote's keys: on GitHub's machines with a software renderer, four times each. A TV is several times slower.

- **What a key costs is the row it brings into view.** Compose composes and lays that out while it handles the key, before any frame. A
  press that brings a new row to Home takes 49 ms in the middle (the shared pages) or 32 ms (Android TV's), most of it for the row's
  cards, 14 % of it collecting garbage; one that moves along a row takes 6 to 9 ms.
- **`RowPreparation` in the TV host** (BierDav/dotktx.compose.tizen#16) does that work before the key, in the time that frames leave. The
  same walk with and without it, a key every 0.6 s, twenty times Down on Home in Android TV's pages:

  | ms, median and worst | without | with |
  |---|---|---|
  | handling the key | 27, 33 | 3, 8 |
  | from the key to the picture | 38, 55 | 13, 17 |

  A step that takes longer than a frame waits until no key has come for 0.3 s and nothing is drawn. So it helps whoever looks before
  pressing again, not a held key, and little where every key starts a long animation: in the shared pages, whose ring glides for 36
  frames, one press in twenty still takes as long as before.
- **Compose's lists only ask for a next row if the host's `PlatformContext` has a `prefetchScheduler`,** and only once they have been
  scrolled. The default one forgets every request, so without ours nothing fails, it is only slow.
- **Frames that show nothing new:** in the shared pages a press draws about 36 frames, 20 of them without the focus ring's gliding; in
  Android TV's 13. At rest the shared Home draws 60 a second while its big picture zooms, Android TV's none.
- A nursery of 64 MB for the garbage collector (`DOTNET_GCgen0size`) halves the number of collections, not the time they take.

### Running the pages

`tests/Screens` runs `QuayTizenApp` in a window of 1920 × 1080 pixels without a screen, against the fake server, with the remote's keys
only. It asks for a server's address, types one, shows the code, changes the address, signs in two profiles and picks one. Then it goes
through the pages: Home with its rows, a film, the player (with a fake one in place of the TV's: pausing, seeking,
subtitles, playing on in a corner, going on where it was), a series and its episodes, Search, Account, Settings
and a row of the feed as a page. At the end it breaks a page in three ways and checks that the app says so and opens again. It reads the texts and the focus from the semantics tree and saves a picture of each step. The library
comes through the sync while Home shows, from a fake sync service (`clrLib/tests/FakeSync`).

```
dotnet build tests/Screens -o artifacts/screens
# libskiko from the release ci-clr-native-desktop of BierDav/skiko, as libskiko.so or libskiko.dylib beside Screens.dll
dotnet artifacts/screens/Screens.dll <folder for the pictures>
dotnet artifacts/screens/Screens.dll <folder for the pictures> 1080 android # Android TV's own screens
```

What the pages showed about the shared code. All six are the same on the JVM, so they were not the port's. #123 fixed them in the
shared code:

- **Docking the player ended the app** ("Padding must be non-negative") while its controls showed or a moment after: the gap under the
  subtitles goes to 0 on a springy animation, which first goes below. `PlayerScaffold` now stops it at 0.
- **A key could get lost while a film played,** if it came just as the player hid its controls, three seconds after the last key: the old
  countdown stopped only with the next frame, and could still hide the controls that the key had brought. It now hides them only if no key
  has come since it began (`PlayerHud`).
- **Right didn't lead from the rail into Home.** Home's first picture runs under the rail, and Compose then finds nothing to the right
  of it. The rail now sends Right to the page on top (`tvRailFocus`).
- **Left from "Start watching" went to a button that couldn't be seen,** that of the title before. On a TV, only the title on show now
  takes the focus (`HomeHero`).
- **When the player closed over a page, the rail got the focus,** not the button that opened it. `TvPlayerDock` now asks the page on top
  first, which remembers its button.
- **The Account icon was black, not grey, when a profile's photo couldn't be loaded:** the picture that replaces it had no tint. It now has
  the other icons' colour.

## Layout

```
client/app/tizen/
  Quay.Tizen.ktproj        DotKt.Sdk.Mpp; Quay's commonMain + generated sources + clrMain.
                           -p:QuayModules=data builds core/api and core/data only, core adds core/telemetry, core/player and core/ui
                           -p:QuayTvScreens=shared shows the desktop's pages in TV mode instead of Android TV's own
  Directory.Build.props    versions, and the ports Quay needs (QuayClrPackage)
  global.json              DotKt.Sdk / DotKt.Sdk.Mpp pins: the patched DotKt, from eng/fetch-ports.py --sdk
  NuGet.config             artifacts/feed (the patched DotKt and the ports from the forks), dotkt.utatane.dev, nuget.org
  clrMain/kotlin/quay/…    CLR actuals (table above); quay/tizen/ is the TV wiring
  clrLib/                  Sqlite, PowerSync, DateTime, TvMaterial, and tests/, also with core/data's own tests (tests/Aot compiles them ahead of time)
  tests/Api/               core/api, core/data and signing in against a fake server (Aot/ compiles them ahead of time)
  app/                     the TV app: library, C# host, TPK, and its tests (app/README.md)
  tests/Screens/           draws and operates signing in and all pages (Aot/ compiles them ahead of time)
  tests/Host/              when the TV app keeps the screen on, against the host's own player bridge
  tests/Ui/                builds every Material icon, and checks the image loader's setup
  eng/generate-sources.sh  the Gradle tasks that generate sources, then adapt-sources.py and adapt-tests.py
  eng/QuayData.targets     core/api and core/data with what is generated for them, for the app and the data tests
  eng/adapt-sources.py     the TV build's copies: the API client, and shared files with a workaround for a DotKt bug
  eng/adapt-tests.py       core/data's own tests for .NET
  eng/material-icons.py    the Material icons the shared code uses, from Google's sources
  eng/NativeAot.targets    for projects that publish a native program: a compiler without the map bug
  eng/find-dotkt-bugs.py, eng/check-il.py
                           look for DotKt's known bugs in the compiler's input and in the compiled code
  eng/check-contract.py    compares what the API tests exchanged with api/openapi.yaml
  eng/AotRoots.targets, eng/MissingMembers.cs
                           for native programs: keep what only reflection reaches, and fail when something is missing
  eng/fetch-ports.py       fills artifacts/feed from the forks' ci-* releases, and fetches the TV host's sources with AotRoots
  eng/report-errors.py     summarises a build log by missing library
  eng/MavenSources.targets compiles pinned source JARs from Maven Central
  eng/Sqlite.targets, eng/sqlite.c, eng/PowerSyncCore.targets
                           SQLite with PowerSync's core: inside native programs, and beside those on the .NET runtime
```

To run the data-layer tests (.NET 10 SDK; .NET 11 as well for the ahead-of-time build):

```
cd client/app/tizen
eng/fetch-ports.py
eng/generate-sources.sh data
dotnet run --project clrLib/tests/DataTests.ktproj -c Release
dotnet publish clrLib/tests/Aot -c Release -r linux-x64 -o artifacts/aot && artifacts/aot/DataTestsAot
```

The API tests need the ports as well (`gh`), and the contract check needs `pyyaml` and `jsonschema`:

```
eng/fetch-ports.py
dotnet build tests/Api -c Release -p:QuayModules=data -p:QuayOnlyAvailablePackages=true -o artifacts/api
dotnet artifacts/api/ApiTests.dll && eng/check-contract.py artifacts/api/requests.jsonl
```

The TV build takes Coil, Okio, Koin, Haze and MaterialKolor from the
[Quay package archive](https://github.com/BierDav/dotktx.compose.tizen/releases/tag/ci-clr-quay-packages).
It uses Ktor build 24 for IPv6 support. When updating the releases in `eng/fetch-ports.py`, build once with
`--force` so NuGet resolves the new versions.

`.github/workflows/tizen-dotnet.yml` (push to `main` or `t3/tizen-dotnet`, `workflow_dispatch`) does the same on Linux and macOS,
and all test programs must pass. Another job compiles Quay with `QuayModules=data`, `core` and `all`. The pages' pictures are in the
files of each run.

## Next steps

1. **The player on a TV:** what is open there is [HDR and the slow start](#the-player-on-a-tv). One thing to watch for is what the Mac
   had: on a connection that
   other downloads fill, AVPlayer gave up on the 720p rendition's segments, asked for the original instead and stood still
   ([design.md](design.md), `StreamBandwidth.m`). The TV gets the same two renditions, and its player chooses between them by itself, by
   rules that Samsung doesn't publish. So it may do the same. It says nothing of requests that time out, only that it buffers. After 15
   seconds without progress Quay opens the stream anew, which doesn't make it choose the smaller one. If it happens on a TV, the host
   can hold the player to 720p with TizenFX's `Player.AdaptiveVariants.SetMaxLimit(bandwidth, width, height)`.
2. **On the TV**, check that a Home preview stops when a phone starts a film through Connect. Check playback while an upload is still in progress.
3. **Reports to Sentry** ([telemetry.md](telemetry.md#samsung-tv-app)): one from the same code on a Mac arrived in a real Sentry, without
   the secrets and the name in it. Still to try is one from a TV: its own library has only met a fake Sentry, under QEMU. Missing are crashes
   outside .NET and null dereferences on a TV, which end the app before any of its code runs.
4. **What a replay's pictures cost on a TV:** scroll with them and without (`QUAY_SENTRY_TIZEN_NO_REPLAYS` on the server; the app hears of
   it at its next start), and read the metric `replay.capture` afterwards. The app gives up on them by itself, but measures only the CPU's
   time for that, not the GPU's for the extra copy.
