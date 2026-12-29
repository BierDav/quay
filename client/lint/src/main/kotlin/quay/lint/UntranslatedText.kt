package quay.lint

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.RuleSet
import dev.detekt.api.RuleSetId
import dev.detekt.api.RuleSetProvider
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtLiteralStringTemplateEntry
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtWhenCondition
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.parents

class QuayRules : RuleSetProvider {
    override val ruleSetId = RuleSetId("Quay")

    override fun instance() = RuleSet(ruleSetId, listOf(::UntranslatedText))
}

class UntranslatedText(config: Config) : Rule(
    config,
    "Put UI text in core/ui's strings.xml and use quayString(Res.string.key) for Schmäh.",
) {
    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        if (expression.calleeExpression?.text !in directLookups) return
        val function = expression.getStrictParentOfType<KtNamedFunction>()
        if (function?.name != "quayString" || expression.containingKtFile.packageFqName.asString() != "quay.ui.i18n") {
            report(Finding(Entity.from(expression), description))
        }
    }

    override fun visitStringTemplateExpression(expression: KtStringTemplateExpression) {
        super.visitStringTemplateExpression(expression)
        // A time, a percentage, punctuation or a template containing only dynamic data needs no translation.
        if (expression.entries.none { it is KtLiteralStringTemplateEntry && it.text.any(Char::isLetter) }) return
        if (expression.text in placeholdersAndBrand) return

        // Look through conditionals and concatenation, but stop at the nearest argument. In Text(...,
        // modifier = Modifier.testTag("tag")), for example, the tag belongs to testTag, not Text.
        val target = expression.parents.firstOrNull {
            it is KtValueArgument || it is KtProperty || it is KtWhenCondition ||
                (it is KtBinaryExpression && it.operationReference.text !in setOf("+", "?:"))
        }
        val visible = when (target) {
            is KtValueArgument -> {
                val call = (target.parent.parent as? KtCallExpression)?.calleeExpression?.text ?: return
                val name = target.getArgumentName()?.asName?.asString()
                when (name) {
                    null -> call in textCalls
                    "label" -> !call.startsWith("animate") && call !in animationCalls
                    else -> name in textNames
                }
            }
            is KtBinaryExpression -> target.operationReference.text == "=" && target.left?.text in textNames
            is KtProperty -> target.isLocal && target.name in textNames &&
                target.getStrictParentOfType<KtNamedFunction>()?.annotationEntries?.any {
                    it.shortName?.asString() == "Composable"
                } == true
            else -> false
        }
        if (visible) report(Finding(Entity.from(expression), description))
    }

    private val directLookups = setOf("stringResource", "pluralStringResource")
    private val placeholdersAndBrand = setOf("\"https://\"", "\"XXXX-XXXX\"", "\"Quay\"")
    private val animationCalls = setOf("Crossfade", "AnimatedContent", "updateTransition", "rememberInfiniteTransition")
    private val textNames = setOf(
        "text", "title", "subtitle", "label", "message", "description", "placeholder",
        "contentDescription", "stateDescription", "onClickLabel",
    )
    private val textCalls = setOf(
        "Text", "BasicText", "Icon", "Image", "CustomAccessibilityAction", "onClick", "showSnackbar",
        "TvShelf", "TvRowMessage", "TitleAction", "PlayerElsewhere", "PlayerIconButton", "OptionGroup",
        "ChoiceChip", "ProfileOption",
        "LabelChip", "CueLabel", "ThumbnailLabel", "SkipToolAction", "TimeStepper", "StepperPart",
    )
}
