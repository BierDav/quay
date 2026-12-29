package quay.lint

import dev.detekt.api.Config
import dev.detekt.test.lint
import kotlin.test.Test
import kotlin.test.assertEquals

class UntranslatedTextTest {
    @Test
    fun `UI copy and accessibility labels go through the catalog`() {
        val findings = UntranslatedText(Config.empty).lint(
            """
            @Composable fun screen() {
                Text(
                    text = if (ready) "Play" else "Loading…"
                )
                Icon(icon, contentDescription = "Back")
                Modifier.semantics { contentDescription = "Playing on ${'$'}device" }
                Text(stringResource(Res.string.play))
                val label = "Next episode"
                ChoiceChip(label = "Off")
                TitleAction("Resume", null, null)
                PlayerElsewhere({ "Playing on AirPlay" }, icon)
            }
            """.trimIndent(),
        )
        assertEquals(9, findings.size)
    }

    @Test
    fun `dynamic data, debug labels and telemetry are not UI copy`() {
        val findings = UntranslatedText(Config.empty).lint(
            """
            @Composable fun screen() {
                Text(quayString(Res.string.play), Modifier.testTag("play"))
                Text("${'$'}percent%")
                Text(if (id == "episode") episode else title)
                animateFloatAsState(value, label = "fade")
                // Text("Just a comment")
            }
            fun telemetry() {
                val title = "Playback stalled"
                report(title)
            }
            """.trimIndent(),
        )
        assertEquals(0, findings.size)
    }
}
