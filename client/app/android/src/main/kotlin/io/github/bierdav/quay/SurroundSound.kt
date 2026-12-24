package io.github.bierdav.quay

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist.Rendition
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist.Variant
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.upstream.ParsingLoadable

/**
 * Whether this device plays Dolby Digital or Dolby Digital Plus: with a decoder of its own, or by passing it on to a
 * TV or receiver that has one. The player picks per track, so one it cannot play is still heard in stereo.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun playsSurround(context: Context): Boolean {
    val decodes = listOf(MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_AC3).any { type ->
        runCatching { MediaCodecUtil.getDecoderInfos(type, false, false).isNotEmpty() }.getOrDefault(false)
    }
    if (decodes) return true
    val output = AudioCapabilities.getCapabilities(context, AudioAttributes.DEFAULT, null, emptyList())
    return output.supportsEncoding(C.ENCODING_E_AC3) || output.supportsEncoding(C.ENCODING_AC3)
}

/**
 * Reads what each audio rendition of a master playlist is from the name the server gives its playlist. HLS states
 * codecs per variant, for all of its audio tracks together, so ExoPlayer takes the first of them for every track:
 * with an AC-3 and an E-AC-3 track in one film it would send one of them to the wrong decoder, and miss Atmos.
 *
 * The full picture of some older packages states no codecs at all, which ExoPlayer takes for one it can't play. Then
 * those of the smaller one stand in for them: what is in the file is known once it plays.
 */
@UnstableApi
internal object SurroundPlaylistParserFactory : HlsPlaylistParserFactory {
    /** The most channels E-AC-3 has without Atmos. */
    private const val MAX_CHANNELS = 8
    private const val ATMOS_CHANNELS = 6

    private val default = DefaultHlsPlaylistParserFactory()

    override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> {
        val parser = default.createPlaylistParser()
        return ParsingLoadable.Parser { uri, input ->
            when (val playlist = parser.parse(uri, input)) {
                is HlsMultivariantPlaylist -> withFormats(playlist)
                else -> playlist
            }
        }
    }

    override fun createPlaylistParser(
        multivariantPlaylist: HlsMultivariantPlaylist,
        previousMediaPlaylist: HlsMediaPlaylist?,
    ): ParsingLoadable.Parser<HlsPlaylist> = default.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist)

    private fun withFormats(playlist: HlsMultivariantPlaylist): HlsMultivariantPlaylist {
        val named = playlist.audios.map { audio ->
            soundFormat(audio)?.let { Rendition(audio.url, it, audio.groupId, audio.name, audio.stableRenditionId) }
                ?: audio
        }
        val variants = withCodecs(playlist.variants)
        if (named == playlist.audios && variants == playlist.variants) return playlist
        return HlsMultivariantPlaylist(
            playlist.baseUri,
            playlist.tags,
            variants,
            playlist.videos,
            // A track that has no surround sound is in both groups, as the same playlist.
            named.distinctBy { it.url ?: it },
            playlist.subtitles,
            playlist.closedCaptions,
            playlist.muxedAudioFormat,
            playlist.muxedCaptionFormats,
            playlist.hasIndependentSegments,
            playlist.variableDefinitions,
            playlist.sessionKeyDrmInitData,
            playlist.contentSteeringInfo,
        )
    }

    private fun withCodecs(variants: List<Variant>): List<Variant> {
        val stated = variants.firstNotNullOfOrNull { it.format.codecs } ?: return variants
        return variants.map { variant ->
            val format = variant.format
            if (format.codecs != null) variant else variant.copyWithFormat(format.buildUpon().setCodecs(stated).build())
        }
    }

    /** The format of [audio], or null if its name says nothing. */
    private fun soundFormat(audio: Rendition): Format? {
        val name = audio.url?.lastPathSegment ?: return null
        val stated = audio.format
        return when {
            name.startsWith("audio-") -> stated.sound(MimeTypes.AUDIO_AAC, "mp4a.40.2")

            name.startsWith("ac3-") -> stated.sound(MimeTypes.AUDIO_AC3, "ac-3")

            // With Atmos, HLS states the number of sound objects as the channels. They come within 5.1 channels, which
            // is what decoders and receivers are asked whether they support.
            name.startsWith("eac3-") && stated.channelCount > MAX_CHANNELS ->
                stated.sound(MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.CODEC_E_AC3_JOC, ATMOS_CHANNELS)

            name.startsWith("eac3-") -> stated.sound(MimeTypes.AUDIO_E_AC3, "ec-3")

            else -> null
        }
    }

    private fun Format.sound(mimeType: String, codecs: String, channels: Int = channelCount) =
        buildUpon().setSampleMimeType(mimeType).setCodecs(codecs).setChannelCount(channels).build()
}

private const val STEREO_CHANNELS = 2

/**
 * How to choose this audio track by hand: as the version of it, stereo or surround, that the player would pick. A
 * track's versions are the formats of one group. Null when the device can play none.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun Tracks.Group.audioChoice(all: Tracks): TrackSelectionOverride? {
    val supported = (0 until length).filter(::isTrackSupported)
    // The player passes surround sound over when the device's speakers or headphones have no use for it.
    val passedOver = all.groups.any { group ->
        group.type == C.TRACK_TYPE_AUDIO &&
            group.isSelected &&
            (0 until group.length).any { index ->
                group.isTrackSupported(index) && !group.isTrackSelected(index) && group.isSurround(index)
            }
    }
    val index = supported.firstOrNull { isSurround(it) != passedOver } ?: supported.firstOrNull() ?: return null
    return TrackSelectionOverride(mediaTrackGroup, index)
}

private fun Tracks.Group.isSurround(index: Int) = getTrackFormat(index).channelCount > STEREO_CHANNELS

/** [parameters] with every audio track in stereo, also one chosen by hand. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun inStereo(parameters: TrackSelectionParameters): TrackSelectionParameters {
    val stereo = parameters.buildUpon().setMaxAudioChannelCount(STEREO_CHANNELS)
    for (choice in parameters.overrides.values.filter { it.type == C.TRACK_TYPE_AUDIO }) {
        val group = choice.mediaTrackGroup
        val index = (0 until group.length).firstOrNull { group.getFormat(it).channelCount <= STEREO_CHANNELS }
        if (index != null) stereo.setOverrideForType(TrackSelectionOverride(group, index))
    }
    return stereo.build()
}
