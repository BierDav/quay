# Quay on Samsung TVs through Tizen .NET (DotKt)

Status: **Quay's shared code compiles to .NET, though not reliably yet. core/api, core/data and signing in work there, and so do the
sign-in screens and the profile picker. Home and every page after it don't yet,** because of
[DotKt bugs](#dotkt-bugs-that-quays-code-runs-into). Nothing has run on a TV.

- `client/app/tizen/clrLib/` has SQLDelight, a SQLite driver and a local-only PowerSync façade. They run Quay's own
  generated `QuayDatabase` on Linux and macOS ([data layer](#powersync-and-sqldelight)).
- `client/app/tizen/tests/Api/` signs in, browses, uploads progress and follows Quay Connect with Quay's own core/api and
  core/data, against a fake server on the same machine ([results](#what-ci-shows-today)).
- `client/app/tizen/tests/Screens/` draws those screens into pictures and operates them with the remote's keys
  ([how to run it](#running-the-screens)).
- Every library Quay needs has a CLR port in the BierDav forks. `.github/workflows/tizen-dotnet.yml` compiles Quay against them.
- The Gradle build and the other apps are unchanged.

This route runs the shared Compose UI natively on the TV. Kotlin is compiled to .NET IL by DotKt (0.9.41), Compose
renders through skiko (Skia) into a GL surface, and video plays through Tizen's own player. The Samsung app that exists
today, the browser app in a Tizen launcher, is no longer maintained ([samsung-tv.md](samsung-tv.md)).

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
│   clrLib:    SQLDelight, SQLite driver, PowerSync façade                                     │
│   DotKtX.*:  Compose, lifecycle, navigation3, ktor, koin, coil, kotlinx.serialization, …     │
│        │  P/Invoke                                                                           │
│        ▼                                                                                     │
│ libskiko.so (armel, in the TPK); SQLite is part of libtvscene.so                             │
└──────────────────────────────────────────────────────────────────────────────────────────────┘
```

### Runtime on the TV

**The Kotlin code runs as a NativeAOT library inside the TV's own .NET 6.** The `aot` lane has run DotKt's Compose runtime
that way, as an armel library inside Tizen 9's .NET 6.0.9, **under qemu only**. Nothing has run on a TV.

- **The TV most likely has .NET 6.** Community reports put .NET 6.0.9 on Tizen 9 TVs. DotKt's output needs .NET 10, so
  the TV's runtime cannot load it as a managed assembly. A NativeAOT library brings its own runtime, and the .NET 6
  host only sees C functions.
- **The TV is most likely armel:** 32-bit ARM with the soft-float calling convention (`ld-linux.so.3`). SkiaSharp's
  library for Tizen is built that way. Hard-float libraries (`linux-arm`, armhf) cannot be loaded there. Every native
  library must be soft-float and need glibc 2.30 or older.
- **Still open: garbage collection with both runtimes in one process on armel.** Stress tests have not settled it.
- **Publish with .NET 11 and its compiler (ilc) 11.0.1 or newer.** ilc 10.0.x crashes on `DotKtX.Coroutines`. A program built with
  ilc 11.0.0 ends with SIGTRAP when it compares two maps (dotnet/runtime#136073, a .NET bug), which every
  `MutableStateFlow` with a map does at each update; Quay has 12 of those. `eng/NativeAot.targets` asks for 11.0.1 and fails the
  build on an older one. Every project that publishes a native program has to import it. .NET publishes no
  NativeAOT runtime for armel, so the `aot` lane builds it from source.
- **Root what is only reached through reflection.** DotKt calls some generic helpers through `MakeGenericMethod`, which
  the compiler cannot see. Without rooting, the first `runBlocking` of the data-layer tests hangs. `clrLib/tests/Aot`
  roots whole assemblies, which makes the test program 17 MB instead of 7 MB. `samples/kotlin-hello/AotRoots`
  (dotktx.compose.tizen, branch `clr/aot`) lists the helpers and the members of collection interfaces in an rd.xml. Without it,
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
  between it and the library is `native/include/tvscene.h` (dotktx.compose.tizen, branch `clr/perf-scene`), version 2. Quay's side is
  in [`app/`](../client/app/tizen/app/README.md):

  | `tvscene.h` | Quay |
  |---|---|
  | `tvs_init` (`data_dir`, `cache_dir`, `locale`, `density`, callbacks) | `QuayScene.kt`: `QuayTizenRemote(exitApp, openInBrowser)` from the `exit` and `open_browser` callbacks, a `TizenAuth` that outlives the GL context, and `QuayTizenApp(remote, auth, scope)`; `data_dir` goes to `QuayConnectionFactory`, `ProfileStore` and `ServerAddress`, `cache_dir` to `installImageLoader` |
  | `tvs_key_event_received` | Back and the media keys: `QuayTizenRemote.onKey`; all others: Compose |
  | `tvs_frame`, `tvs_resize`, `tvs_dispose` | the `ComposeScene` |
  | `player_command`, `video_rect`, `tvs_player_state_changed` | the Nucleus player API (`TvPlayers`); `PlayerVideoSurface` doesn't place the video yet |

  All `tvs_*` calls come on the GL thread, so they must not wait for the database or the network.

- **TV mode.** This mirrors `client/app/web/.../TvWeb.kt`:
  - `TvHost` scales the window to 960 dp wide (the 10-foot scale), provides a `LocalUriHandler` that opens
    the TV's browser, and wraps the content in `TvRemoteScope`.
  - `TvRemoteScope` provides `LocalTvMode`, `LocalTvRemote` and the focus root, and registers a
    `NavigationEventInput`. Back (`XF86Back`) calls `TvRemote.back()`, which dispatches through that input.
    It closes the player, then a page, then returns Home; at the root it calls `onExit`, which runs the host's
    `exitApp`.
  - Media keys become `RemoteMediaKey`s. The D-pad and OK reach Compose as ordinary key events.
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
  - DotKt has no stable binary interface: every library in the app must be built with the same DotKt version. Wave 3
    uses 0.9.41, and `eng/fetch-ports.py` skips packages built with another one.

## Dependency matrix

Every library in `client/gradle/libs.versions.toml` that the shared modules (`core/api`, `core/data`,
`core/telemetry`, `core/player`, `core/ui`, `ui/shared`, `ui/player`) or a TV app use. Owner means the workstream porting it in
the current program. Package ids follow `DotKtX.<PascalCase root package>`, and
`client/app/tizen/Directory.Build.props` lists them as `QuayClrPackage` items. The status is that of 2026-12-22; the
summary of each CI run lists the packages that exist and the DotKt version they were built with. A port built with
0.9.37 counts as missing until it is rebuilt with 0.9.41.

| Library (version) | Used by (commonMain) | CLR status / owner | CLR replacement / package |
|---|---|---|---|
| kotlin stdlib (2.5.0) | everything | DotKt 0.9.41; its frontend is Kotlin 2.4.21 | DotKt.Stdlib (implicit) |
| kotlinx-coroutines-core (1.11.0) | everything; since the merge also `channels.ReceiveChannel` and `Flow.debounce` | ✅ published upstream (0.9.19) | `DotKtX.Coroutines` |
| compose-runtime (1.13.0) | everything UI | ✅ **dotktx.compose** (0.2.0-bierdav.88, from the release `ci-clr-compose-ui-88`, which stays); compiler plugin 2.4.21 from upstream | `DotKtX.AndroidX.Compose.Runtime`, `….Compose.Compiler` |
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
| ktor-client-mock, turbine, kotlinx-coroutines-test | tests | not needed | — |
| koin-core, koin-compose, koin-compose-viewmodel (4.2.2) | core/data (2 files), ui/shared (1) | ✅ BierDav/koin `ci-clr-dotkt` (0.1.0-bierdav.16) | `DotKtX.Koin.*` |
| coil-compose, coil-network-ktor3, coil-svg (3.7.0) | ui/shared (5 files) | ✅ BierDav/coil `ci-clr-dotkt` (0.1.0-bierdav.22) | `DotKtX.Coil3.*`. `clrMain/…/tizen/TizenImages.kt` adds the network fetcher and the SVG decoder, which Coil doesn't find by itself on .NET, and keeps 32 MB in memory instead of the default 77 MB. |
| haze, haze-blur (2.2.0) | ui/shared (3 files), ui/player (2) | ✅ BierDav/haze `ci-clr-dotkt` (0.1.0-bierdav.6) | `DotKtX.Haze`, `DotKtX.Haze.Blur` |
| materialkolor material-color-utilities (6.0.0) | ui/shared (1 file) | ✅ BierDav/MaterialKolor `ci-clr-dotkt` (6.0.0-bierdav.14) | `DotKtX.MaterialKolor.Utilities` |
| powersync-core, powersync-sqldelight (1.16.3) | core/data (5 files: schema, connector, `ProfileSyncStore`, `ActiveProfileHost`) | 🟡 local-only façade in `clrLib/PowerSync`, no sync | [PowerSync and SQLDelight](#powersync-and-sqldelight) |
| sqldelight runtime, coroutines-extensions (2.4.1) | core/data (6 files), ui/shared (11), ui/player (1) | ✅ `clrLib/SqlDelight` and the driver in `clrLib/Sqlite` | [PowerSync and SQLDelight](#powersync-and-sqldelight) |
| nucleus media-player, media-hls (3.0.6) | ui/player commonMain (`VideoPlayerState`, `createVideoPlayerState`, `MediaTrack`, `TrackType`, `InitialPlayerState`) | ✅ dotktx.compose.tizen `ci-clr-player` (0.1.0-bierdav.14); Quay's `PlayerSession` runs on it with a fake player | `DotKtX.Nucleus.MediaPlayer`: Nucleus' common player API over the Tizen player, which plays HLS natively. `docs/player.md` on its branch `clr/player` lists what Quay uses. |
| media3 exoplayer/-hls/-ui/-session/-cast (1.11.1), mediarouter | Android actuals only | replaced | the Tizen player (**tizen-host**) |
| hls.js (1.7.4, npm) | browser actuals only | replaced | the Tizen player plays HLS natively |
| Schmäh compose SDK | core/ui (Gradle plugin and `quayString` actuals) | no CLR SDK | bundled strings: Compose resources' `strings.xml`, exactly as the Wasm app does (`clrMain/.../QuayStrings.clr.kt`) |
| androidx activity-compose, appcompat, tv-material | Android apps (`ui/tv` is Android-only) | not needed | `ui/shared`'s TV mode (`TvRemoteScope`) replaces tv-material |
| Kermit (transitive through PowerSync) | wasm actual only | not needed | — |

### PowerSync and SQLDelight

The decision is to **keep SQLDelight, on Microsoft.Data.Sqlite's SQLite, and put PowerSync behind a CLR façade.**
HTTP-only repositories on the TV are rejected: `ui/shared` (11 files) and `ui/player` collect `Query.asFlow()` results
directly, so they would fork the shared UI.

`client/app/tizen/clrLib/` holds three libraries:

- **`SqlDelight`** is SQLDelight's `runtime`, `async-extensions` and `coroutines-extensions` 2.4.1, compiled unchanged.
  `eng/MavenSources.targets` downloads the published source JARs and checks their SHA-256. Only two actuals are ours.
- **`Sqlite`** has one connection per database (`SqliteDatabase`) and SQLDelight's `SqlDriver` over it (`SqliteDriver`).
  - Quay generates async code (`generateAsync = true`). A statement waits for the connection without blocking a
    thread, and a transaction keeps it from its first statement to its last. A cancelled transaction rolls back.
  - SQLite itself reports which tables a commit changed, so `Query.asFlow()` emits once per commit, never after a
    rollback, and also for writes that did not go through SQLDelight.
- **`PowerSync`** has the `com.powersync` types core/data uses. `LocalPowerSyncDatabase` keeps the synced tables as plain
  tables, and triggers write every change into the upload queue `ps_crud`.
  - `connect()` and `disconnect()` do nothing: **there is no sync**, and the upload queue only grows.
  - `currentStatus` says what is true: not connected, never synced. The settings screen then shows "Connecting to library", its
    text for that state, for as long as there is no sync. Pages of titles deleted elsewhere stay open, because `UiStateKeeper`
    waits for the first sync.
  - It is not PowerSync's file format (JSON rows behind views). Step two starts from a new database file.

**Step two** is to back the façade with PowerSync's .NET SDK (`PowerSync.Common`), which loads the same Rust core
extension as the other apps. First check that the extension exists for armel; if not, it has to be built.

**SQLite on the TV.** The app compiles SQLite's own source into `libtvscene.so` (`eng/Sqlite.targets`), with the
version and options of SQLitePCLRaw's package. That package (`lib.e_sqlite3` 2.1.14) has a `libe_sqlite3.so` for `linux-armel`
too, but it is code for ARMv5 and calls the helpers an ARM kernel can map at `0xffff0fc0` (48 places). A kernel built without
`CONFIG_KUSER_HELPERS` ends such a process, and QEMU always has them, so no test here would show it. The tests of the data layer
on .NET still use the package's library; CI also runs them as an ARM program with this SQLite, against Tizen 9.0's glibc.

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
| `@Composable internal fun PlayerVideoSurface(player, contentScale, modifier)` (ui/player, `PlayerVideoSurface.kt`) | Nucleus `VideoPlayerSurface` (Nucleus plays through media3 there) | Nucleus texture view (`TextureView`) | `<video>` → WebGL texture | 🚧 empty `Box`. Target: `TvVideoOutput.place(…)` and `hide()` of the player port. The Tizen player renders on its video plane under the GL window (punch-through); the Box reports its bounds to the host (`player.setDisplayRoi`) and Compose leaves the area transparent. |
| `internal val playerOwnsSubtitles: Boolean` (ui/player) | false | `textureSink != null` | true | ✅ true (Compose draws subtitles over the HUD) |
| `internal fun displayLanguage(tag: String): String` (ui/player) | `Locale.forLanguageTag(tag).displayLanguage` | same | `Intl.DisplayNames` | ✅ own table of 42 languages in English, else the tag; .NET would need ICU for it ([below](#what-the-app-takes-from-the-tv)) |
| `@Composable internal fun ProvideTranslations(uiTag, content)` (core/ui, `i18n/QuayLocalization.kt`) | Schmäh | Schmäh | `content()` (no Schmäh wasm SDK) | ✅ `content()`, as on Wasm |
| `@Composable fun quayString(resource, vararg args)` (core/ui) | Schmäh lookup | Schmäh lookup | `stringResource` | ✅ `stringResource` (bundled strings) |
| `expect interface QuayConnectionFactory` (core/data, `sync/QuayConnectionFactory.kt`) | typealias `PersistentConnectionFactory` | typealias `PersistentConnectionFactory` | interface → `WebConnectionFactory` | ✅ interface holding the data directory (`Application.Current.DirectoryInfo.Data`) |
| `internal fun openPowerSyncDatabase(...)` (core/data) | PowerSync | PowerSync | PowerSync web worker | ✅ `LocalPowerSyncDatabase`, without sync ([above](#powersync-and-sqldelight)) |
| `internal fun powerSyncSqlDriver(db, scope): SqlDriver` (core/data) | PowerSync driver | PowerSync driver | `WebPowerSyncDriver` | ✅ `SqliteDriver` over the façade's connection |
| `@Composable fun PreviewPlayerSurface(streamUrl, startPositionSeconds, muted, active, onFirstFrame, modifier)` (core/player) | media3 ExoPlayer | Nucleus `VideoPlayerSurface` | `<video>` | ✅/🚧 empty `Box`. `onFirstFrame` never fires, so the hero keeps its static backdrop. A muted preview can come later from a second Tizen player. |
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
| the TV's name for the approval question | from the host, which can't pass it yet ([list](#what-the-host-still-has-to-provide)) |

- **The token is not encrypted.** Tizen keeps other apps out of the data folder. `Tizen.Security.SecureRepository` could encrypt the
  file's key, but only the C# host can call it, so it would have to pass a key ([list](#what-the-host-still-has-to-provide)).
- **After a screen with nothing to focus, the arrow keys do nothing.** `TvRemoteScope` (ui/shared) passes focus on once. If nothing
  can take it then, as on the loading screen or while every button of `SharedTvSignInScreen` waits for the code, it stays on the
  root, from where Compose's arrow keys don't lead to a child. The TV build avoids it: `QuayTizenApp` gives focus to each new screen,
  and `TizenSignIn`'s own button is always enabled. By its code the browser app on a TV has the same problem with "Sign in on this
  TV"; nobody has tried that yet.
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
- **Typing needs the host:** until `tvscene.h` passes text, only a built-in address works.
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
| time zones | `/usr/share/zoneinfo`, `/etc/localtime` | only the TV's; without them UTC, so an episode counts as unreleased for as many hours too long as the TV is ahead of UTC | nothing |

## What the host still has to provide

What Quay needs that version 2 of `tvscene.h` (dotktx.compose.tizen, `clr/perf-scene`) doesn't have, meant as one version 3. The
Tizen APIs named here are in Tizen.NET's reference assemblies; none of them has been tried on a TV.

| | Needed for | Without it | Host's source |
|---|---|---|---|
| **1. TV's name** | the approval question on the phone, and the device list of Quay Connect | "Samsung TV" | `SystemSettings.DeviceName`, else `http://tizen.org/system/model_name` |
| **2. text input** | the server's address, and Search | neither can be typed; signing in needs a built-in address | a hidden `TextField` or `InputMethodContext`, which bring up the TV's keyboard |
| **3. app hidden, shown, low memory** | pausing the player and saving where it stands, stopping Home's animations, emptying the image cache | playback goes on or breaks when the TV switches apps; up to the last saving interval is lost | `OnPause`, `OnResume`, `OnLowMemory` |
| 4. time zone | when an episode stops being announced as coming | .NET's own lookup (`TZ`, `/etc/localtime`), which may give UTC on a TV | `SystemSettings.LocaleTimeZone` |
| 5. key for the saved sessions (optional) | encrypting `profiles.json` | the file is only protected by its folder | 32 random bytes kept in `SecureRepository.DataManager` |

1 to 3 are needed; 4 and 5 are cheap to add in the same version. Proposed, in the header's own rules (new members at the end, whole
strings, no floats by value):

```c
/* tvs_init_params, after locale. 64 bytes on ARM, 96 on 64-bit. */
const char *device_name;     /* since 3: what the owner calls the TV, else its model; NULL if unknown */
const char *time_zone;       /* since 3: IANA name, e.g. "Europe/Vienna"; NULL: the scene looks it up */
const uint8_t *storage_key;  /* since 3: a secret of this installation, the same at every start; NULL: none */
int32_t storage_key_size;
uint32_t reserved2;

/* tvs_host_callbacks, after video_rect. 36 and 64 bytes. */
void (*text_input)(void *ctx, const tvs_text_input *request); /* since 3 */

typedef enum { TVS_TEXT_PLAIN = 0, TVS_TEXT_URL = 1, TVS_TEXT_PASSWORD = 2, TVS_TEXT_NUMBER = 3 } tvs_text_layout;
typedef enum { TVS_ACTION_DONE = 0, TVS_ACTION_GO = 1, TVS_ACTION_SEARCH = 2, TVS_ACTION_NEXT = 3 } tvs_text_action;

/* Shows the TV's keyboard for a text field, changes its text, or hides it. 36 and 40 bytes. */
typedef struct {
    uint32_t struct_size;
    int32_t session_id;   /* the field, counted up from 1; 0 hides the keyboard */
    int32_t revision;     /* counts the requests of a session: again with the same session_id when the app changed the text */
    int32_t layout;       /* tvs_text_layout */
    int32_t action;       /* tvs_text_action: what the keyboard's action key says */
    int32_t selection_start, selection_end; /* in UTF-16 units, as in C# and Kotlin */
    uint32_t reserved;
    const char *text;     /* the whole text */
} tvs_text_input;

typedef enum { TVS_TEXT_CHANGED = 0, TVS_TEXT_ACTION = 1, TVS_TEXT_CLOSED = 2 } tvs_text_event;

/* 36 and 40 bytes. */
typedef struct {
    uint32_t struct_size;
    int32_t session_id;
    int32_t revision;     /* the newest request it includes; the scene drops older ones */
    int32_t event;        /* tvs_text_event: also pressed the action key, or closed the keyboard */
    int32_t selection_start, selection_end;
    int32_t composing_start, composing_end; /* the word still being typed; both -1: none */
    const char *text;     /* the whole text */
} tvs_text_input_state;

/* GL thread, before a frame. States between two frames may be skipped, except those with an ACTION or CLOSED event. While
 * the keyboard shows, it gets the remote's keys, not tvs_key_event_received. */
TVS_EXPORT int32_t tvs_text_input_changed(tvs_scene *scene, const tvs_text_input_state *state);

typedef enum { TVS_APP_HIDDEN = 1, TVS_APP_SHOWN = 2, TVS_APP_LOW_MEMORY = 3 } tvs_app_event_type;

/* Any thread, unlike the others, because the GL thread may stop while the app is hidden. Returns at once. The host calls it
 * from OnPause before the window stops drawing. After HIDDEN the system may end the app without tvs_dispose. */
TVS_EXPORT int32_t tvs_app_event(tvs_scene *scene, int32_t type);
```

A host of version 3 must not look for the two new functions in a scene of version 2.

**Already there:** `cache_dir`. `installImageLoader` gets a folder of its own in it (`<cache_dir>/images`).

**The host can do these without a new field:**

- keep the screen on while a video plays, from the player state it has itself, if the TV's player doesn't do so. Android's
  app asks for it;
- treat `open_browser` as the way to approve a sign-in on the TV itself ("Sign in on this TV").

**Not needed:** the network's state (only downloads ask whether it is metered, and the TV has none), the app's version (no screen
shows it), a safe area (`TvWindowInsets` is fixed), links into the app, and a second player for the muted previews on Home (their
still picture stays).

## Kotlin features Quay uses that DotKt marks unsupported or different

Checked against `docs/user/supported-features.md` and `docs/user/kotlin-on-clr-differences.md` in tmyt/dotkt
(SDK 0.9.37), over the six common source sets. The bugs below were found on 0.9.41.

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

The shared code stays as it is: the fixes should go into DotKt. The sites are from a source search on 2026-12-22.
`find-dotkt-bugs.py` scans the compiler's own output and `check-il.py` verifies the compiled assembly with ILVerify; CI runs both on
all seven modules. Loops and mixed widths need the first, wrong values the second.

**The three that matter most:**

- **No page opens.** `entry<QuayRoute.Home> { … }` in ui/shared `QuayApp.kt` hands navigation3 a `ComposableLambda` where a .NET
  delegate is needed: "Object of type 'ComposableLambdaImpl' cannot be converted to type 'System.Func`4'". A program with nothing but
  an `entryProvider` fails the same way. A `val` for the lambda, `addEntryProvider` and an own inline function don't help, so this
  needs a fix in DotKt or the Compose port.
- **Compiling all seven modules is a matter of luck.** The compiler mixes up local variables of different files
  ([clr-notes.md](clr-notes.md)), so a harmless source change can stop the build. core/* alone compiles.
- **`a ?: b` makes 12 methods invalid,** the only ones of 13,843 that .NET's JIT refuses. They include `heroWatch`,
  `PlayerScaffold`, opening a video and `QuayUploadConnector.uploadTransaction`, so **saved progress cannot be uploaded yet**.

Only a bug that stops the build is worked around, in a copy that only the TV build compiles (`WORKAROUNDS` in
`eng/adapt-sources.py`): `containsAll` in core/data `download/Hls.kt:104` and `:105`; `download/StreamCache.kt:209`, on which
NativeAOT's compiler crashes; the four function references passed as a `fun interface`; and ui/shared
`connect/ConnectServer.kt:43`, a suspend lambda in the arguments of `this(…)`.

| Pattern | Sites | What happens |
|---|---|---|
| suspend call inside `try` in a loop | 9 | silent: runs only once |
| `a ?: b` with two nullable numbers or Booleans | 14 | `InvalidProgramException` |
| composable lambda passed to a generic member of another library (`entry<T> { … }`) | 6, all pages | `ArgumentException` |
| default argument that reads another library's internal object | 4 | `FieldAccessException` with a JIT; fixed by Compose build 88 |
| `f.takeIf { … }` on a function value | 2 | `InvalidCastException` |
| function value passed as a `fun interface` | 4 | does not compile; worked around |
| suspend lambda in the arguments of `this(…)` or `super(…)` | 1 | does not compile; worked around |
| mixed-width arithmetic compared directly | up to 4 | `InvalidCastException` |
| `containsAll` with a computed argument, on a computed list | 2 | does not compile; worked around |
| `a?.b()` giving a nullable number or Boolean from generic code | 1 | wrong values, or `InvalidProgramException`; NativeAOT may not compile it; worked around |
| composable with a nullable enum parameter, or an enum with a default | 0 | silent: not redrawn when only that enum changes |
| in a suspend function, `for` over a range or array, or `repeat`, that doesn't suspend itself and has an expression that can leave it (`?: return`, `!!`, `require(…)`) | 0 | silent: evaluated once, before the loop; does not compile if it uses the loop variable |
| in a suspend function, `f(a(), b() ?: return)`, `a() + b.filter { … }` and the like | 6, all harmless | silent: `b` runs before `a()`. The worst: `download/StreamCache.kt:869` may retry a failed file early |
| `level!!.ordinal`, or comparing `level!!` with `<`, `>` or `compareTo`, on a nullable enum | 0 | silent: wrong value |
| lambda passed as a `fun interface` with a `@Composable` method, such as `BasicTextField`'s `decorator` | 0 | `InvalidCastException`; `object : TextFieldDecorator { … }` works |
| `substring(n)` passed directly to a `CharSequence` parameter | 0 | `EntryPointNotFoundException` |

**A suspend call inside `try`, `runCatching` or `withLock` inside a loop** runs only once, without an error. The workaround is to
move the whole `try` into its own suspend function. 9 sites:

| Site | What is in the loop |
|---|---|
| core/data `download/DownloadRetry.kt:26` | retrying a failed download request |
| core/data `download/StreamCache.kt:698` | fetching a file for the player again after there was no room |
| core/data `download/StreamCache.kt:802` | reloading a live playlist |
| core/data `download/StreamCache.kt:865` | picking the next file to fetch ahead |
| core/data `download/StreamCache.kt:878` | fetching ahead |
| ui/player `PlayerSession.kt:405` | saving playback progress regularly |
| ui/shared `connect/QuayConnect.kt:160` | reconnecting the event stream |
| ui/shared `screens/SharedDownloadsScreen.kt:158` | looking up the title of each download |
| ui/shared `screens/SharedHomeScreen.kt:256` | looking up the episodes of each show in Continue watching |

**`a ?: b` where both are nullable numbers or Booleans** throws `InvalidProgramException`. `?: return`, `?: throw` and
a single `?: 0` are fine. In a chain like `a ?: b ?: 0`, the first `?:` is one of these. 14 places:

- core/data `sync/QuayUploadConnector.kt:84`
- ui/shared `screens/HeroWatch.kt:60`, `screens/SharedTitleScreen.kt:1013` and `:1111`, `restore/PageScroll.kt:260`,
  `connect/ConnectOverlay.kt:961`, `connect/QuayConnect.kt:535` and `:536`
- ui/player `PlayerControls.kt:307`, `PlayerScaffold.kt:331`, `PlayerSession.kt:556`, `:557`, `:607` and `:702`

**`a?.b()` that gives a nullable number or Boolean from generic code,** such as `map?.get(key)` on a `Map<String, Long>?` or
`list?.firstOrNull()`, gives wrong values or invalid code. If `a` is a parameter or a local `val`, only comparing the result with
`==` or `!=` is right. If `a` is anything else (a property, a `var`, a call), only the result of an inlined lambda is wrong.
`if (map == null) null else map.get(key)` works; putting the result in a `val` does not. 1 place: core/data `download/StreamCache.kt:209`, which the TV build works around. ILVerify finds no other.

**A composable with a nullable enum parameter, or an enum parameter with a default,** is not drawn again when only that enum
changes. This only concerns enums that become .NET enums. One whose entries have properties becomes a class and is fine, such as
`PlayerPanel` in ui/player `PlayerOptions.kt:102`. `titleLength` in ui/shared (`screens/SharedTitleScreen.kt:621`) returns a value,
and Compose never skips those. So Quay has none.

**A default argument that reads another library's internal object** throws `FieldAccessException` on ordinary .NET. 4 places ran
into it with Compose's packages up to build 84: `darkColorScheme(…)` in core/ui `theme/QuayTheme.kt:75`, which every screen needs,
and `SizeTransform(…)` in ui/shared `connect/ConnectBar.kt` (2) and `connect/ConnectOverlay.kt` (1). Build 88 makes those objects
public, and ILVerify finds none of them any more.

**`takeIf` on a function value** always throws `InvalidCastException`. 2 places, both in ui/shared: `screens/SharedSettingsScreen.kt:217`,
so the settings don't open, and `screens/SharedTitleScreen.kt:1127`, the episodes of a show.

**Arithmetic compared directly, when its left operand is the narrower type** (`int * float >= x`), throws
`InvalidCastException`. Swapping the operands or using a `val` avoids it. 4 candidates: ui/shared `screens/LogoInk.kt:76`
and `:79`, ui/player `PlayerSession.kt:832` and `PlayerScaffold.kt:597` (a double tap, so never with a remote).

**A function value passed as a `fun interface`**, whether a variable or a reference like `keeper::setStack`, stops the build when
the interface is in another assembly ("SAM conversion has no projected CLR delegate target or operand"). In the same
assembly it throws `InvalidCastException` at run time. A lambda works: `flow.collect { handler(it) }`. The scanner does not
look for this one. All 4 places pass a reference to `Flow.collect`: core/player `PlaybackTelemetry.kt:47`, ui/shared
`restore/UiStateKeeper.kt:307`, ui/player `ConnectPlayerReceiver.kt:116` and `PlayerRestore.kt:27`.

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

Runs of 2026-12-22 with DotKt 0.9.41.

**Data layer** (23 tests, against Quay's own `QuayDatabase`):

| | .NET runtime | NativeAOT |
|---|---|---|
| Linux x64 | ❌ 10 of 23 fail | ✅ |
| Linux arm64 | ✅ | not tested |
| macOS arm64 | ✅ | ✅ |
| Linux armel | not tested | not tested |

The x64 failure is a DotKt bug that only matters with a JIT, so not on the TV ([clr-notes.md](clr-notes.md)).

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
| saving progress in the profile's database and watching it | ✅, except on x64 with a JIT, as above |
| uploading saved progress, retrying it after a 503, dropping it after a 422 | ❌ known: `?:` in `QuayUploadConnector.kt:84` |

Quay has no token refresh: a session that ends means signing in again. The Connect socket is not in `api/openapi.yaml`, so the
fake follows `server/internal/api/connect.go`.

Tests that a DotKt bug breaks carry its name and its error (`clrLib/tests/Harness.kt`). They fail the run when they pass or
fail in another way, so that the name gets removed.

**All seven modules** have compiled, with the TV wiring in `clrMain`, but not after every change to the sources
([why](#dotkt-bugs-that-quays-code-runs-into)). So CI can't run `tests/Screens` yet.

### Running the screens

`tests/Screens` runs `QuayTizenApp` in a window of 1920 × 1080 pixels without a screen, against the fake server: it asks for a server
address, types one, shows the code, changes the address, signs in two profiles and picks one, all with the remote's keys. It reads
the texts and the focus from the semantics tree and saves a picture of each step. With Compose build 88 and a patched `bir2cir`
([clr-notes.md](clr-notes.md)) all of it passes on Linux x64, on ordinary .NET and as a native program:

```
dotnet build tests/Screens -p:QuayOnlyAvailablePackages=true -p:DotKtBir2Cir=…/bir2cir.dll
# libskiko.so from the release ci-clr-native-desktop of BierDav/skiko, beside Screens.dll
dotnet artifacts/bin/Screens/Debug/net10.0/Screens.dll <folder for the pictures>
```

## Layout

```
client/app/tizen/
  Quay.Tizen.ktproj        DotKt.Sdk.Mpp; Quay's commonMain + generated sources + clrMain.
                           -p:QuayModules=data builds core/api and core/data only, core adds core/telemetry, core/player and core/ui
  Directory.Build.props    versions, and the ports Quay needs (QuayClrPackage)
  global.json              DotKt.Sdk / DotKt.Sdk.Mpp pins
  NuGet.config             artifacts/feed (ports from the forks), dotkt.utatane.dev, nuget.org
  clrMain/kotlin/quay/…    CLR actuals (table above); quay/tizen/ is the TV wiring
  clrLib/                  SqlDelight, Sqlite, PowerSync, DateTime, and tests/ (tests/Aot compiles them ahead of time)
  tests/Api/               core/api, core/data and signing in against a fake server (Aot/ compiles them ahead of time)
  app/                     the TV app: library, C# host, TPK, and its tests (app/README.md)
  tests/Screens/           draws and operates signing in and the profile picker (Aot/ compiles them ahead of time)
  tests/Ui/                builds every Material icon, and checks the image loader's setup
  eng/generate-sources.sh  the Gradle tasks that generate sources, then adapt-sources.py
  eng/adapt-sources.py     the TV build's copies: the API client, and shared files with a workaround for a DotKt bug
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
```

To run the data-layer tests (.NET 10 SDK; .NET 11 as well for the ahead-of-time build):

```
cd client/app/tizen
eng/generate-sources.sh data
dotnet run --project clrLib/tests/DataTests.ktproj -c Release
eng/fetch-ports.py --tizen-host
dotnet publish clrLib/tests/Aot -c Release -r linux-x64 -o artifacts/aot && artifacts/aot/DataTestsAot
```

The API tests need the ports as well (`gh`), and the contract check needs `pyyaml` and `jsonschema`:

```
eng/fetch-ports.py
dotnet build tests/Api -c Release -p:QuayModules=data -p:QuayOnlyAvailablePackages=true -o artifacts/api
dotnet artifacts/api/ApiTests.dll && eng/check-contract.py artifacts/api/requests.jsonl
```

After `fetch-ports.py` finds newer packages, build once with `--force`: NuGet otherwise keeps the versions it had.

`.github/workflows/tizen-dotnet.yml` (push to `t3/tizen-dotnet`, `workflow_dispatch`) does the same on Linux and macOS,
and both test programs must pass. Another job compiles Quay with `QuayModules=data` and `core`, which must work, and `all`, which may
fail without failing the job. Its name says so, and its summary starts with whether it compiled, and if not why and with how many
errors; the run's page shows a warning. The summary also lists where DotKt's bugs hit.

## Next steps

1. **DotKt fixes** for the bugs [above](#dotkt-bugs-that-quays-code-runs-into): composable lambdas for navigation, without which no
   page opens; `?:`, which breaks the player, Home and uploading progress; and the loop bug in downloads, the stream cache and saving
   progress.
2. **`tests/Screens` in CI,** once a DotKt release compiles all seven modules every time.
3. **Home:** the first page, in `tests/Screens`, once composable lambdas for navigation are fixed.
4. **`tvscene.h` version 3:** [what the host still lacks](#what-the-host-still-has-to-provide), text input first.
5. **Platform:** a `TizenPlatformBridge`, then `QuayApp(windowInsets = TvWindowInsets)` in place of the message in `QuayTizenApp`.
6. **Reports to Sentry** ([telemetry.md](telemetry.md)): core/telemetry does nothing without a sink, and the TV build has none, so
   the TV reports nothing. It needs a sink on Sentry's .NET SDK, and a project of its own: `TelemetryApp` has no TV.
7. **Sync:** PowerSync's core extension behind the façade, and `SyncStatus`.
