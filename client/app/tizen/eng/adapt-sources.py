#!/usr/bin/env python3
"""Makes the copies of Quay's sources that only the TV build compiles, in artifacts/adapted. What Gradle compiles for the
other apps stays as it is.

1. The generated API client: DotKt prints a Boolean as "True", so parameters of that type are written out as "true" and
   "false". Fails when a Boolean or a floating-point number becomes text another way, so a new API can't bring that back.
2. WORKAROUNDS: shared files DotKt can't compile yet, each with the bug's name, and one that ends the app on every platform.
   Only for bugs that stop the build or the app. Delete an entry once its bug is fixed; a changed source line fails here instead of being skipped.
3. TEXTS: what Android TV's screens say, or do with text, that isn't right on a Samsung TV.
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
    ("core/data/src/nonWebMain/kotlin/quay/data/sync/QuayConnectionFactory.nonWeb.kt",
     "suspend override with a type parameter of its own that drops a generic result: bir2cir \"Unconsumed executable lowering node\" (tmyt/dotkt#2678)",
     """        action: suspend (writer: SQLiteConnectionLease, readers: List<SQLiteConnectionLease>) -> R,
    ) {
        write { action(it, emptyList()) }
    }
""",
     """        action: suspend (writer: SQLiteConnectionLease, readers: List<SQLiteConnectionLease>) -> R,
    ) {
        withWriter(action)
    }

    private suspend fun withWriter(action: suspend (SQLiteConnectionLease, List<SQLiteConnectionLease>) -> Any?) {
        write { action(it, emptyList()) }
    }
"""),
    ("core/player/src/commonMain/kotlin/quay/player/PlaybackTelemetry.kt", FUN_INTERFACE,
     ".collect(meter::update)", ".collect { meter.update(it) }"),
    ("ui/shared/src/commonMain/kotlin/quay/ui/shared/restore/UiStateKeeper.kt", FUN_INTERFACE,
     ".collect(keeper::setStack)", ".collect { keeper.setStack(it) }"),
    ("ui/tv/src/main/kotlin/quay/ui/tv/TvNavigation.kt", FUN_INTERFACE,
     ".collect(keeper::setStack)", ".collect { keeper.setStack(it) }"),
    ("ui/player/src/commonMain/kotlin/quay/ui/player/ConnectPlayerReceiver.kt", FUN_INTERFACE,
     ".collect(connect::report)", ".collect { connect.report(it) }"),
    ("ui/player/src/commonMain/kotlin/quay/ui/player/PlayerRestore.kt", FUN_INTERFACE,
     ".collect(keeper::updatePlayer)", ".collect { keeper.updatePlayer(it) }"),
    ("ui/shared/src/commonMain/kotlin/quay/ui/shared/screens/TitleActions.kt",
     "function reference passed as a suspend function: \"the suspend function value is not a coroutine state machine\" when it runs",
     ".onEach(writer::reconcile)", ".onEach { writer.reconcile(it) }"),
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

# (file, why, old, new)
TEXTS = [
    ("ui/tv/src/main/kotlin/quay/ui/tv/TvSignIn.kt", "without an address no page can open yet, and then a code shows",
     """                    "Sign in with your Quay account. The server's sign-in page opens here; " +
                        "use the remote to fill it in.",
""",
     """                    "Sign in with your Quay account. Enter your server's address; " +
                        "this screen then shows a code to approve on your phone or computer.",
"""),
    ("ui/tv/src/main/kotlin/quay/ui/tv/TvSignIn.kt", "the TV's keyboard types at the cursor, which would be before \"https://\"",
     """    BasicTextField(
        value = value,
        onValueChange = onValueChange,
""",
     """    fun atEnd(text: String) =
        androidx.compose.ui.text.input.TextFieldValue(text, androidx.compose.ui.text.TextRange(text.length))
    var typed by remember { mutableStateOf(atEnd(value)) }
    BasicTextField(
        value = typed.takeIf { it.text == value } ?: atEnd(value),
        onValueChange = { new ->
            typed = new
            if (new.text != value) onValueChange(new.text)
        },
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
            for parameter, kind in (p.split(" = ")[0].split(": ", 1) for p in re.split(r", (?=\w+: )", parameters) if p):
                if not re.search(r"\b(?:Boolean|Double|Float)\b", kind):
                    continue
                if kind.rstrip("?") == "kotlin.Boolean":
                    body, count = re.subn(rf'"\${parameter}"', f'(if ({parameter}) "true" else "false")', body)
                    written += [f"{file.stem}.{name}({parameter})"] * count
                if re.search(rf"\$\{{?\s*{parameter}\b|\b{parameter}\??\.toString|{parameter}\?\.apply \{{[^}}]*this\.toString|toMultiValue\({parameter}", body):
                    problems.append(f"{file.stem}.{name}({parameter})")
            text = text[:begin] + body + text[end:]
        file.write_text(text)
    print("Booleans written as true/false:", ", ".join(written) or "none")
    if problems:
        sys.exit("Still become text the .NET way: " + ", ".join(problems))


def apply(what, replacements):
    for path, why, old, new in replacements:
        target = TARGET / "shared" / path
        text = (target if target.exists() else CLIENT / path).read_text()
        if text.count(old) != 1:
            sys.exit(f"{path} no longer has what is replaced because of \"{why}\"")
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text.replace(old, new))
        print(f"{what} in {path}: {why}")


shutil.rmtree(TARGET, ignore_errors=True)
adapt_client()
apply("Workaround", WORKAROUNDS)
apply("Text", TEXTS)
