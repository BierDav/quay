# Quay on Samsung TVs through Tizen .NET (DotKt)

Status: **scaffold**. `client/app/tizen/` compiles nothing yet, because the CLR ports of Quay's libraries have
not been published. `.github/workflows/tizen-dotnet.yml` downloads whatever the porting workstreams have
published, tries to build, and reports in its job summary how far the build gets. The Gradle build and the
other apps are unchanged.

Quay's TV app on Samsung today is the browser app (`client/app/web`, Wasm) inside a Tizen web-app launcher.
This route runs the same shared Compose UI natively instead. Kotlin is compiled to .NET IL by DotKt, Compose
renders through skiko (Skia) into a GL surface, and video plays through Tizen's own player.

## Architecture

```
┌──────────────────────── Tizen .NET TPK (TizenFX 12, .NET 8, armel) ────────────────────────┐
│ C# host (BierDav/dotktx.compose.tizen)                                                     │
│   Tizen.Applications.CoreUIApplication → ElmSharp/NUI window + EGL/GLES surface            │
│   remote keys (EFL key names) ─┐       frame clock (vsync) ─┐        Tizen player (AVPlay/  │
│                                ▼                            ▼        MediaPlayer, HLS)      │
│ Quay.Tizen.dll  ← DotKt (Kotlin 2.x FIR → BIR → CIR → CIL), DotKt.Sdk.Mpp                   │
│   common: Quay's commonMain of core/api, core/data, core/player, core/ui, ui/shared,        │
│           ui/player + Gradle-generated sources (OpenAPI, SQLDelight, Compose Res)           │
│   clrMain: CLR actuals + TV wiring (QuayTizenRemote, TvHost, QuayTizenApp)                  │
│ DotKtX.* libraries (Compose ui/foundation/material3, lifecycle, navigation3, ktor, koin,    │
│   coil, kotlinx.serialization, …), each a CLR port of the upstream commonMain                │
│ DotKtX.JetBrains.Skiko (org.jetbrains.skia API) ──P/Invoke──► libskiko.so (armv7, in TPK)    │
└──────────────────────────────────────────────────────────────────────────────────────────────┘
```

- **Packaging.** Third parties may ship a .NET TPK, and a TPK may carry its own native `.so` files called
  through P/Invoke. flutter-tizen and Avalonia's Tizen backend ship this way. `libskiko.so` (32-bit ARM) and
  `libe_sqlite3.so` (SQLitePCLRaw) go into the TPK's `lib/`.
- **Host contract.** The C# host owns the window, the GL context, the frame clock and the remote. It calls into
  Quay through three public Kotlin entry points in `clrMain/kotlin/quay/tizen/`:
  - `QuayTizenRemote(exitApp, openInBrowser)`, built once.
  - `QuayTizenRemote.onKey(keyName): Boolean`, called for every key-down before Compose sees it.
  - `QuayTizenApp(remote)`, the root composable the host's `ComposeScene` shows.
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
  - Compose and kotlinx.serialization run as stock compiler-plugin JARs (`DotKtCompilerPlugin`), the same
    pattern as dotktx.compose.
  - The result is one assembly, `Quay.Tizen.dll`. DotKt's MPP is single-target and flat (no `-Xfragments`),
    so all six modules become one module. `internal` spans them, which is harmless, but two modules must not
    declare the same top-level file-facade class (same package and file name). None do today.

## Dependency matrix

Every library in `client/gradle/libs.versions.toml` that the shared modules (`core/api`, `core/data`,
`core/player`, `core/ui`, `ui/shared`, `ui/player`) or a TV app use. Owner means the workstream porting it in
the current program. Package ids follow `DotKtX.<PascalCase root package>`, and
`client/app/tizen/Directory.Build.props` lists them as `QuayClrPackage` items.

| Library (version) | Used by (commonMain) | CLR status / owner | CLR replacement / package |
|---|---|---|---|
| kotlin stdlib (2.5.0) | everything | DotKt stdlib; frontend is 2.4.21, the move to 2.5 is owned by **dotkt-kotlin25**; .NET 8 by **dotkt-net8** | DotKt.Stdlib (implicit) |
| kotlinx-coroutines-core (1.11.0) | everything | ✅ published upstream (0.9.16) | `DotKtX.Coroutines` |
| compose-runtime (1.13.0) | everything UI | dotktx.compose has 1.11.1; the move to 1.13.0 is owned by **compose-runtime-bump** | `DotKtX.AndroidX.Compose.Runtime` |
| compose-ui (1.13.0) | core/ui, core/player, ui/* | **compose-ui**, **compose-ui-graphics** on skiko (**skiko-kotlin**, **skiko-native-arm32**). 🟡 wave 1: libskiko for linux-x64/arm64 is on BierDav/skiko `ci-clr-native-desktop` (`skiko-native-linux-*.zip`); `src/Skiko` does not compile yet, which blocks everything above the base Compose modules | `DotKtX.AndroidX.Compose.Ui`, `DotKtX.JetBrains.Skiko` |
| compose-animation, compose-foundation (1.13.0) | core/ui, ui/* (animation: 18 files) | **compose-foundation**, **compose-foundation-layout** | `DotKtX.AndroidX.Compose.Animation`, `…Foundation` |
| compose-material3 (1.13.0) | core/ui, ui/* | **compose-material3** | `DotKtX.AndroidX.Compose.Material3` |
| compose-material-icons-extended (1.7.3) | ui/shared, ui/player (18 files, 88 icon imports) | unowned (**compose-material3** is closest) | `DotKtX.AndroidX.Compose.Material.Icons.Extended`. The full set is huge, so the CLR port should vendor only the ~90 icons Quay uses as ImageVector sources (`clrMain/icons/`). |
| compose-material3-adaptive (+layout, +navigation), navigation-suite (1.3.0 / 1.13.0) | declared on ui/shared, but **no commonMain imports** | not needed | drop from the TV build |
| compose-components-resources (1.13.0) | core/ui (`Res`, strings, fonts, drawables), ui/shared | **compose-adaptive-resources** | `DotKtX.JetBrains.Compose.Resources`. The generated `Res` comes from Gradle in CI, and the JVM resource collectors serve as the CLR actuals. Resource files must be readable from the TPK's `res/`. |
| compose-ui-test, compose-ui-tooling-preview, compose-desktop-jvm | tests / JVM only | not needed | — |
| navigation3-ui (1.2.0) (+ navigation3-runtime, transitive) | ui/shared (`androidx.navigation3.runtime`: 11 imports) | **androidx-navigation** | `DotKtX.AndroidX.Navigation3.Ui` (+ `.Runtime`) |
| androidx.savedstate (transitive, through lifecycle/navigation3) | ui/shared (`androidx.savedstate.serialization`, 1 import) | **androidx-lifecycle** / **androidx-navigation** | `DotKtX.AndroidX.SavedState` |
| kotlinx-io (transitive, through ktor) | core/data downloads (`kotlinx.io.files.SystemFileSystem`, `Path`, `buffered`: 8 imports) | **ktor-client** (ktor's I/O depends on it) | `DotKtX.KotlinX.IO` (`SystemFileSystem` on `System.IO`); not in DotKt's stdlib, as CI confirmed (`SystemFileSystem` unresolved) |
| navigationevent-compose (1.1.1) | ui/shared, ui/player (6 files), TV Back | **androidx-navigation** | `DotKtX.AndroidX.NavigationEvent.Compose` |
| lifecycle-viewmodel, -viewmodel-compose, -runtime-compose, -viewmodel-navigation3 (2.11.0) | ui/shared (14 files), ui/player | **androidx-lifecycle** (navigation3 glue possibly **androidx-navigation**) | `DotKtX.AndroidX.Lifecycle.*` |
| kotlinx-serialization-json (1.13.0) + compiler plugin | core/api, core/data, ui/shared (routes: polymorphic `NavKey`) | ✅ wave 1: published on BierDav/kotlinx.serialization `ci-clr-dotkt` (1.13.0-bierdav.4; plugin 2.4.21-bierdav.4) | `DotKtX.Kotlinx.Serialization.Core`, `.Json`, `.Compiler` |
| kotlinx-datetime (0.8.0) | declared, but commonMain imports **none** (Quay uses `kotlin.time.Instant`/`Clock`) | **small-libs**, not needed for Quay itself | drop unless a dependency needs it |
| ktor-client-core, content-negotiation, auth, logging, serialization-kotlinx-json (3.6.2) | core/api, core/data (HLS downloads) | 🟡 wave 1: BierDav/ktor `ci-clr-dotkt` has only the I/O layer (`DotKtX.Kotlinx.Io`, `.Io.Bytestring`, `DotKtX.Io.Ktor.Utils.Io`, 3.6.2-clr.0.1.0-bierdav.6); the client is blocked on DotKt bugs (Int/Long compare, inline/suspend) | `DotKtX.Io.Ktor.Client.*` (expected ids). Needs a **CLR engine** on `System.Net.Http.HttpClient`: `HttpClient { }` with no engine argument (core/data `hlsHttpClient`) must find it as the default engine. |
| ktor-client-okhttp / cio / js | engines for the other targets | replaced | the ktor-client workstream's CLR engine |
| ktor-client-mock, turbine, kotlinx-coroutines-test | tests | not needed | — |
| koin-core, koin-compose, koin-compose-viewmodel (4.2.2) | core/data, ui/shared | **koin** (BierDav/koin, clr/dotkt) | `DotKtX.Koin.*` |
| coil-compose, coil-network-ktor3 (3.7.0) | ui/shared, ui/player (13 files) | 🟡 wave 1: BierDav/coil `ci-clr-dotkt` publishes `DotKtX.Okio`, `DotKtX.Coil3`, `.Network`, `.Singleton` (0.1.0-bierdav.6, compile only); `Coil3.Compose` waits on Compose UI. Image decoding goes through skiko's `Image.makeFromEncoded`, as on desktop. | `DotKtX.Coil3.*` |
| haze, haze-blur (2.2.0) | ui/shared, ui/player (5 files) | **small-libs** (presumed). Blur uses skiko `RuntimeEffect`/`ImageFilter`. | `DotKtX.ChrisBanes.Haze`. Fallback: a no-blur `hazeEffect` shim, which the TV can afford to lose. |
| materialkolor material-color-utilities (6.0.0) | ui/shared (1 file) | ✅ wave 1: published on BierDav/MaterialKolor `ci-clr-dotkt` (6.0.0-bierdav.5) | `DotKtX.MaterialKolor.Utilities` |
| powersync-core, powersync-sqldelight (1.16.3) | core/data (5 files: schema, connector, `ProfileSyncStore`, `ActiveProfileHost`) | **unowned** | see [PowerSync and SQLDelight](#powersync-and-sqldelight) |
| sqldelight runtime, coroutines-extensions, sqlite-driver (2.4.1) | core/data (5 files), ui/shared (9), ui/player (1) | **unowned** | SQLDelight runtime and coroutines-extensions commonMain ported with DotKt.Sdk.Mpp, plus a `SqlDriver` on Microsoft.Data.Sqlite |
| nucleus media-player, media-hls (3.0.6) | ui/player commonMain (`VideoPlayerState`, `createVideoPlayerState`, `MediaTrack`, `TrackType`, `InitialPlayerState`) | **unowned**; the player itself belongs to **tizen-host** | `DotKtX.Nucleus.MediaPlayer`: a CLR actual of Nucleus' common player API over the Tizen player (`Tizen.Multimedia.Player` or AVPlay), which plays HLS natively |
| media3 exoplayer/-hls/-ui/-session/-cast (1.11.1), mediarouter | Android actuals only | replaced | the Tizen player (**tizen-host**) |
| hls.js (1.7.4, npm) | browser actuals only | replaced | the Tizen player plays HLS natively |
| Schmäh compose SDK | core/ui (Gradle plugin and `quayString` actuals) | no CLR SDK | bundled strings: Compose resources' `strings.xml`, exactly as the Wasm app does (`clrMain/.../QuayStrings.clr.kt`) |
| androidx activity-compose, appcompat, tv-material | Android apps (`ui/tv` is Android-only) | not needed | `ui/shared`'s TV mode (`TvRemoteScope`) replaces tv-material |
| Kermit (transitive through PowerSync) | wasm actual only | not needed | — |

### PowerSync and SQLDelight

The decision is to **keep SQLDelight, on Microsoft.Data.Sqlite, and put PowerSync behind a CLR façade.**
HTTP-only repositories on the TV are rejected. SQLDelight queries reach well beyond `core/data`:
`ui/shared` (9 files) and `ui/player` collect `Query.asFlow()` results directly. Swapping them for HTTP
repositories would fork the shared UI, which is the opposite of this program's goal.

1. **SQLDelight.** Port `app.cash.sqldelight:runtime` and `coroutines-extensions` (small, pure-Kotlin
   commonMain) with DotKt.Sdk.Mpp. Quay generates async code (`generateAsync = true`), so the CLR `SqlDriver`
   wraps `Microsoft.Data.Sqlite`. Through SQLitePCLRaw it ships `libe_sqlite3.so` for `linux-arm`, which runs
   on Tizen's armel userland.
2. **PowerSync.** Quay uses a small API surface: `PowerSyncDatabase`, `Schema`/`Table`/`Column`/`Index`,
   `PowerSyncBackendConnector`/`PowerSyncCredentials`, `CrudTransaction`/`UpdateType` and `SyncOptions`.
   - Step one: a `com.powersync` Kotlin façade in a Quay-owned CLR library that implements those types as a
     local-only database (no sync) over the same Microsoft.Data.Sqlite connection. The TV is then signed in,
     browses over the API, and writes progress locally.
   - Step two: back the façade with PowerSync's .NET SDK (`PowerSync.Common`), which loads the same Rust
     core extension. Before relying on it, verify that the SDK ships `linux-arm` (32-bit) native binaries.
3. Until then, `clrMain/kotlin/quay/data/sync/QuayConnectionFactory.clr.kt` stubs `openPowerSyncDatabase` and
   `powerSyncSqlDriver` with `TODO()`.

## expect/actual inventory

Every `expect` in Quay's client modules (`grep -rn 'expect ' client --include='*.kt'`), with its actuals and the
CLR decision. The CLR actuals live in `client/app/tizen/clrMain/kotlin/` (✅ written, 🚧 stub).

| expect (module, file) | Android | JVM (macOS) | Wasm (browser) | CLR (Tizen) |
|---|---|---|---|---|
| `val IoDispatcher: CoroutineDispatcher` (ui/shared, `IoDispatcher.kt`) | `Dispatchers.IO` | `Dispatchers.IO` | `Dispatchers.Default` | ✅ `Dispatchers.Default` (thread pool; switch to `IO` if DotKtX.Coroutines adds it) |
| `internal fun ImageRequest.Builder.readablePixels()` (ui/shared, `connect/ConnectTint.kt`) | `allowHardware(false)` | `this` | `this` | ✅ `this` (Skia bitmaps are readable) |
| `internal val wheelStep: Dp` (ui/shared, `connect/WheelStep.kt`) | 64 dp | 10 dp on macOS, 32 dp elsewhere | 1 dp | ✅ 32 dp (only a USB mouse scrolls on a TV) |
| `@Composable internal fun PlayerVideoSurface(player, contentScale, modifier)` (ui/player, `PlayerVideoSurface.kt`) | Nucleus `VideoPlayerSurface` (Nucleus plays through media3 there) | Nucleus texture view (`TextureView`) | `<video>` → WebGL texture | 🚧 empty `Box`. Target: the Tizen player renders on its video plane under the GL window (punch-through); the Box reports its bounds to the host (`player.setDisplayRoi`) and Compose leaves the area transparent. |
| `internal val playerOwnsSubtitles: Boolean` (ui/player) | false | `textureSink != null` | true | ✅ true (Compose draws subtitles over the HUD) |
| `internal fun displayLanguage(tag: String): String` (ui/player) | `Locale.forLanguageTag(tag).displayLanguage` | same | `Intl.DisplayNames` | ✅ `System.Globalization.CultureInfo.GetCultureInfo(tag).DisplayName`, falling back to the tag. This needs ICU, or `InvariantGlobalization=false` with ICU in the TPK. |
| `@Composable internal fun ProvideTranslations(uiTag, content)` (core/ui, `i18n/QuayLocalization.kt`) | Schmäh | Schmäh | `content()` (no Schmäh wasm SDK) | ✅ `content()`, as on Wasm |
| `@Composable fun quayString(resource, vararg args)` (core/ui) | Schmäh lookup | Schmäh lookup | `stringResource` | ✅ `stringResource` (bundled strings) |
| `expect interface QuayConnectionFactory` (core/data, `sync/QuayConnectionFactory.kt`) | typealias `PersistentConnectionFactory` | typealias `PersistentConnectionFactory` | interface → `WebConnectionFactory` | 🚧 interface holding the data directory (`Application.Current.DirectoryInfo.Data`) |
| `internal fun openPowerSyncDatabase(...)` (core/data) | PowerSync | PowerSync | PowerSync web worker | 🚧 `TODO()` → PowerSync façade ([above](#powersync-and-sqldelight)) |
| `internal fun powerSyncSqlDriver(db, scope): SqlDriver` (core/data) | PowerSync driver | PowerSync driver | `WebPowerSyncDriver` | 🚧 `TODO()` → SQLDelight driver over the façade's Microsoft.Data.Sqlite connection |
| `@Composable fun PreviewPlayerSurface(streamUrl, startPositionSeconds, muted, active, onFirstFrame, modifier)` (core/player) | media3 ExoPlayer | Nucleus `VideoPlayerSurface` | `<video>` | ✅/🚧 empty `Box`. `onFirstFrame` never fires, so the hero keeps its static backdrop. A muted preview can come later from a second Tizen player. |
| Compose resources' generated `expect` resource collectors (core/ui, generated) | generated | generated | generated | ✅ CI copies Gradle's `jvmMainResourceCollectors` into `clrMain/generated/` as the CLR actuals |

## Kotlin features Quay uses that DotKt marks unsupported or different

Checked against `docs/user/supported-features.md` and `docs/user/kotlin-on-clr-differences.md` in tmyt/dotkt
(SDK 0.9.37), over the six common source sets.

| Feature in Quay | Where | DotKt | Impact / action |
|---|---|---|---|
| Kotlin **2.5** language/stdlib (Quay builds with 2.5.0) | everywhere | frontend is 2.4.21 | The compose and serialization compiler plugins must match kotc's Kotlin version (2.4.21 today, see `eng/CompilerPlugins.targets`). Quay's commonMain uses no 2.5-only syntax: no context parameters, `when` guards, `$$` strings or explicit backing fields were found. **dotkt-kotlin25** removes the mismatch. |
| Kotlinx libraries other than coroutines/atomicfu | everywhere | ❌ "each needs its own CLR port" | the [matrix](#dependency-matrix) |
| `kotlin.time.Instant`, `Clock`, `Duration`, `TimeSource`, `TestTimeSource` | 15 files (core/data, ui/*) | not listed in the matrix | **Resolves** in DotKt 0.9.37's stdlib (CI run 3: no unresolved `kotlin.time` references). Runtime behaviour (ISO-8601 parsing of API timestamps) is still unverified. |
| `kotlin.uuid.Uuid` (`@OptIn(ExperimentalUuidApi)`) | core/data `ProgressSlotId.kt`, `ProfileSyncStore.kt` | not listed | **Resolves** (CI run 3). |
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

## What CI shows today

CI run 3 is the best-effort build (`-p:QuayOnlyAvailablePackages=true`, net10.0, DotKt 0.9.37). Its results:

- Restore succeeds with DotKt.Sdk.Mpp, DotKtX.Coroutines/AtomicFU and the Compose runtime from
  dotkt.utatane.dev. No `ci-*` release exists yet on any BierDav fork.
- kotc runs over all six common source sets plus generated sources and clrMain (DotKt's MPP split, compiler
  plugins and dll→klib projection of 169 BCL references all work). It reports about 10.6k errors.
- Nearly all errors are fallout from the missing ports. 8.4k are `unresolved reference`; most of the rest are
  inference failures and `@Composable` context errors that follow from unresolved Compose types.
- By source set: ui/shared 6.1k, the Compose resource accessors 1.7k, ui/player 1.2k, core/data 0.6k,
  SQLDelight 0.5k, OpenAPI 0.2k, core/ui 0.15k, core/api 69, clrMain under 100.
- No error points at a Kotlin language feature DotKt lacks. The serialization plugin is active: it reports
  "serializer was not found for `JsonElement`", which needs the kotlinx.serialization port.

## How the scaffold is laid out

```
client/app/tizen/
  Quay.Tizen.ktproj          DotKt.Sdk.Mpp; DotKtCommon = the six modules' commonMain + generated sources
  Directory.Build.props      TargetFramework (net8.0; CI uses net10.0 until dotkt-net8), QuayClrPackage list
  NuGet.config               artifacts/feed (ci-* release assets) → dotkt.utatane.dev → nuget.org
  global.json                DotKt.Sdk / DotKt.Sdk.Mpp pins (CI repins to the newest in the feed)
  eng/CompilerPlugins.targets  Compose + kotlinx.serialization plugin JARs, SHA-pinned for 2.4.21
  clrMain/kotlin/quay/…      CLR actuals (table above)
  clrMain/kotlin/quay/tizen/ QuayTizenRemote, TvHost, QuayTizenApp (TV wiring)
```

`.github/workflows/tizen-dotnet.yml` (push to `t3/tizen-dotnet`, `workflow_dispatch`) runs these stages:

1. Downloads every `.nupkg` of every `ci-*` release on the BierDav forks into the local feed.
2. Lists which of the packages Quay needs exist.
3. Runs Gradle for the generated sources: the OpenAPI client, the `QuayDatabase` SQLDelight interface and
   Compose `Res`.
4. Runs `dotnet restore`, then `dotnet build`.

Each stage continues on failure, and the job summary reports how far the run got, with the first errors
grouped by Quay module.

## Next steps

1. When the Compose and library ports publish, drive the CI build to green module by module. Order:
   - core/api: ktor, serialization.
   - core/ui: Compose and resources.
   - core/data: SQLDelight plus the PowerSync façade.
   - ui/shared.
   - ui/player: needs a Nucleus API actual over the Tizen player.
2. Write the `com.powersync` façade and the SQLDelight Microsoft.Data.Sqlite driver (Quay-owned, a
   `client/app/tizen/clrLib/` project).
3. Write `TizenAuth` (pairing sign-in from a phone, as `WebTvSignIn` does) and a `TizenPlatformBridge`, then
   swap `SharedLoadingScreen` in `QuayTizenApp` for `QuayApp(windowInsets = TvWindowInsets)`.
4. With **tizen-host**: agree the host API (key forwarding, exit, browser AppControl, video-plane ROI) and add
   the TPK packaging job (`tizen package -t tpk`, signing with the Samsung certificate).
