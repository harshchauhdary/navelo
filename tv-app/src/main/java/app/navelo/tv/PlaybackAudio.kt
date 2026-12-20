package app.navelo.tv

import android.content.Context
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

/** One instance per player. Video continues to use Media3's platform renderers. */
@androidx.annotation.OptIn(UnstableApi::class)
internal open class PlaybackAudio(context: Context, private val stereo: Boolean) : DefaultRenderersFactory(context) {
    @Volatile private var softwareTypes = emptySet<String>()
    private val failed = mutableSetOf<TrackSelectionOverride>()
    private var tracks = Tracks.EMPTY

    override fun buildAudioRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean, audioSink: AudioSink, eventHandler: Handler,
        eventListener: AudioRendererEventListener, out: ArrayList<Renderer>,
    ) {
        // The first renderer that handles a track wins. Re-map failed codecs on re-prepare.
        out += object : MediaCodecAudioRenderer(
            context, mediaCodecSelector, true, eventHandler, eventListener, audioSink,
        ) {
            override fun supportsFormat(selector: MediaCodecSelector, format: Format): Int {
                val mime = format.sampleMimeType
                if (mime != null && format.cryptoType == C.CRYPTO_TYPE_NONE &&
                    (stereo || mime in softwareTypes) && MimeTypes.isAudio(mime) && FfmpegLibrary.supportsFormat(mime)
                ) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
                return super.supportsFormat(selector, format)
            }
        }
        // Use a separate sink so native playback can still pass surround sound to a receiver.
        val sink = DefaultAudioSink.Builder(context).setAudioProcessors(softwareProcessors()).build()
        out += FfmpegAudioRenderer(eventHandler, eventListener, sink)
    }

    protected open fun softwareProcessors(): Array<AudioProcessor> {
        val mix = ChannelMixingAudioProcessor().apply {
            for (n in 1..2) putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(n, n))
            for (n in 3..6) putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(n, 2).scaleBy(0.5f))
            // 6.1 / 7.1: front pair, center, LFE, then rear and side speakers.
            for (n in 7..8) {
                val surround = if (n == 7) floatArrayOf(.5f,.5f, .7f,0f, 0f,.7f)
                    else floatArrayOf(.5f,0f, 0f,.5f, .5f,0f, 0f,.5f)
                val matrix = floatArrayOf(1f,0f, 0f,1f, .7f,.7f, .25f,.25f) + surround
                putChannelMixingMatrix(ChannelMixingMatrix(n, 2, matrix).scaleBy(0.4f))
            }
        }
        return arrayOf(mix)
    }

    private fun options() = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
        (0 until group.length).map { index ->
            Option(TrackSelectionOverride(group.mediaTrackGroup, index), group.getTrackFormat(index),
                group.isTrackSelected(index), group.isTrackSupported(index))
        }
    }

    private data class Option(
        val override: TrackSelectionOverride, val format: Format, val selected: Boolean, val supported: Boolean,
    )

    private fun alternative(language: String?): Option? = options()
        .filter { it.supported && it.override !in failed }
        .maxWithOrNull(compareBy<Option> { language != null && it.format.language == language }
            .thenBy { it.format.roleFlags and C.ROLE_FLAG_COMMENTARY == 0 }
            .thenBy { it.format.channelCount in 1..2 })

    private fun select(player: ExoPlayer, option: Option) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(option.override).build()
    }

    /** Media3 normally selects a supported track itself. Respect manual choices and disabled audio. */
    fun onTracksChanged(player: ExoPlayer, current: Tracks): String? {
        if (current.isEmpty) return null
        tracks = current
        if (!current.containsType(C.TRACK_TYPE_AUDIO) ||
            C.TRACK_TYPE_AUDIO in player.trackSelectionParameters.disabledTrackTypes
        ) return null
        val selected = options().firstOrNull { it.selected }
        if (selected?.supported == true) return null
        val next = alternative(selected?.format?.language)
            ?: return "This TV can’t play any of the available audio tracks."
        if (player.trackSelectionParameters.overrides[next.override.mediaTrackGroup] != next.override) {
            select(player, next)
        }
        return null
    }

    /** Return null for non-audio failures. Each track can fail only once on each decoding path. */
    fun recover(player: ExoPlayer, error: PlaybackException): String? {
        val failure = error as? ExoPlaybackException ?: return null
        if (failure.type != ExoPlaybackException.TYPE_RENDERER ||
            failure.rendererIndex !in 0 until player.rendererCount ||
            player.getRendererType(failure.rendererIndex) != C.TRACK_TYPE_AUDIO
        ) return null
        val selected = options().firstOrNull { it.selected }
        val mime = selected?.format?.sampleMimeType ?: failure.rendererFormat?.sampleMimeType
        val retrySoftware = !stereo && mime != null && mime !in softwareTypes &&
            failure.rendererName != "FfmpegAudioRenderer" && FfmpegLibrary.supportsFormat(mime)
        val message = if (retrySoftware) {
            softwareTypes = softwareTypes + requireNotNull(mime)
            if (selected != null) select(player, selected)
            "Retrying with stereo sound…"
        } else {
            if (selected != null) failed += selected.override
            val next = alternative(selected?.format?.language)
            if (next == null || selected == null) {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
                "No playable audio track. Continuing without sound."
            } else {
                select(player, next)
                "Switching audio track…"
            }
        }
        // Rebuild the media period so renderer capabilities are queried again, keeping the
        // original URI, subtitles, current position and playWhenReady (including a user pause).
        val item = player.currentMediaItem ?: return null
        player.setMediaItem(item, player.currentPosition.coerceAtLeast(0L))
        player.prepare()
        return message
    }
}
