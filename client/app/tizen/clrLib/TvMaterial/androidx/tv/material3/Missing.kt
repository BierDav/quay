package androidx.tv.material3

import androidx.compose.ui.unit.dp

/*
 * What Google's files name and isn't here: the colours that ColorScheme keeps for components Quay's screens don't use, the size of an
 * icon without one of its own, and Java's annotation.
 */

internal object IconButtonDefaults {
    val MediumIconSize = 20.dp
}

internal class CheckboxColors

internal class RadioButtonColors

internal class SwitchColors

@Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.PROPERTY_GETTER)
@Retention(AnnotationRetention.SOURCE)
internal annotation class SuppressWarnings(vararg val value: String)
