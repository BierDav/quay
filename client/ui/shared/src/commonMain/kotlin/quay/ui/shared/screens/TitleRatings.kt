package quay.ui.shared.screens

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.duration_hours
import quay.ui.resources.duration_hours_minutes
import quay.ui.resources.title_age_rating
import quay.ui.resources.title_minutes

internal const val AGE_RATING_TAG = "age-rating"

/** What the age badge shows: the minimum age ("12+"), or the rating's own label when it names no age ("PG"). */
fun ageRatingText(minimumAge: Int?, label: String?): String? =
    minimumAge?.let { "$it+" } ?: label?.trim()?.takeIf { it.isNotEmpty() }

/** A small outlined age badge, such as "12+": the outline in [outlineColor], the text in [textColor]. */
@Composable
internal fun AgeRatingBadge(
    text: String,
    outlineColor: Color,
    textColor: Color,
    modifier: Modifier = Modifier,
    textStyle: TextStyle = MaterialTheme.typography.labelMedium,
) {
    val description = quayString(Res.string.title_age_rating, text)
    Text(
        text = text,
        style = textStyle.copy(fontWeight = FontWeight.SemiBold),
        color = textColor,
        maxLines = 1,
        modifier = modifier
            .testTag(AGE_RATING_TAG)
            .semantics { contentDescription = description }
            .border(1.dp, outlineColor, RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

/**
 * A title's ratings line: its Rotten Tomatoes score and age badge, then [details] such as "2024 · 2 h 14 min" in
 * [secondaryColor]. Draws nothing when there is none of them.
 */
@Composable
fun TitleRatingsRow(
    rottenTomatoes: Int?,
    ageRating: String?,
    details: String,
    textColor: Color,
    secondaryColor: Color,
    modifier: Modifier = Modifier,
    arrangement: Arrangement.Horizontal = Arrangement.spacedBy(10.dp),
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    ageStyle: TextStyle = MaterialTheme.typography.labelMedium,
) {
    if (rottenTomatoes == null && ageRating == null && details.isBlank()) return
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = arrangement) {
        rottenTomatoes?.let { RottenTomatoesBadge(score = it, textStyle = textStyle, textColor = textColor) }
        ageRating?.let {
            AgeRatingBadge(it, outlineColor = secondaryColor, textColor = textColor, textStyle = ageStyle)
        }
        if (details.isNotBlank()) {
            Text(
                text = details,
                style = textStyle,
                color = secondaryColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}

/** [minutes] as "2 h 14 min", "2 h" or "48 min". */
@Composable
internal fun formatDuration(minutes: Int): String {
    val hours = minutes / 60
    val rest = minutes % 60
    return when {
        hours == 0 -> quayString(Res.string.title_minutes, rest)
        rest == 0 -> quayString(Res.string.duration_hours, hours)
        else -> quayString(Res.string.duration_hours_minutes, hours, rest)
    }
}
