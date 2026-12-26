#!/usr/bin/env python3
"""Copies core/data's own tests (src/jvmTest) to artifacts/data-tests for clrLib/tests, with what Java has and .NET doesn't
replaced, and lists them in QuayTests.kt, because DotKt has no test framework. The classes that stand in for Java's and for
kotlin.test, Turbine and kotlinx-coroutines-test are in clrLib/tests/support.

Left out: the tests in DROP.
"""
import re
import shutil
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
SOURCE = HERE.parent.parent / "core/data/src/jvmTest"
TARGET = HERE / "artifacts/data-tests"
# How the names begin. One reads the DAOs' source files, one a database of one's own on this computer.
DROP = ["no query writes to them", "a database of one's own"]

RESOURCE = '''        ZipInputStream(checkNotNull(javaClass.getResourceAsStream("/quay-v0.1.337.zip"))).use { zip ->
            generateSequence { zip.nextEntry }.forEach { Files.copy(zip, dir.resolve(it.name)) }
        }
'''
# .NET's timers may fire up to a millisecond early (docs/clr-notes.md). The stream cache then finds nothing to do and looks again
# after ten seconds, which is as long as its tests wait.
PATIENCE = ("        withTimeout(10_000) {\n            while (!check()) delay(20)\n", "        withTimeout(20_000) {\n            while (!check()) delay(20)\n")
# What a test prints, as .NET catches it.
CONSOLE = [("ByteArrayOutputStream()", "System.IO.StringWriter()"), ("System.setOut(PrintStream(log, true))", "System.Console.SetOut(log)"),
           ("val stdout = System.out", "val stdout = System.Console.Out"), ("System.setOut(stdout)", "System.Console.SetOut(stdout)")]


def without(text, start):
    """[text] without the test whose name begins with [start], from the blank line above it to its closing brace."""
    at = text.index(f"fun `{start}")
    end = text.index("\n    }\n", at) + len("\n    }\n")
    return text[:text.rindex("\n\n", 0, at)] + "\n" + text[end:]


def adapt(text):
    for start in list(DROP):
        if f"fun `{start}" in text:
            text = without(text, start)
            DROP.remove(start)
    text = text.replace(RESOURCE, '        java.nio.file.unzip("quay-v0.1.337.zip", dir)\n')
    # .NET has no @Synchronized.
    text = re.sub(r"    @Synchronized\n(    [^\n]*\bfun [^\n]*) \{\n(.*?)\n    \}\n",
                  lambda m: f"{m[1]} = synchronized(this) {{\n" + re.sub("^        return ", "        ", m[2], flags=re.M) + "\n    }\n",
                  text, flags=re.S)
    text = text.replace("java.util.concurrent.atomic.", "java.util.concurrent.")
    text = text.replace("import java.io.IOException", "import kotlinx.io.IOException")
    text = re.sub(r"^import java\.(?:io\.\w+|util\.zip\.\w+)\n", "", text, flags=re.M)
    for java, clr in CONSOLE:
        text = text.replace(java, clr)
    # Numbers with leading zeros: DotKt's format is .NET's, which knows no "%04d".
    text = re.sub(r'"([^"%\n]*)%0(\d)d([^"\n]*)"\.format\(([^()\n]+)\)',
                  lambda m: f'"{m[1]}${{({m[4]}).toString().padStart({m[2]}, Char(48))}}{m[3]}"', text)
    # DotKt allows no commas in names.
    text = re.sub(r"fun `[^`]*`", lambda m: m.group().replace(",", ""), text)
    imports = ""
    if "synchronized(" in text:
        imports += "import java.util.concurrent.synchronized\n"
    if "Dispatchers.IO" in text:
        imports += "import kotlinx.coroutines.IO\n"
    # Java's is there without an import.
    if "@Volatile" in text and "import kotlin.concurrent.Volatile" not in text:
        imports += "import kotlin.concurrent.Volatile\n"
    text = re.sub(r"^(package [^\n]*\n\n)", lambda m: m.group(1) + imports, text, count=1, flags=re.M)
    left = re.search(r"@Synchronized|javaClass|java\.io\.|System\.(?:out|setOut)|ZipInputStream|@BeforeTest|@Ignore|\.format\(", text)
    if left:
        sys.exit(f"adapt-tests.py has nothing for {left.group()}")
    return text


shutil.rmtree(TARGET, ignore_errors=True)
TARGET.mkdir(parents=True)
tests = []
for file in sorted((SOURCE / "kotlin/quay/data").rglob("*.kt")):
    name = file.relative_to(SOURCE / "kotlin/quay/data")
    text = file.read_text()
    if file.stem == "StreamCacheTest":
        if PATIENCE[0] not in text:
            sys.exit("StreamCacheTest waits differently now")
        text = text.replace(*PATIENCE)
    text = adapt(text)
    (TARGET / "_".join(name.parts)).write_text(text)
    package = re.search(r"^package (.+)", text, re.M).group(1)
    found = re.findall(r"^    @Test\n    fun (`[^`]+`|\w+)\(\)", text, re.M)
    if len(found) != len(re.findall(r"@Test\b", text)):
        sys.exit(f"adapt-tests.py doesn't find every test in {name}")
    after = re.search(r"^    @AfterTest\n    fun (\w+)\(\)", text, re.M)
    if bool(after) != ("@AfterTest" in text):
        sys.exit(f"adapt-tests.py doesn't find what runs after the tests in {name}")
    tests += [(f"{package}.{file.stem}", test, after and after[1]) for test in found]
if DROP:
    sys.exit("No longer there: " + ", ".join(DROP))
for resource in (SOURCE / "resources").iterdir():
    shutil.copy(resource, TARGET)
lines = "".join(
    f'    quayTest("{owner.split(".")[-1]}: {test.strip("`")}") {{ '
    + (f"{owner}().run {{ try {{ {test}() }} finally {{ {after}() }} }} }}\n" if after else f"{owner}().{test}() }}\n")
    for owner, test, after in tests)
(TARGET / "QuayTests.kt").write_text(f"/** Written by eng/adapt-tests.py. */\ninternal fun quayTests() {{\n{lines}}}\n")
print(f"{len(tests)} of core/data's tests")
