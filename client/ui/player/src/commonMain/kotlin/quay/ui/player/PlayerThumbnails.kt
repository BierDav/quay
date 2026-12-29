package quay.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import quay.data.video.VideoThumbnail
import quay.data.video.VideoThumbnails
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.player_skips_duration
import kotlin.math.abs
import kotlin.math.roundToInt
import coil3.size.Size as SheetSize

/** Every thumbnail of the player, so tests can count them. */
const val THUMBNAIL_TAG = "video-thumbnail"

/** How far a picture stands out from the video behind it. */
private val ThumbnailShape = RoundedCornerShape(10.dp)

/**
 * The picture [thumbnail] cuts out of its sheet, filling the space it gets. Until the sheet loaded, the one shown
 * before stays, so stepping onto the next sheet doesn't flash.
 */
@Composable
internal fun ThumbnailImage(thumbnail: VideoThumbnail, modifier: Modifier = Modifier) {
    val context = LocalPlatformContext.current
    val request = remember(context, thumbnail.sheetUrl) {
        // The whole sheet at its own size, whichever part of it shows: all its pictures share it in memory. Not on
        // disk, where its address, another one each time the video opens, would only push out artwork.
        ImageRequest.Builder(context).data(thumbnail.sheetUrl).size(SheetSize.ORIGINAL)
            .diskCachePolicy(CachePolicy.DISABLED).build()
    }
    val state by rememberAsyncImagePainter(request).state.collectAsState()
    val sheet = (state as? AsyncImagePainter.State.Success)?.painter
    val shown = heldWhile(sheet == null, sheet?.let { it to thumbnail })
    Box(
        modifier.testTag(THUMBNAIL_TAG).background(Color.Black).drawBehind {
            val (painter, part) = shown ?: return@drawBehind
            val whole = painter.intrinsicSize.takeIf { it.isSpecified } ?: return@drawBehind
            // Fills the space, cutting off what is too much.
            val scale = maxOf(size.width / part.width, size.height / part.height)
            val left = (size.width - part.width * scale) / 2 - part.x * scale
            val top = (size.height - part.height * scale) / 2 - part.y * scale
            clipRect {
                translate(left, top) {
                    with(painter) { draw(Size(whole.width * scale, whole.height * scale)) }
                }
            }
        },
    )
}

/** [text] in a small dark pill, to sit on a picture. */
@Composable
internal fun ThumbnailLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        color = playerInk,
        maxLines = 1,
        style = MaterialTheme.typography.labelMedium,
        modifier = modifier.clip(CircleShape).background(playerShade).padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/**
 * Where a seek would land: the picture there, [height] tall, with its time; the time alone for a video without
 * [thumbnails].
 */
@Composable
internal fun SeekPreview(positionMs: Long, thumbnails: VideoThumbnails?, height: Dp, modifier: Modifier = Modifier) {
    val thumbnail = thumbnails?.at(positionMs)
    if (thumbnail == null) {
        ThumbnailLabel(timestamp(positionMs), modifier)
        return
    }
    Box(
        modifier.size(height * thumbnail.aspect.coerceIn(ASPECTS), height).framed(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        ThumbnailImage(thumbnail, Modifier.fillMaxSize())
        ThumbnailLabel(timestamp(positionMs), Modifier.padding(bottom = 6.dp))
    }
}

private fun Modifier.framed(): Modifier =
    clip(ThumbnailShape).border(1.5.dp, playerInk.copy(alpha = .9f), ThumbnailShape)

/** Darker [by] that share, rather than translucent, which would mix the playing video into the picture. */
private fun Modifier.dimmed(by: () -> Float): Modifier = drawWithContent {
    drawContent()
    drawRect(Color.Black.copy(alpha = by()))
}

/** From an old film's nearly square picture to the widest cinema one: a phone's upright video gets black around it. */
private val ASPECTS = 1.2f..2.4f

/**
 * The film as a TV remote moves along it: the picture at [centerMs], where the seek would land, with those one step
 * ([stepMs]) after another before and after it, which it slides along as [centerMs] moves.
 */
@Composable
internal fun TvSeekStrip(
    visible: Boolean,
    centerMs: Long,
    stepMs: Long,
    durationMs: Long,
    thumbnails: VideoThumbnails,
    modifier: Modifier = Modifier,
) {
    // Held while it fades out, when the seek has landed and there is nothing to preview any more.
    var center by remember { mutableLongStateOf(centerMs) }
    // How many steps the film still has to slide to stand on the center.
    val slide = remember { Animatable(0f) }
    LaunchedEffect(centerMs, visible) {
        if (!visible || centerMs == center) return@LaunchedEffect
        val steps = ((centerMs - center).toFloat() / stepMs.coerceAtLeast(1)).coerceIn(-1f, 1f)
        center = centerMs
        slide.snapTo((slide.value + steps).coerceIn(-1f, 1f))
        slide.animateTo(0f)
    }
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible,
        modifier,
        enter = fadeIn(motion.fastEffectsSpec()),
        exit = fadeOut(motion.fastEffectsSpec()),
    ) {
        val aspect = thumbnails.at(center)?.aspect?.coerceIn(ASPECTS) ?: return@AnimatedVisibility
        Box(Modifier.fillMaxWidth().height(StripCenterHeight), contentAlignment = Alignment.Center) {
            for (slot in -STRIP_REACH..STRIP_REACH) {
                val at = center + slot * stepMs
                if (slot != 0 && at !in 0..durationMs) continue
                StripPicture(at.coerceIn(0, durationMs), thumbnails, aspect) { slot + slide.value }
            }
            ThumbnailLabel(timestamp(center), Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp))
        }
    }
}

/** The film's picture at [positionMs], [place] steps from the center: the nearer to it, the bigger and brighter. */
@Composable
private fun BoxScope.StripPicture(positionMs: Long, thumbnails: VideoThumbnails, aspect: Float, place: () -> Float) {
    val thumbnail = thumbnails.at(positionMs) ?: return
    ThumbnailImage(
        thumbnail,
        Modifier.layout { measurable, constraints ->
            val near = 1f - abs(place()).coerceAtMost(1f)
            val height = lerp(StripSideHeight.toPx(), StripCenterHeight.toPx(), near)
            val picture = measurable.measure(
                constraints.copy(
                    minWidth = (height * aspect).roundToInt(),
                    maxWidth = (height * aspect).roundToInt(),
                    minHeight = height.roundToInt(),
                    maxHeight = height.roundToInt(),
                ),
            )
            // The two next to the center make room for how much wider it is; from there on they are evenly apart.
            val side = StripSideHeight.toPx() * aspect + StripGap.toPx()
            val extra = (StripCenterHeight.toPx() - StripSideHeight.toPx()) * aspect / 2
            val from = place()
            val x = from * side + from.coerceIn(-1f, 1f) * extra
            layout(picture.width, picture.height) { picture.place(x.roundToInt(), 0) }
        }.clip(ThumbnailShape).dimmed { SIDE_DIM * abs(place()).coerceAtMost(1f) }.framed(),
    )
}

private val StripCenterHeight = 121.dp
private val StripSideHeight = 90.dp
private val StripGap = 10.dp

/** How much darker the pictures beside the center are. */
private const val SIDE_DIM = .45f

/** How many pictures show on either side of the center. */
private const val STRIP_REACH = 3

/**
 * What the skip from [startMs] until [endMs] takes out of the video: the last picture before it, some of those it
 * skips, dimmed, with how long it is, and the first picture after it.
 */
@Composable
internal fun SkipFilm(
    startMs: Long,
    endMs: Long,
    thumbnails: VideoThumbnails,
    height: Dp,
    modifier: Modifier = Modifier,
) {
    val aspect = thumbnails.at(startMs)?.aspect?.coerceIn(ASPECTS) ?: return
    BoxWithConstraints(modifier) {
        val width = height * aspect
        val fits = ((maxWidth + FilmGap) / (width + FilmGap)).toInt().coerceIn(3, MAX_FILM_PICTURES)
        Row(horizontalArrangement = Arrangement.spacedBy(FilmGap), verticalAlignment = Alignment.CenterVertically) {
            if (startMs > 0) FilmEdge(thumbnails.at(startMs - 1), startMs, Modifier.size(width, height))
            Box(contentAlignment = Alignment.Center) {
                Row(Modifier.clip(ThumbnailShape), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (skipped in thumbnails.within(startMs, endMs, fits - 2)) {
                        ThumbnailImage(skipped, Modifier.size(width, height).dimmed { SKIPPED_DIM })
                    }
                }
                ThumbnailLabel(quayString(Res.string.player_skips_duration, preciseTimestamp(endMs - startMs)))
            }
            FilmEdge(thumbnails.after(endMs), endMs, Modifier.size(width, height))
        }
    }
}

/** The picture on one side of a skip, with the time it starts or ends; nothing at the video's end. */
@Composable
private fun FilmEdge(thumbnail: VideoThumbnail?, atMs: Long, modifier: Modifier = Modifier) {
    if (thumbnail == null) return
    Box(modifier.framed(), contentAlignment = Alignment.BottomCenter) {
        ThumbnailImage(thumbnail, Modifier.fillMaxSize())
        ThumbnailLabel(preciseTimestamp(atMs), Modifier.padding(bottom = 4.dp))
    }
}

/** Up to [count] different pictures of what plays from [startMs] until [endMs], evenly apart. */
internal fun VideoThumbnails.within(startMs: Long, endMs: Long, count: Int): List<VideoThumbnail> =
    (0 until count).mapNotNull { index ->
        val at = startMs + (endMs - startMs) * (2 * index + 1) / (2 * count)
        // The picture that shows it may be from just before the start.
        at(at)?.takeIf { it.startMs >= startMs } ?: after(startMs)?.takeIf { it.startMs < endMs } ?: at(at)
    }.distinct()

private val FilmGap = 8.dp
private const val MAX_FILM_PICTURES = 9
private const val SKIPPED_DIM = .55f
