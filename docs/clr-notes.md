# CLR (DotKt) notes from the quay-integration workstream

These are findings from building Quay's shared code with DotKt in `.github/workflows/tizen-dotnet.yml`. The context is in
[tizen-dotnet.md](tizen-dotnet.md), which also lists the
[DotKt bugs Quay's shared code runs into](tizen-dotnet.md#dotkt-bugs-that-quays-code-runs-into).

## DotKt 0.9.41 (the data layer in `client/app/tizen/clrLib`)

- **`try { return block() } finally { … }` in an inline function** goes wrong when the function is inlined into a suspend
  lambda: the value is cast to the return type of the named function around the lambda, and an `InvalidCastException`
  follows at run time. `val result = try { block() } finally { … }; return result` works. `clrLib/Sqlite` does that.
- **"Unconsumed lowering fact on BirCallInstance"** stopped the build in `LocalPowerSyncDatabase.getOptional`, where a
  suspend lambda returned a mapper's type parameter. Going through `Any` avoids it. A smaller example did not reproduce it.
- **`synchronized` does not exist.** `clrLib/Sqlite/Lock.kt` uses .NET's `Monitor`.
- **An executable is marked as a library** in its PE header. `dotnet` runs it, but NativeAOT stops with "No entrypoint
  module". `clrLib/tests/Aot` is a C# program that calls the Kotlin `main`.
- **`ByteArray` is `sbyte[]`.** Pass `toUByteArray()` where .NET wants `byte[]`.
- **Compile-time warnings about reflection:** `DOTKTSTAR001` (star projections) and `DOTKTENUM001` (generic enum
  operations) mark code that NativeAOT can break by trimming.
- **NativeAOT needs .NET 11 and rooted assemblies.** The ahead-of-time compiler of .NET 10.0.x crashes on `DotKtX.Coroutines`.
  Without rooting, `runBlocking` waits forever, because a helper that DotKt reaches through reflection is missing.
  - The compiler still warns that `Query.execute` in SQLDelight "will always throw" (invalid metadata). The tests, which run
    many queries, never reach that method.
- **x64 with a JIT: "Could not load TypeSpec from assembly …"** (`TypeLoadException`) when calling a generic interface method
  that has function-typed parameters and more arguments than x64 passes in registers (six, counting `this` and one for
  the type argument). SQLDelight's `SqlDriver.executeQuery` is one.
  - DotKt marks function types with a custom modifier made of a generic type (`modopt` with a TypeSpec). .NET seems
    to fail on it in the stub it generates for such a call.
  - Removing those modifiers from a small example's own methods fixes it. The same call without function types, with one
    argument less, or not generic works.
  - arm64 has eight registers, and NativeAOT makes no such stub; both work.
- **A function value passed as a `fun interface`** (`flow.collect(keeper::update)`, or a function-typed variable, suspending or
  not) stops the build with "SAM conversion has no projected CLR delegate target or operand" when the interface is in
  another assembly. In the same assembly it throws `InvalidCastException` at run time. A lambda works:
  `flow.collect { keeper.update(it) }`.
- **`a.map { … }.containsAll(b.map { … })`** stops the build: ilemit says "unscoped CIR type 'System.Type' names no TypeDef". With
  the argument in a `val` first it works.
- **`map?.get(key)` where the value is a number or Boolean** gives garbage, or `InvalidProgramException`; so does every `?.` call that
  returns a nullable number or Boolean from generic code. Inside `withLock`, NativeAOT's compiler crashes on it ("Code
  generation failed"). `if (map == null) null else map.get(key)` works. `val size: Long? = map?.get(key)` does not: it can give 0.
  With a parameter or local `val` before the `?.`, only `==` and `!=` on the result are right; with anything else there, only
  the result of an inlined lambda is wrong.
- **An expression that can leave the loop** (`?: return`, `?: continue`, `?: throw`, `!!`, `require(…)`, `if (c) return else x`) in
  a `for` over a range or array, or in `repeat`, in a suspend function that suspends somewhere, but not in that loop: it runs once,
  before the loop, even if the loop never runs. If it uses the loop variable, the build stops ("Sequence contains no matching
  element", "load unknown var"). A separate statement `if (x == null) return` is right, except in an inlined lambda such as
  `repeat`'s. `while`, `for` over a list and a loop that suspends itself are right too. `check-il.py` doesn't see it; Quay had none
  on 2026-12-22.
- **"cannot bind exact foreign star member `kotlin.collections.List.startReplaceGroup`"** and the like in a large project: `bir2cir`
  remembers the types of local variables by generated name (`dotkt$local541`) for the whole compilation, but those names repeat from
  file to file (`_dependentLocalTypes` in `ForeignStarProjectionBinding`). A variable then gets the type of another file's, so any
  source change can cause the error or make it go away. Clearing the names after each file fixes it. To build with a patched
  compiler: `-p:DotKtBir2Cir=…/bir2cir.dll`.
- **`f.takeIf { … }` on a function value** throws `InvalidCastException`, whatever its type. `if (…) f else null` works.
- **`level!!` on a nullable enum:** `level!!.ordinal` is always 1, and `<`, `>` and `compareTo` are wrong. `level?.ordinal`, smart
  casts, `level!!.name` and `when (level!!)` are right.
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
