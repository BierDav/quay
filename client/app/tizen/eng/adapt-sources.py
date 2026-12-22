#!/usr/bin/env python3
"""Makes the copies of Quay's sources that only the TV build compiles, in artifacts/adapted. What Gradle compiles for the
other apps stays as it is.

1. The generated API client: DotKt prints a Boolean as "True", so parameters of that type are written out as "true" and
   "false". Fails when a Boolean or a floating-point number becomes text another way, so a new API can't bring that back.
2. WORKAROUNDS: shared files DotKt can't compile yet, each with the bug's name. Only for bugs that stop the build. Delete an
   entry once DotKt is fixed; a changed source line fails here instead of being skipped.
"""
import re
import shutil
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
CLIENT = HERE.parent.parent
TARGET = HERE / "artifacts/adapted"

FUN_INTERFACE = "function reference passed as a fun interface: bir2cir \"SAM conversion has no projected CLR delegate\""

# (file, bug, old, new)
WORKAROUNDS = [
    ("core/data/src/commonMain/kotlin/quay/data/download/Hls.kt", "containsAll with a computed argument: ilemit \"unscoped CIR type 'System.Type'\"",
     """            return after.variants.map { it.uri }.containsAll(before.variants.map { it.uri }) &&
                after.renditions.map { it.uri }.containsAll(before.renditions.map { it.uri })
""",
     """            val variants = before.variants.map { it.uri }
            val renditions = before.renditions.map { it.uri }
            return after.variants.map { it.uri }.containsAll(variants) && after.renditions.map { it.uri }.containsAll(renditions)
"""),
    ("core/player/src/commonMain/kotlin/quay/player/PlaybackTelemetry.kt", FUN_INTERFACE,
     ".collect(meter::update)", ".collect { meter.update(it) }"),
    ("ui/shared/src/commonMain/kotlin/quay/ui/shared/restore/UiStateKeeper.kt", FUN_INTERFACE,
     ".collect(keeper::setStack)", ".collect { keeper.setStack(it) }"),
    ("ui/player/src/commonMain/kotlin/quay/ui/player/ConnectPlayerReceiver.kt", FUN_INTERFACE,
     ".collect(connect::report)", ".collect { connect.report(it) }"),
    ("ui/player/src/commonMain/kotlin/quay/ui/player/PlayerRestore.kt", FUN_INTERFACE,
     ".collect(keeper::updatePlayer)", ".collect { keeper.updatePlayer(it) }"),
    ("ui/shared/src/commonMain/kotlin/quay/ui/shared/screens/TitleActions.kt",
     "function reference passed as a suspend function: \"the suspend function value is not a coroutine state machine\" when it runs",
     ".onEach(writer::reconcile)", ".onEach { writer.reconcile(it) }"),
    ("ui/shared/src/commonMain/kotlin/quay/ui/shared/connect/ConnectControls.kt",
     "suspend lambda that ends in a call declared T?: its result is cast to the return type of the function around it when it runs",
     """                runCatching {
                    it.session.database.titlesQueries.selectVideoById(videoId).awaitAsOneOrNull()
                }.getOrNull()
""",
     """                val video: quay.data.db.SelectVideoById? = runCatching {
                    it.session.database.titlesQueries.selectVideoById(videoId).awaitAsOneOrNull()
                }.getOrNull()
                video
"""),
    ("ui/shared/src/commonMain/kotlin/quay/ui/shared/connect/ConnectServer.kt",
     "suspend lambda in the arguments of this(...): bir2cir \"Unconsumed executable lowering node\"",
     """ : this({ block -> platform.withApi(block) })
""",
     """ : this(apiOf(platform))

    private companion object {
        fun apiOf(platform: QuayPlatformBridge): suspend (suspend (QuayApiClient) -> Unit) -> Unit =
            { block -> platform.withApi(block) }
    }
"""),
]


def adapt_client():
    source, target = CLIENT / "core/api/build/generated/openapi/src/commonMain/kotlin", TARGET / "openapi"
    shutil.copytree(source, target)
    function = re.compile(r"^    (?:open )?suspend fun (\w+)\((.*?)\)(?=: )", re.M)
    written, problems = [], []
    for file in sorted((target / "quay/api/generated/apis").glob("*.kt")):
        text = file.read_text()
        starts = list(function.finditer(text))
        for i in reversed(range(len(starts))):
            name, parameters = starts[i].groups()
            begin, end = starts[i].end(), starts[i + 1].start() if i + 1 < len(starts) else len(text)
            body = text[begin:end]
            for parameter, kind in re.findall(r"(\w+): ([^=]*?\b(?:Boolean|Double|Float)\b)", parameters):
                if kind == "kotlin.Boolean":
                    body, count = re.subn(rf'"\${parameter}"', f'(if ({parameter}) "true" else "false")', body)
                    written += [f"{file.stem}.{name}({parameter})"] * count
                if re.search(rf"\$\{{?\s*{parameter}\b|\b{parameter}\??\.toString|{parameter}\?\.apply \{{[^}}]*this\.toString|toMultiValue\({parameter}", body):
                    problems.append(f"{file.stem}.{name}({parameter})")
            text = text[:begin] + body + text[end:]
        file.write_text(text)
    print("Booleans written as true/false:", ", ".join(written) or "none")
    if problems:
        sys.exit("Still become text the .NET way: " + ", ".join(problems))


def apply_workarounds():
    for path, bug, old, new in WORKAROUNDS:
        target = TARGET / "shared" / path
        text = (target if target.exists() else CLIENT / path).read_text()
        if text.count(old) != 1:
            sys.exit(f"{path} no longer has the code the workaround for \"{bug}\" replaces")
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text.replace(old, new))
        print(f"Workaround in {path}: {bug}")


shutil.rmtree(TARGET, ignore_errors=True)
adapt_client()
apply_workarounds()
