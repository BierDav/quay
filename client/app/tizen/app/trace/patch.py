#!/usr/bin/env python3
"""Puts FrameTrace and the switches of TvExperiment into this checkout, for a library that measures itself. After eng/fetch-ports.py
--tizen-host and before eng/generate-sources.sh. Never commit what it changes. Fails when a place isn't there as expected."""
import shutil
from pathlib import Path

HERE = Path(__file__).resolve().parent
TIZEN = HERE.parent.parent
SHARED = TIZEN.parent.parent / "ui/shared/src/commonMain/kotlin/quay/ui/shared"
KOTLIN = TIZEN / "artifacts/tizen-host/kotlin"


def patch(path, *changes):
    text = path.read_text()
    for old, new in changes:
        if text.count(old) != 1:
            raise SystemExit(f"{path.name}: {text.count(old)} times: {old!r}")
        text = text.replace(old, new)
    path.write_text(text)


shutil.copy(HERE / "FrameTrace.kt", TIZEN / "app/scene")
shutil.copy(HERE / "TraceExports.cs", TIZEN / "app/library")
shutil.copy(HERE / "TvExperiment.kt", SHARED / "tv")
patch(KOTLIN / "ComposeScene/ComposeContent.kt",
      ("import kotlinx.coroutines.Runnable\n", "import kotlinx.coroutines.Runnable\nimport quay.tizen.scene.FrameTrace\n"),
      ("        if (!work.run() && !invalid && !redraw) return false\n",
       "        val ran = work.run()\n        FrameTrace.mark(FrameTrace.WORK)\n        FrameTrace.asked(ran, invalid, redraw)\n"
       "        if (!ran && !invalid && !redraw) return false\n"),
      ("        host.frame(timeNanos)\n", "        host.frame(timeNanos)\n        FrameTrace.mark(FrameTrace.FRAME)\n"),
      ("        host.scene.draw(canvas.asComposeCanvas())\n",
       "        host.scene.draw(canvas.asComposeCanvas())\n        FrameTrace.mark(FrameTrace.DRAW)\n"),
      ("            block()\n            block = next() ?: return true\n",
       "            block()\n            FrameTrace.block()\n            block = next() ?: return true\n"))
patch(KOTLIN / "SkiaScene/SkiaTvScene.kt",
      ("import tvscene.TvScene\n", "import tvscene.TvScene\nimport quay.tizen.scene.FrameTrace\n"),
      ("        NativeReleaseQueue.drain()\n        // The host draws", "        FrameTrace.begin()\n        NativeReleaseQueue.drain()\n        // The host draws"),
      ("        val drawn = content.draw(surface.canvas, timeNanos)\n        if (drawn) context.flushAndSubmit(surface, false)\n",
       "        FrameTrace.mark(FrameTrace.SETUP)\n        val drawn = content.draw(surface.canvas, timeNanos)\n        if (drawn) {\n"
       "            context.flush(surface)\n            FrameTrace.mark(FrameTrace.FLUSH)\n"
       "            context.submit(FrameTrace.waitsForGpu)\n            FrameTrace.mark(FrameTrace.SUBMIT)\n        }\n        FrameTrace.end(drawn)\n"))
patch(KOTLIN / "ComposeScene/RowPreparation.kt",
      ("import androidx.compose.ui.platform.PlatformPrefetchScheduler\n",
       "import androidx.compose.ui.platform.PlatformPrefetchScheduler\nimport quay.tizen.scene.FrameTrace\nimport quay.ui.shared.tv.TvExperiment\n"),
      ("PlatformPrefetchRequest) = urgent.addLast(request)\n",
       "PlatformPrefetchRequest) {\n        if (!TvExperiment.has(TvExperiment.NOT_PREPARED)) urgent.addLast(request)\n    }\n"),
      ("PlatformPrefetchRequest) = others.addLast(request)\n",
       "PlatformPrefetchRequest) {\n        if (!TvExperiment.has(TvExperiment.NOT_PREPARED)) others.addLast(request)\n    }\n"),
      ("        work(urgent)\n", "        val before = finished\n        work(urgent)\n"),
      ("        runs++\n", "        if (end - start > 100_000L) FrameTrace.prefetched(start, finished - before, urgent.size + others.size)\n        runs++\n"))
patch(TIZEN / "app/scene/QuayScene.kt",
      ("    override fun key(event: SceneKey): Boolean {\n",
       "    override fun key(event: SceneKey): Boolean {\n        val start = System.Diagnostics.Stopwatch.GetTimestamp()\n"
       "        return use(event).also { FrameTrace.key(event.key, event.action, start) }\n    }\n\n"
       "    private fun use(event: SceneKey): Boolean {\n"))
# So that one library measures both kinds of pages, whatever it was built with: from the environment, as the test port sets it.
patch(TIZEN / "clrMain/kotlin/quay/tizen/QuayTizenApp.kt",
      ("    androidTvScreens: Boolean = ANDROID_TV_SCREENS,\n",
       "    androidTvScreens: Boolean = System.Environment.GetEnvironmentVariable(\"QuayTvScreens\")?.let { it == \"android\" } ?: ANDROID_TV_SCREENS,\n"))
patch(TIZEN / "app/library/RecordedScene.cs",
      ("        var on = recording.isOn();\n", "        var on = recording.isOn() && FrameTraceKt.traceTakesPictures();\n"),
      ("        try { Record(drew, framebuffer, width, height); }\n",
       "        try { Record(drew, framebuffer, width, height); if (drew) FrameTraceKt.tracePictureDone(); }\n"),
      ("using quay.tizen.telemetry;\n", "using quay.tizen.scene;\nusing quay.tizen.telemetry;\n"))
patch(SHARED / "tv/TvFocusRing.kt",
      ("            if (host.ownFocus == 0) settle(glide)\n",
       "            if (TvExperiment.has(TvExperiment.NO_RING)) {\n                shown = false\n                wakes.receive()\n                continue\n            }\n"
       "            if (host.ownFocus == 0) settle(glide)\n"),
      ("withFrameNanos { measure() }", "withFrameNanos { TvExperiment.mark(TvExperiment.RING_LOOKED + if (travel?.isActive == true) TvExperiment.RING_MOVED else 0); measure() }"),
      ("            shown && glide -> travel", "            shown && glide && !TvExperiment.has(TvExperiment.RING_JUMPS) -> travel"))
patch(SHARED / "screens/MediaCard.kt",
      ("import quay.ui.shared.tv.TvRingFrame\n", "import quay.ui.shared.tv.TvExperiment\nimport quay.ui.shared.tv.TvRingFrame\n"),
      ("launch { motion.lift.animateTo(after.lifted.toFloat(), spatial) }",
       "launch { if (TvExperiment.has(TvExperiment.CARDS_STAY)) motion.lift.snapTo(0f) else motion.lift.animateTo(after.lifted.toFloat(), spatial) }"))
patch(SHARED / "screens/HomeHero.kt",
      ("        targetValue = if (animateMotion) 1.05f else 1.0f,\n",
       "        targetValue = if (animateMotion && !quay.ui.shared.tv.TvExperiment.has(quay.ui.shared.tv.TvExperiment.HERO_STAYS)) 1.05f else 1.0f,\n"))
print("The library measures itself now. Don't commit these changes.")
