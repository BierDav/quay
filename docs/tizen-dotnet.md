# Quay on Samsung TVs through Tizen .NET (DotKt)

Status: **the data layer works on desktop .NET; the app does not compile yet.** Nothing has run on a TV.

- `client/app/tizen/clrLib/` has SQLDelight, a SQLite driver and a local-only PowerSync façade. They run Quay's own
  generated `QuayDatabase` on Linux and macOS ([data layer](#powersync-and-sqldelight)).
- Quay's modules need CLR ports of ktor, Compose and others, which are being written in the BierDav forks.
  `.github/workflows/tizen-dotnet.yml` compiles Quay against what they have published and reports what is missing.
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
│     common:  Quay's commonMain of core/api, core/data, core/player, core/ui, ui/shared,      │
│              ui/player + Gradle-generated sources (OpenAPI, SQLDelight, Compose Res)         │
│     clrMain: CLR actuals + TV wiring (QuayTizenRemote, TvHost, QuayTizenApp)                 │
│   clrLib:    SQLDelight, SQLite driver, PowerSync façade                                     │
│   DotKtX.*:  Compose, lifecycle, navigation3, ktor, koin, coil, kotlinx.serialization, …     │
│        │  P/Invoke                                                                           │
│        ▼                                                                                     │
│ libskiko.so, libe_sqlite3.so (armel, in the TPK)                                             │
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
- **Publish with .NET 11.** The ahead-of-time compiler of .NET 10.0.x crashes on `DotKtX.Coroutines`. .NET publishes no
  NativeAOT runtime for armel, so the `aot` lane builds it from source.
- **Root what is only reached through reflection.** DotKt calls some generic helpers through `MakeGenericMethod`, which
  the compiler cannot see. Without rooting, the first `runBlocking` of the data-layer tests hangs. `clrLib/tests/Aot`
  roots whole assemblies, which makes the test program 17 MB instead of 7 MB. `samples/kotlin-hello/AotRoots`
  (dotktx.compose.tizen, branch `clr/aot`) lists only the helpers, which suits the TV better.

### Parts

- **Packaging.** Third parties may ship a .NET TPK with its own native `.so` files, called through P/Invoke.
  flutter-tizen and Avalonia's Tizen backend ship this way.
- **Host contract.** The C# host owns the window, the GL context, the frame clock, the remote and the player. The C ABI
  between it and the library is `native/include/tvscene.h` (dotktx.compose.tizen, branch `clr/host`). Quay's side of it is
  not written yet; the public Kotlin entry points in `clrMain/kotlin/quay/tizen/` fit it like this:

  | `tvscene.h` | Quay |
  |---|---|
  | `tvs_init` (`data_dir`, `locale`, `density`, callbacks) | builds `QuayTizenRemote(exitApp, openInBrowser)` from the `exit` and `open_browser` callbacks, and shows `QuayTizenApp(remote)`; `data_dir` goes to `QuayConnectionFactory` |
  | `tvs_key_event_received` | `QuayTizenRemote.onKey(platform_name)`, then Compose; returns 1 if either used the key |
  | `tvs_frame`, `tvs_resize`, `tvs_dispose` | the `ComposeScene` |
  | `player_command`, `video_rect`, `tvs_player_state_changed` | the Nucleus player API and `PlayerVideoSurface` |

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
    so all six modules become one module. `internal` spans them, which is harmless, but two modules must not
    declare the same top-level file-facade class (same package and file name). None do today.
  - DotKt has no stable binary interface: every library in the app must be built with the same DotKt version. Wave 3
    uses 0.9.41, and `eng/fetch-ports.py` skips packages built with another one.

## Dependency matrix

Every library in `client/gradle/libs.versions.toml` that the shared modules (`core/api`, `core/data`,
`core/player`, `core/ui`, `ui/shared`, `ui/player`) or a TV app use. Owner means the workstream porting it in
the current program. Package ids follow `DotKtX.<PascalCase root package>`, and
`client/app/tizen/Directory.Build.props` lists them as `QuayClrPackage` items. The status is that of 2026-12-22; the
summary of each CI run lists the packages that exist and the DotKt version they were built with. A port built with
0.9.37 counts as missing until it is rebuilt with 0.9.41.

| Library (version) | Used by (commonMain) | CLR status / owner | CLR replacement / package |
|---|---|---|---|
| kotlin stdlib (2.5.0) | everything | DotKt 0.9.41; its frontend is Kotlin 2.4.21 | DotKt.Stdlib (implicit) |
| kotlinx-coroutines-core (1.11.0) | everything; since the merge also `channels.ReceiveChannel` and `Flow.debounce` | ✅ published upstream (0.9.19) | `DotKtX.Coroutines` |
| compose-runtime (1.13.0) | everything UI | ✅ **dotktx.compose** (0.2.0-bierdav.77); compiler plugin 2.4.21 from upstream | `DotKtX.AndroidX.Compose.Runtime`, `….Compose.Compiler` |
| compose-ui (1.13.0) | core/ui, core/player, ui/* | 🟡 **dotktx.compose** has `.Graphics`, `.Unit`, `.Util`, `.Geometry` and skiko; ❌ `Compose.Ui` itself. skiko's native library must be armel. | `DotKtX.AndroidX.Compose.Ui`, `DotKtX.JetBrains.Skiko` |
| compose-animation, compose-foundation (1.13.0) | core/ui, ui/* (animation: 19 files) | ❌ **dotktx.compose** has not published them | `DotKtX.AndroidX.Compose.Animation`, `…Foundation` |
| compose-material3 (1.13.0) | core/ui, ui/* (39 files) | ❌ **dotktx.compose** has not published it | `DotKtX.AndroidX.Compose.Material3` |
| compose-material-icons-extended (1.7.3) | ui/shared (19 files), ui/player (3); 54 different imports | unowned | `DotKtX.AndroidX.Compose.Material.Icons.Extended`. The full set is huge, so the CLR port should vendor only the icons Quay uses as ImageVector sources (`clrMain/icons/`). |
| compose-material3-adaptive (+layout, +navigation), navigation-suite (1.3.0 / 1.13.0) | declared on ui/shared, but **no commonMain imports** | not needed | drop from the TV build |
| compose-components-resources (1.13.0) | core/ui (`Res`, strings, fonts, drawables), ui/shared | ✅ **dotktx.compose** | `DotKtX.JetBrains.Compose.Components.Resources`. The generated `Res` comes from Gradle in CI, and the JVM resource collectors serve as the CLR actuals. Resource files must be readable from the TPK's `res/`. |
| compose-ui-test, compose-ui-tooling-preview, compose-desktop-jvm | tests / JVM only | not needed | — |
| navigation3-ui (1.2.0) (+ navigation3-runtime, transitive) | ui/shared (5 files) | ❌ **dotktx.compose** has not published it | `DotKtX.AndroidX.Navigation3.Ui` (+ `.Runtime`) |
| androidx.savedstate (transitive, through lifecycle/navigation3) | ui/shared (`androidx.savedstate.serialization`, 1 import) | ✅ **dotktx.compose** | `DotKtX.AndroidX.SavedState` |
| kotlinx-io (transitive, through ktor) | core/data downloads and caches (3 files: `SystemFileSystem`, `Path`, `buffered`) | 🟡 BierDav/ktor `ci-clr-dotkt`, built with 0.9.37 | `DotKtX.Kotlinx.Io`, `.Io.Bytestring` |
| navigationevent-compose (1.1.1) | ui/shared (6 files), ui/player (1), TV Back | ✅ **dotktx.compose** | `DotKtX.AndroidX.NavigationEvent.Compose` |
| lifecycle-viewmodel, -viewmodel-compose, -runtime-compose, -viewmodel-navigation3 (2.11.0) | ui/shared (14 files), ui/player (2) | 🟡 **dotktx.compose** has all but `.ViewModel.Navigation3` | `DotKtX.AndroidX.Lifecycle.*` |
| kotlinx-serialization-json (1.13.0) + compiler plugin | core/api (also `JsonElement`), core/data, ui/shared (routes: polymorphic `NavKey`) | ✅ published upstream (0.1.0; Core brings the compiler plugin). The fork's packages are no longer used. | `DotKtX.Serialization.Core`, `.Json` |
| kotlinx-datetime (0.8.0) | ui/shared `EpisodeRelease.kt` (`LocalDate`, `TimeZone`, `atStartOfDayIn`, `todayIn`); everything else uses `kotlin.time` | ❌ no package yet | `DotKtX.Kotlinx.DateTime` |
| ktor-client-core, content-negotiation, auth, logging, websockets, serialization-kotlinx-json (3.6.2) | core/api (WebSockets for Quay Connect), core/data (HLS downloads), the generated OpenAPI client | 🟡 BierDav/ktor `ci-clr-dotkt` has the I/O layer and an HTTP transport, built with 0.9.37; ❌ no client. **This is what blocks core/api and core/data.** | `DotKtX.Io.Ktor.Client.*` (expected ids; the WebSockets plugin is part of client-core). Needs a **CLR engine** on `System.Net.Http.HttpClient` that also does WebSockets: `HttpClient { }` with no engine argument (core/data `hlsHttpClient`) must find it as the default engine. |
| ktor-client-okhttp / cio / js | engines for the other targets | replaced | the ktor-client workstream's CLR engine |
| ktor-client-mock, turbine, kotlinx-coroutines-test | tests | not needed | — |
| koin-core, koin-compose, koin-compose-viewmodel (4.2.2) | core/data (2 files), ui/shared (1) | ✅ Core and Compose on BierDav/koin `ci-clr-dotkt` (0.1.0-bierdav.7); ❌ Compose.ViewModel | `DotKtX.Koin.*` |
| coil-compose, coil-network-ktor3, coil-svg (3.7.0) | ui/shared (5 files) | 🟡 BierDav/coil `ci-clr-dotkt` has `DotKtX.Okio`, `DotKtX.Coil3`, `.Network`, `.Singleton` (0.1.0-bierdav.13); ❌ `.Compose`, `.Network.Ktor3` and `.Svg` wait on Compose UI, ktor and skiko. Image decoding goes through skiko's `Image.makeFromEncoded`, as on desktop. | `DotKtX.Coil3.*` |
| haze, haze-blur (2.2.0) | ui/shared (3 files), ui/player (2) | ❌ unowned. Blur uses skiko `RuntimeEffect`/`ImageFilter`. | `DotKtX.ChrisBanes.Haze`. Fallback: a no-blur `hazeEffect` shim, which the TV can afford to lose. |
| materialkolor material-color-utilities (6.0.0) | ui/shared (1 file) | ✅ BierDav/MaterialKolor `ci-clr-dotkt` (6.0.0-bierdav.9) | `DotKtX.MaterialKolor.Utilities` |
| powersync-core, powersync-sqldelight (1.16.3) | core/data (5 files: schema, connector, `ProfileSyncStore`, `ActiveProfileHost`) | 🟡 local-only façade in `clrLib/PowerSync`, no sync | [PowerSync and SQLDelight](#powersync-and-sqldelight) |
| sqldelight runtime, coroutines-extensions (2.4.1) | core/data (6 files), ui/shared (11), ui/player (1) | ✅ `clrLib/SqlDelight` and the driver in `clrLib/Sqlite` | [PowerSync and SQLDelight](#powersync-and-sqldelight) |
| nucleus media-player, media-hls (3.0.6) | ui/player commonMain (`VideoPlayerState`, `createVideoPlayerState`, `MediaTrack`, `TrackType`, `InitialPlayerState`) | **unowned**; the player itself belongs to **tizen-host** | `DotKtX.Nucleus.MediaPlayer`: a CLR actual of Nucleus' common player API over the Tizen player (`Tizen.Multimedia.Player` or AVPlay), which plays HLS natively |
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
  - `SyncStatus`/`currentStatus` is missing. `SharedAccountScreen` and `UiStateKeeper` in ui/shared need it.
  - It is not PowerSync's file format (JSON rows behind views). Step two starts from a new database file.

**Step two** is to back the façade with PowerSync's .NET SDK (`PowerSync.Common`), which loads the same Rust core
extension as the other apps. First check that the extension exists for armel; if not, it has to be built.

**SQLite on the TV.** SQLitePCLRaw's `lib.e_sqlite3` 2.1.14 ships `libe_sqlite3.so` for `linux-armel` (soft-float) as well
as `linux-arm` (hard-float), so SQLite needs no build of our own. The TPK takes the `linux-armel` one. It needs glibc 2.28,
which is within the TV's 2.30.

## expect/actual inventory

Every `expect` in Quay's client modules (`grep -rn 'expect ' client --include='*.kt'`), with its actuals and the
CLR decision. The CLR actuals live in `client/app/tizen/clrMain/kotlin/` (✅ written, 🚧 stub). None has been compiled
together with Quay's code yet, because the ports are missing.

| expect (module, file) | Android | JVM (macOS) | Wasm (browser) | CLR (Tizen) |
|---|---|---|---|---|
| `val IoDispatcher: CoroutineDispatcher` (ui/shared, `IoDispatcher.kt`) | `Dispatchers.IO` | `Dispatchers.IO` | `Dispatchers.Default` | ✅ `Dispatchers.Default` (thread pool; switch to `IO` if DotKtX.Coroutines adds it) |
| `internal fun ImageRequest.Builder.readablePixels()` (ui/shared, `connect/ConnectTint.kt`) | `allowHardware(false)` | `this` | `this` | ✅ `this` (Skia bitmaps are readable) |
| `internal fun formatEpisodeDate(date: LocalDate, tag: String): String` (ui/shared, `screens/EpisodeRelease.kt`) | `DateFormat` best pattern | `ofLocalizedPattern("MMMd")` | `Intl.DateTimeFormat` | ✅ .NET's month-and-day pattern of the language. Like `displayLanguage`, it needs ICU for anything but English. |
| `internal val wheelStep: Dp` (ui/shared, `connect/WheelStep.kt`) | 64 dp | 10 dp on macOS, 32 dp elsewhere | 1 dp | ✅ 32 dp (only a USB mouse scrolls on a TV) |
| `@Composable internal fun PlayerVideoSurface(player, contentScale, modifier)` (ui/player, `PlayerVideoSurface.kt`) | Nucleus `VideoPlayerSurface` (Nucleus plays through media3 there) | Nucleus texture view (`TextureView`) | `<video>` → WebGL texture | 🚧 empty `Box`. Target: the Tizen player renders on its video plane under the GL window (punch-through); the Box reports its bounds to the host (`player.setDisplayRoi`) and Compose leaves the area transparent. |
| `internal val playerOwnsSubtitles: Boolean` (ui/player) | false | `textureSink != null` | true | ✅ true (Compose draws subtitles over the HUD) |
| `internal fun displayLanguage(tag: String): String` (ui/player) | `Locale.forLanguageTag(tag).displayLanguage` | same | `Intl.DisplayNames` | ✅ `System.Globalization.CultureInfo.GetCultureInfo(tag).DisplayName`, falling back to the tag. This needs ICU, or `InvariantGlobalization=false` with ICU in the TPK. |
| `@Composable internal fun ProvideTranslations(uiTag, content)` (core/ui, `i18n/QuayLocalization.kt`) | Schmäh | Schmäh | `content()` (no Schmäh wasm SDK) | ✅ `content()`, as on Wasm |
| `@Composable fun quayString(resource, vararg args)` (core/ui) | Schmäh lookup | Schmäh lookup | `stringResource` | ✅ `stringResource` (bundled strings) |
| `expect interface QuayConnectionFactory` (core/data, `sync/QuayConnectionFactory.kt`) | typealias `PersistentConnectionFactory` | typealias `PersistentConnectionFactory` | interface → `WebConnectionFactory` | ✅ interface holding the data directory (`Application.Current.DirectoryInfo.Data`) |
| `internal fun openPowerSyncDatabase(...)` (core/data) | PowerSync | PowerSync | PowerSync web worker | ✅ `LocalPowerSyncDatabase`, without sync ([above](#powersync-and-sqldelight)) |
| `internal fun powerSyncSqlDriver(db, scope): SqlDriver` (core/data) | PowerSync driver | PowerSync driver | `WebPowerSyncDriver` | ✅ `SqliteDriver` over the façade's connection |
| `@Composable fun PreviewPlayerSurface(streamUrl, startPositionSeconds, muted, active, onFirstFrame, modifier)` (core/player) | media3 ExoPlayer | Nucleus `VideoPlayerSurface` | `<video>` | ✅/🚧 empty `Box`. `onFirstFrame` never fires, so the hero keeps its static backdrop. A muted preview can come later from a second Tizen player. |
| Compose resources' generated `expect` resource collectors (core/ui, generated) | generated | generated | generated | ✅ Gradle's `jvmMainResourceCollectors`, read in place |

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
| `KClass.simpleName` (`failure::class.simpleName`) | core/data `HlsHttp.kt` (timeout detection by exception class name) | reflection not listed | **Resolves** (CI run 3). It only matches if DotKt keeps ktor's Kotlin class names; switching the check to `is HttpRequestTimeoutException` is more robust. |
| `::class` in kotlinx.serialization `polymorphic(NavKey::class) { subclass(...) }` | ui/shared `QuayApp.kt` | class literals ✅ (generics are reified) | Depends on the serialization port's `KClass` support. |
| `@JvmInline value class` | core/data `model/Types.kt` (6 ids) | ✅ "value class is a real class", `@JvmInline` not required | Ids are boxed objects on the CLR. That costs allocation, not correctness, and `@JvmInline` must still resolve as an annotation. |
| `Double`/`Float` → `String` (`toString()`, templates) | 17 files (durations, sizes, progress) | ⚠️ .NET formatting: `4.0` prints as `4` | Visible text such as sizes and progress may change; snapshot the strings in a CLR smoke test. |
| `String.format` (Java `%d` style) | **none** in commonMain (tests only) | ⚠️ .NET composite format | No impact. |
| `Regex` | 6 files | ✅, with documented option differences | Check the patterns used for HLS playlist parsing (`core/data/download`). |
| User `CharSequence`/`Appendable` implementations | none | ❌ | No impact. |
| `internal` across modules | 6 modules in one assembly | `internal` = assembly | No impact: everything compiles into one assembly. |
| Flat MPP (no intermediate source sets) | Quay uses `commonMain` + per-platform sets only | ✅ flat split only | No impact (no `nonWebMain`-style intermediate sets in these modules). |

### DotKt bugs that Quay's code runs into

The shared code stays as it is: the fixes should go into DotKt. The sites are from a source search on 2026-12-22. Once the
modules compile, `find-dotkt-bugs.py` can scan the compiler's own output; it finds nothing in `clrLib` and its tests.

| Pattern | Sites | What happens |
|---|---|---|
| suspend call inside `try` in a loop | 9 | silent: runs only once |
| `a ?: b` with two nullable numbers or Booleans | 11 | `InvalidProgramException` |
| function value passed as a `fun interface` | 3 | does not compile |
| mixed-width arithmetic compared directly | up to 3 | `InvalidCastException` |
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
| ui/player `PlayerSession.kt:389` | saving playback progress regularly |
| ui/shared `connect/QuayConnect.kt:160` | reconnecting the event stream |
| ui/shared `screens/SharedDownloadsScreen.kt:158` | looking up the title of each download |
| ui/shared `screens/SharedHomeScreen.kt:256` | looking up the episodes of each show in Continue watching |

**`a ?: b` where both are nullable numbers or Booleans** throws `InvalidProgramException`. `?: return`, `?: throw` and
`?: 0` are fine. 11 places:

- core/data `sync/QuayUploadConnector.kt:84`
- ui/shared `screens/HeroWatch.kt:60`, `screens/SharedTitleScreen.kt:1013` and `:1111`, `restore/PageScroll.kt:260`,
  `connect/ConnectOverlay.kt:961`
- ui/player `PlayerControls.kt:307`, `PlayerScaffold.kt:331`, `PlayerSession.kt:531`, `:532` and `:675`

**Arithmetic compared directly, when its left operand is the narrower type** (`int * float >= x`), throws
`InvalidCastException`. Swapping the operands or using a `val` avoids it. 3 candidates: ui/shared `screens/LogoInk.kt:76`
and `:79`, ui/player `PlayerSession.kt:804`.

**A function value passed as a `fun interface`**, whether a variable or a reference like `keeper::setStack`, stops the build when
the interface is in another assembly ("SAM conversion has no projected CLR delegate target or operand"). In the same
assembly it throws `InvalidCastException` at run time. A lambda works: `flow.collect { handler(it) }`. The scanner does not
look for this one. All 3 places pass a reference to `Flow.collect`: ui/shared `restore/UiStateKeeper.kt:302`, ui/player
`ConnectPlayerReceiver.kt:116` and `PlayerRestore.kt:27`.

**Finding a serializer by type at run time** (`serializer<T>()`) needs rooting under NativeAOT. It failed in the `aot` lane.
In the data-layer tests, which root the serialization libraries and the assembly with the classes, it works for a class and
for a `List` of one. Looking it up by an object's class is untested. Quay relies on such lookups here:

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

**Data layer** (16 tests, against Quay's own `QuayDatabase`):

| | .NET runtime | NativeAOT |
|---|---|---|
| Linux x64 | ❌ 10 of 16 fail | ✅ |
| Linux arm64 | ✅ | not tested |
| macOS arm64 | ✅ | ✅ |
| Linux armel | not tested | not tested |

The x64 failure is a DotKt bug that only matters with a JIT, so not on the TV ([clr-notes.md](clr-notes.md)).

**core/api and core/data** do not compile yet: 491 errors, every one in a file that imports a missing library.

| Missing | Imports | Uses |
|---|---|---|
| ktor (client, WebSockets, content negotiation, auth, logging) | 37 | 117 |
| kotlinx-io | 5 | 9 |

SQLDelight, the PowerSync façade, koin, coroutines and serialization all resolve. No error points at a Kotlin feature DotKt
lacks, but kotc stops before DotKt's own compiler runs, so more can turn up there.

**All six modules:** 8,235 errors. Compose UI causes most of them. Also missing: ktor, haze, navigation3, Nucleus,
kotlinx-io, kotlinx-datetime, Coil's Compose part and koin's ViewModel part. The published `androidx.compose.ui.text.intl.Locale`
has no `toLanguageTag()`, which core/ui needs.


## Layout

```
client/app/tizen/
  Quay.Tizen.ktproj        DotKt.Sdk.Mpp; Quay's commonMain + generated sources + clrMain.
                           -p:QuayModules=data builds core/api and core/data only
  Directory.Build.props    versions, and the ports Quay needs (QuayClrPackage)
  global.json              DotKt.Sdk / DotKt.Sdk.Mpp pins
  NuGet.config             artifacts/feed (ports from the forks), dotkt.utatane.dev, nuget.org
  clrMain/kotlin/quay/…    CLR actuals (table above); quay/tizen/ is the TV wiring
  clrLib/                  SqlDelight, Sqlite, PowerSync, and tests/ (tests/Aot compiles them ahead of time)
  eng/generate-sources.sh  the Gradle tasks that generate sources
  eng/fetch-ports.py       fills artifacts/feed from the forks' ci-* releases
  eng/report-errors.py     summarises a build log by missing library
  eng/MavenSources.targets compiles pinned source JARs from Maven Central
```

To run the data-layer tests (.NET 10 SDK; .NET 11 as well for the ahead-of-time build):

```
cd client/app/tizen
eng/generate-sources.sh data
dotnet run --project clrLib/tests/DataTests.ktproj -c Release
dotnet publish clrLib/tests/Aot -c Release -r linux-x64 -o artifacts/aot && artifacts/aot/DataTestsAot
```

`.github/workflows/tizen-dotnet.yml` (push to `t3/tizen-dotnet`, `workflow_dispatch`) does the same on Linux and macOS,
and that must pass. A second job compiles Quay, once with `QuayModules=data` and once with everything, and writes the
report above. It does not fail when Quay does not compile.

## Next steps

1. **ktor client** with a CLR engine, and the forks' other packages rebuilt with DotKt 0.9.41. Then core/api and core/data
   can compile.
2. **DotKt fixes** for the bugs [above](#dotkt-bugs-that-quays-code-runs-into): the loop bug hits downloads, the stream cache
   and saving progress.
3. **Compose and the rest,** module by module: core/ui, ui/shared, then ui/player, which needs Nucleus' player API over
   the Tizen player.
4. **With the `aot` and `host` lanes:** export Quay's entry points as `tvscene.h` functions, and run the data layer on
   armel.
5. **Sign-in and platform:** `TizenAuth` (pairing from a phone, as `WebTvSignIn` does) and a `TizenPlatformBridge`, then
   swap `SharedLoadingScreen` in `QuayTizenApp` for `QuayApp(windowInsets = TvWindowInsets)`.
6. **Sync:** PowerSync's core extension behind the façade, and `SyncStatus`.
7. **TPK packaging job** (`tizen package -t tpk`, signed with the Samsung certificate).
