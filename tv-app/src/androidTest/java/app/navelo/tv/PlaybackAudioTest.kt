package app.navelo.tv

import android.content.Context
import android.os.Handler
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import okhttp3.OkHttpClient
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test

@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackAudioTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun centerChannelIsAudibleInStereo() = play(forceStereo = true)

    @Test fun failedSoftwareTrackSwitchesToAac() = play(switch = true, forceStereo = true)

    @Test fun failedNativeDecoderRetriesSameLanguageThroughSoftware() = play(retryNative = true)

    @Test fun originalMkvAtTwoMinutes() {
        val url = InstrumentationRegistry.getArguments().getString("movieUrl")
        assumeNotNull(url)
        play(movie = url)
    }

    private fun play(movie: String? = null, forceStereo: Boolean = false, switch: Boolean = false, retryNative: Boolean = false) {
        val uri = movie ?: java.io.File(context.cacheDir, "dual.mka").also { file ->
            instrumentation.context.assets.open("dual.mka").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
        }.toURI().toString()
        val done = CountDownLatch(1)
        val probe = Probe()
        var failure: Throwable? = null
        val decoders = mutableListOf<String>()
        var recoveries = 0
        lateinit var player: ExoPlayer
        instrumentation.runOnMainSync {
            val audio = object : PlaybackAudio(context, forceStereo) {
                override fun softwareProcessors(): Array<AudioProcessor> =
                    super.softwareProcessors() + TeeAudioProcessor(probe)

                override fun buildAudioRenderers(
                    context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
                    enableDecoderFallback: Boolean, audioSink: AudioSink, eventHandler: Handler,
                    eventListener: AudioRendererEventListener, out: ArrayList<Renderer>,
                ) {
                    super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector,
                        enableDecoderFallback, audioSink, eventHandler, eventListener, out)
                    if (!switch && !retryNative) return
                    val name = if (retryNative) "MediaCodecAudioRenderer" else "FfmpegAudioRenderer"
                    val index = out.indexOfFirst { it.name == name }
                    out[index] = object : ForwardingRenderer(out[index]) {
                        private var injected = false
                        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
                            if (!injected && state == Renderer.STATE_STARTED && positionUs > 300_000L) {
                                injected = true
                                throw ExoPlaybackException.createForRenderer(
                                    IllegalStateException("Simulated decoder failure"), name, index,
                                    null, C.FORMAT_HANDLED, false, PlaybackException.ERROR_CODE_DECODING_FAILED,
                                )
                            }
                            super.render(positionUs, elapsedRealtimeUs)
                        }
                    }
                }
            }
            val source = DefaultMediaSourceFactory(context).setDataSourceFactory(
                androidx.media3.datasource.DefaultDataSource.Factory(context, OkHttpDataSource.Factory(OkHttpClient()))
            )
            player = ExoPlayer.Builder(context, audio).setMediaSourceFactory(source).build()
            if (retryNative || switch || forceStereo) {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setPreferredAudioLanguage(if (retryNative) "en" else "hi").build()
            }
            player.addAnalyticsListener(object : AnalyticsListener {
                override fun onAudioDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime, decoderName: String,
                    initializedTimestampMs: Long, initializationDurationMs: Long,
                ) { decoders += decoderName }
            })
            player.addListener(object : Player.Listener {
                override fun onTracksChanged(tracks: Tracks) {
                    val warning = audio.onTracksChanged(player, tracks)
                    if (warning != null) {
                        failure = AssertionError(warning)
                        done.countDown()
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    if ((switch || retryNative) && recoveries++ == 0 && audio.recover(player, error) != null) return
                    failure = error
                    done.countDown()
                }
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_ENDED) done.countDown()
                }
            })
            player.setMediaItem(MediaItem.fromUri(uri), if (movie != null) 120000 else 0)
            if (movie != null) {
                // The emulator doesn't decode Main 10. Keep the original Matroska demux and timestamps.
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
                val handler = android.os.Handler(player.applicationLooper)
                handler.postDelayed(object : Runnable {
                    override fun run() {
                        if (done.count == 0L) return
                        if (player.currentPosition >= 124000) done.countDown() else handler.postDelayed(this, 100)
                    }
                }, 100)
            }
            player.prepare()
            player.play()
        }
        try {
            assertTrue("Playback timed out", done.await(25, TimeUnit.SECONDS))
            failure?.let { throw it }
            instrumentation.runOnMainSync {
                val mime = player.audioFormat?.sampleMimeType
                Log.i("NaveloAudioTest", "mime=$mime decoders=$decoders channels=${probe.channels} peak=${probe.peak} frames=${probe.frames} pos=${player.currentPosition}")
                assertTrue(decoders.toString(), decoders.any { it.contains("ffmpeg", true) })
                if (switch || retryNative) {
                    assertEquals(1, recoveries)
                    assertEquals(MimeTypes.AUDIO_AAC, mime)
                    if (retryNative) {
                        assertFalse(decoders.first().contains("ffmpeg", true))
                        assertTrue(decoders.last().contains("ffmpeg", true))
                        assertTrue(probe.peak > 100)
                    }
                } else {
                    assertTrue(mime == MimeTypes.AUDIO_E_AC3 || mime == MimeTypes.AUDIO_E_AC3_JOC)
                    assertEquals(2, probe.channels)
                    assertTrue("Expected decoded stereo PCM", probe.frames >= 48000 && probe.peak > 100)
                }
            }
        } finally {
            done.countDown()
            instrumentation.runOnMainSync { player.release() }
        }
    }

    private class Probe : TeeAudioProcessor.AudioBufferSink {
        @Volatile var peak = 0
        @Volatile var channels = 0
        @Volatile var frames = 0
        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) { channels = channelCount }
        override fun handleBuffer(buffer: ByteBuffer) {
            val samples = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
            frames += samples.remaining() / channels
            var max = peak
            while (samples.hasRemaining()) max = maxOf(max, abs(samples.get().toInt()))
            peak = max
        }
    }
}
