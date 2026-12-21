package quay.ui.shared.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import quay.data.model.ProcessingStage
import quay.data.model.VideoProcessing
import quay.data.model.VideoState
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.processing
import quay.ui.resources.processing_failed
import quay.ui.resources.processing_failed_body
import quay.ui.resources.processing_queued
import quay.ui.resources.processing_stage_analyzing
import quay.ui.resources.processing_stage_encoding
import quay.ui.resources.processing_stage_packaging
import quay.ui.resources.processing_stage_probing
import quay.ui.resources.processing_stage_publishing
import quay.ui.resources.processing_uploading
import quay.ui.resources.title_unavailable

internal const val PROCESSING_TAG = "video-processing"

/** What a video on its way says about itself: a headline ("Processing") and, when known, how far ("Encoding 61%"). */
data class ProcessingText(val headline: String, val detail: String?) {
    /** Both on one line, as on an episode card: "Processing · Encoding 61%". */
    val line: String get() = listOfNotNull(headline, detail).joinToString(" · ")
}

/** "Uploading · 43%", "Waiting to process", "Processing · Encoding 61%" or "Processing failed". */
@Composable
fun processingText(processing: VideoProcessing): ProcessingText {
    val percent = processing.progress?.let { "${(it * 100).toInt()}%" }
    return when (processing.state) {
        VideoState.UPLOADING -> ProcessingText(
            quayString(Res.string.processing_uploading),
            listOfNotNull(percent, processing.stage?.let { stageName(it) }).joinToString(" · ").ifEmpty { null },
        )

        VideoState.QUEUED -> ProcessingText(quayString(Res.string.processing_queued), null)

        VideoState.FAILED -> ProcessingText(quayString(Res.string.processing_failed), null)

        else -> ProcessingText(
            quayString(Res.string.processing),
            listOfNotNull(processing.stage?.let { stageName(it) }, percent).joinToString(" ").ifEmpty { null },
        )
    }
}

@Composable
private fun stageName(stage: ProcessingStage): String? = when (stage) {
    ProcessingStage.PROBING -> quayString(Res.string.processing_stage_probing)
    ProcessingStage.PACKAGING -> quayString(Res.string.processing_stage_packaging)
    ProcessingStage.ENCODING -> quayString(Res.string.processing_stage_encoding)
    ProcessingStage.ANALYZING -> quayString(Res.string.processing_stage_analyzing)
    ProcessingStage.PUBLISHING -> quayString(Res.string.processing_stage_publishing)
    ProcessingStage.UNKNOWN -> null
}

private fun VideoProcessing.icon(): ImageVector = when (state) {
    VideoState.UPLOADING -> Icons.Rounded.CloudUpload
    VideoState.QUEUED -> Icons.Rounded.HourglassTop
    VideoState.FAILED -> Icons.Rounded.ErrorOutline
    else -> Icons.Rounded.Movie
}

/** [VideoProcessing.progress], easing from one live update to the next instead of jumping. */
@Composable
private fun animatedProgress(processing: VideoProcessing): Float? {
    val target = processing.progress ?: return null
    val progress by animateFloatAsState(target, MaterialTheme.motionScheme.slowEffectsSpec(), label = "processing")
    return progress
}

private fun episodeBadgeIcon(processing: VideoProcessing?, release: String?): ImageVector = when {
    processing != null -> processing.icon()
    release != null -> Icons.Rounded.CalendarMonth
    else -> Icons.Rounded.VideocamOff
}

/** Live processing takes precedence over the release date or the unavailable label. */
@Composable
internal fun EpisodeStatusBadge(
    processing: VideoProcessing?,
    available: Boolean,
    airDate: String?,
    modifier: Modifier = Modifier,
) {
    if (available && processing == null) return
    val release = if (processing == null) episodeReleaseLabel(airDate, available) else null
    EpisodeBadgeContent(processing, release, modifier)
}

@Composable
private fun EpisodeBadgeContent(processing: VideoProcessing?, release: String?, modifier: Modifier = Modifier) {
    val failed = processing?.state == VideoState.FAILED
    val statusModifier = if (processing == null) {
        modifier.semantics(mergeDescendants = true) {}
    } else {
        modifier.testTag(PROCESSING_TAG).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
    }
    val container = if (failed) MaterialTheme.colorScheme.errorContainer else Color.Black.copy(alpha = 0.62f)
    val content = if (failed) MaterialTheme.colorScheme.onErrorContainer else Color.White
    val progress = processing?.let { animatedProgress(it) }
    Row(
        modifier = statusModifier
            .background(container, CircleShape)
            .padding(start = 6.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        when {
            processing == null || failed -> Icon(
                episodeBadgeIcon(processing, release),
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(16.dp),
            )

            progress != null -> CircularProgressIndicator(
                progress = { progress },
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = content,
                trackColor = content.copy(alpha = 0.3f),
            )

            else -> CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = content)
        }
        Text(
            processing?.let { processingText(it).line } ?: release ?: quayString(Res.string.title_unavailable),
            style = MaterialTheme.typography.labelMedium,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Where a film's video is, live, in place of (or under) Watch now on its page: a Material 3 Expressive wavy ring
 * around what is happening, filling with the upload or the current stage, beside "Processing" and "Encoding 61%".
 * Packaging that failed shows in the error colours with what to do about it.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TitleProcessingPanel(processing: VideoProcessing, modifier: Modifier = Modifier) {
    val failed = processing.state == VideoState.FAILED
    val colors = MaterialTheme.colorScheme
    val text = processingText(processing)
    val progress = animatedProgress(processing)
    Surface(
        modifier = modifier.testTag(PROCESSING_TAG).semantics(mergeDescendants = true) {
            liveRegion = LiveRegionMode.Polite
        },
        shape = RoundedCornerShape(HeroButtonHeight / 2),
        color = if (failed) colors.errorContainer else colors.secondaryContainer,
        contentColor = if (failed) colors.onErrorContainer else colors.onSecondaryContainer,
    ) {
        Row(
            modifier = Modifier.heightIn(
                min = HeroButtonHeight,
            ).padding(start = 8.dp, end = 20.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val tint = LocalContentColor.current
            Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                when {
                    failed -> Box(Modifier.size(44.dp).background(tint.copy(alpha = 0.12f), CircleShape))

                    progress != null -> CircularWavyProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.size(44.dp),
                        color = tint,
                        trackColor = tint.copy(alpha = 0.2f),
                    )

                    else -> CircularWavyProgressIndicator(
                        modifier = Modifier.size(44.dp),
                        color = tint,
                        trackColor = tint.copy(alpha = 0.2f),
                    )
                }
                Icon(processing.icon(), contentDescription = null, modifier = Modifier.size(20.dp))
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text.headline, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                val detail = if (failed) quayString(Res.string.processing_failed_body) else text.detail
                detail?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = tint.copy(alpha = 0.8f))
                }
            }
        }
    }
}
