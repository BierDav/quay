# CLR (DotKt) notes from the quay-integration workstream

These are findings from building Quay's shared code with DotKt in `.github/workflows/tizen-dotnet.yml`. The context is in
[tizen-dotnet.md](tizen-dotnet.md), which also lists the
[DotKt bugs Quay's shared code runs into](tizen-dotnet.md#dotkt-bugs-that-quays-code-runs-into).

## DotKt 0.9.42-bierdav.6 (patched; all of Quay)

What it still gets wrong in Quay, with the places, is in [tizen-dotnet.md](tizen-dotnet.md#dotkt-bugs-that-quays-code-runs-into).
Besides that:

- **Run it to know that it works.** A wrong cast, a suspend function reference and `substring(n)` as a `CharSequence` are valid IL, so
  neither the compiler nor ILVerify notices them. A startup hook that prints every `FirstChanceException` with its stack finds the
  place: what a coroutine reports later has lost it.
- **An exception in a page's effect ends the whole UI.** Afterwards the last picture stays and no key does anything, which looks like
  lost focus. kotlinx.coroutines only prints it. The composition's job tells the app about it (`ReportFailure` in `TizenFailure.kt`), and
  `GuardedContent.kt` in `app/scene` then shows a page to open Quay again or leave.
  A page that still asks its profile's closed database does not get that far: core/data's `ClosableSqlDriver` cancels the query.
- **`delay` may end up to a millisecond early.** .NET's timers do: 3% of 12,000 with 300 ms, on Linux and macOS, by at most 0.92 ms. Java's never do.
  So code that notes "again at now + 5 s", waits five seconds and then compares with the clock can find that it isn't time yet. In Quay only the
  stream cache does, which no TV has: it then fetches a segment that had failed ten seconds later than it would.
- **`"%04d".format(n)` compiles and leaves the text as it is,** because it calls .NET's `String.Format`. Common code can't call it.
- **`ImageLoader.newBuilder().components { … }` replaces the components,** as in Coil itself. To add one: `components(loader.components.newBuilder()…)`.
- **A second `NuGet.config` in a subfolder hides the feeds of the first** if it starts with `<clear />`.

## DotKt 0.9.41 (the data layer in `client/app/tizen/clrLib`)

- **`try { return block() } finally { … }` in an inline function** goes wrong when the function is inlined into a suspend
  lambda: the value is cast to the return type of the named function around the lambda, and an `InvalidCastException`
  follows at run time. `val result = try { block() } finally { … }; return result` works.
- **"Unconsumed lowering fact on BirCallInstance"** stops the build where a suspend call has `T?` or `List<T>` as its type argument
  and `T` is a type parameter of the function around it. Going through `Any` avoids it (`clrLib/PowerSync/powersync.patch`).
- **`synchronized` does not exist.** .NET's `Monitor` takes its place.
- **An executable is marked as a library** in its PE header. `dotnet` runs it, but NativeAOT stops with "No entrypoint
  module". `clrLib/tests/Aot` is a C# program that calls the Kotlin `main`.
- **`ByteArray` is `sbyte[]`.** Pass `toUByteArray()` where .NET wants `byte[]`.
- **Compile-time warnings about reflection:** `DOTKTSTAR001` (star projections) and `DOTKTENUM001` (generic enum
  operations) mark code that NativeAOT can break by trimming.
- **NativeAOT needs .NET 11 and rooted assemblies.** The ahead-of-time compiler of .NET 10.0.x crashes on `DotKtX.Coroutines`.
  Without rooting, `runBlocking` waits forever, because a helper that DotKt reaches through reflection is missing.
- **x64 with a JIT: "Could not load TypeSpec from assembly …"** (`TypeLoadException`) when calling a generic interface method
  that has function-typed parameters and more arguments than x64 passes in registers (six, counting `this` and one for
  the type argument). SQLDelight's `SqlDriver.executeQuery` was one; nothing that Quay uses now is.
  - DotKt marks function types with a custom modifier made of a generic type (`modopt` with a TypeSpec). .NET seems
    to fail on it in the stub it generates for such a call.
  - Removing those modifiers from a small example's own methods fixes it. The same call without function types, with one
    argument less, or not generic works.
  - arm64 has eight registers, and NativeAOT makes no such stub; both work.
- **`map == otherMap` in a NativeAOT program** ends it with SIGTRAP when ilc 11.0.0 compiled it. That is a .NET bug
  (dotnet/runtime#136073), fixed in 11.0.1; `eng/NativeAot.targets` asks for that version. Lists and sets were never affected.
- **To find invalid code without running it,** use `eng/check-il.py` (ILVerify). A test only finds what it calls, and NativeAOT's
  compiler stops at the first crash.
- **.NET arrays and spans:** `stream.Write(bytes)` doesn't take a `UByteArray`; `stream.Write(bytes, 0, bytes.size)` does.
- **Common code can't see what `clrMain` declares.** A stand-in for a missing library has to be compiled as `DotKtCommon` too.
- **.NET exceptions have `.Message`.** `.message` on a `System.IO.IOException` crashes bir2cir ("carries no selected native method").
- **SQLitePCLRaw's `linux-arm` library is hard-float.** Tizen needs `linux-armel`, which the same package has.

## DotKt 0.9.37 (the first scaffold)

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
- **The stock compiler plugins load in kotc 2.4.21:** Compose and kotlinx-serialization, used as
  `kotlin-*-compiler-plugin-embeddable-2.4.21.jar` through `DotKtCompilerPlugin`. Packages bring them along now.
- **`dll2klib`** projects all 169 BCL reference assemblies of net10.0 in about 3 s on a GitHub runner.
- **The DotKt feed's flat container** is `https://dotkt.utatane.dev/nuget/flat/<id>/index.json`.
