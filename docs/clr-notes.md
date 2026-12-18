# CLR (DotKt) notes from the quay-integration workstream

These are findings from building Quay's shared code with DotKt 0.9.37 in
`.github/workflows/tizen-dotnet.yml`. The context is in [tizen-dotnet.md](tizen-dotnet.md).

- **Common sources outside the project directory** need two items. `DotKtCommon` only tags files for
  `-Xcommon-sources`, and kotc takes every source positionally from `KotlinCompile`, whose default glob is
  `**/*.kt` under the `.ktproj`. Add `<KotlinCompile Remove="@(DotKtCommon)" /><KotlinCompile Include="@(DotKtCommon)" />`.
  The `Remove` avoids duplicates when a common directory also sits under the project.
- **MSBuild pitfall:** `Include="$(Dir)%(Module.Identity)/…"` in a static `ItemGroup` does not batch; it matches
  nothing. Spell the globs out. CI run 2 compiled no Quay sources because of this.
- **Without kotlinx.serialization on the classpath**, `@Serializable` resolves to an `internal` `Serializable`
  interface visible from DotKt's stdlib. The errors are "cannot access 'interface Serializable': it is internal in
  file" and "illegal annotation class 'Serializable'", not "unresolved reference", which is misleading but
  harmless once the port is referenced.
- **Resolves in the 0.9.37 stdlib** (no errors over Quay's code): `kotlin.time.{Instant, Clock, Duration,
  TimeSource}`, `kotlin.uuid.Uuid`, `kotlin.concurrent.Volatile`, `kotlin.jvm.JvmInline`, `KClass.simpleName`.
- **Not in the stdlib:** `kotlinx.io` (`SystemFileSystem`, `Path`). It needs a port, which ktor needs anyway.
- **The stock compiler plugins load in kotc 2.4.21:** Compose and kotlinx-serialization, used as
  `kotlin-*-compiler-plugin-embeddable-2.4.21.jar` through `DotKtCompilerPlugin`.
- **`dll2klib`** projects all 169 BCL reference assemblies of net10.0 in about 3 s on a GitHub runner.
- **The DotKt feed's flat container** is `https://dotkt.utatane.dev/nuget/flat/<id>/index.json`.
