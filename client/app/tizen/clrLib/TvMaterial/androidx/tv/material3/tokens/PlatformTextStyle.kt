package androidx.tv.material3.tokens

import androidx.compose.ui.text.PlatformTextStyle

/** Only Android can pad a font. Everywhere else a text has no such padding, which is what TypographyTokens asks for. */
@Suppress("UnusedParameter")
internal fun PlatformTextStyle(includeFontPadding: Boolean): PlatformTextStyle = PlatformTextStyle(null, null)
