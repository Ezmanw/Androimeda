package dev.androimeda.engine.scrcpy

import android.content.ClipData
import android.content.ClipboardManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import dadb.AdbKeyPair
import dadb.AdbStream
import dadb.Dadb
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okio.Buffer
import java.io.File
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * Talks to one running guest over its adbd (10.88.N.2:5555): starts the display
 * server inside it, then decodes video straight onto a Surface with the host's
 * hardware decoder and plays the guest's audio with a low-latency AudioTrack.
 */
class ScrcpySession(
    private val ip: String,
    private val server: ScrcpyServer,
    private val keyDir: File,
    private val fps: Int,
    private val clipboard: ClipboardManager,
) {
    sealed interface Phase {
        data object Connecting : Phase
        data object Booting : Phase
        data class Streaming(val width: Int, val height: Int) : Phase
        data class Lost(val reason: String) : Phase
    }

    private val _phase = MutableStateFlow<Phase>(Phase.Connecting)
    val phase: StateFlow<Phase> = _phase.asStateFlow()

    private val _firstFrame = MutableStateFlow(false)
    val firstFrame: StateFlow<Boolean> = _firstFrame.asStateFlow()

    @Volatile private var closed = false
    private var adb: Dadb? = null
    private val streams = mutableListOf<AdbStream>()
    private var control: AdbStream? = null
    private var codec: MediaCodec? = null
    private var audio: AudioTrack? = null
    private var width = 0
    private var height = 0
    @Volatile private var lastClipFromGuest: String? = null

    /** Blocks until streaming or failure. Call from a background dispatcher. */
    suspend fun connect(surface: Surface) {
        try {
            val keys = keyPair()
            val dadb = retry(180) { Dadb.create(ip, 5555, keys) }.also { adb = it }
            _phase.value = Phase.Booting
            retry(240) { check(dadb.shell("getprop sys.boot_completed").output.trim() == "1") }

            dadb.push(server.jar, REMOTE_JAR, 0b110_100_100, System.currentTimeMillis())
            val scid = Random.nextInt(0, Int.MAX_VALUE)
            val name = "scrcpy_%08x".format(scid)
            val args = listOf(
                ScrcpyServer.VERSION, "scid=%08x".format(scid), "log_level=warn",
                "tunnel_forward=true", "send_dummy_byte=true", "control=true",
                "video_codec=h264", "video_bit_rate=24000000", "max_fps=$fps",
                "audio_codec=raw", "clipboard_autosync=true", "power_off_on_close=false", "cleanup=true",
            ).joinToString(" ")
            val shell = dadb.openShell("CLASSPATH=$REMOTE_JAR app_process / com.genymobile.scrcpy.Server $args")
            thread(name = "scrcpy-log", isDaemon = true) {
                runCatching { while (!closed) Log.d(TAG, shell.read().toString()) }
            }

            val video = retry(50) { dadb.open("localabstract:$name") }.also { streams += it }
            video.source.readByte() // dummy byte: the server is up
            val audioStream = dadb.open("localabstract:$name").also { streams += it }
            control = dadb.open("localabstract:$name").also { streams += it }

            val codecId = video.source.readInt()
            check(codecId == CODEC_H264) { "Unexpected video codec $codecId" }
            width = video.source.readInt()
            height = video.source.readInt()
            startDecoder(surface)
            _phase.value = Phase.Streaming(width, height)

            thread(name = "scrcpy-video", isDaemon = true) { pumpVideo(video) }
            thread(name = "scrcpy-audio", isDaemon = true) { pumpAudio(audioStream) }
            thread(name = "scrcpy-device", isDaemon = true) { pumpDeviceMessages(control!!) }
            pushHostClipboard()
        } catch (e: Exception) {
            if (!closed) _phase.value = Phase.Lost(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun startDecoder(surface: Surface) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
        }
        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, surface, null, 0)
            start()
        }
        thread(name = "scrcpy-render", isDaemon = true) {
            val info = MediaCodec.BufferInfo()
            val c = codec!!
            try {
                while (!closed) {
                    val idx = c.dequeueOutputBuffer(info, 10_000)
                    if (idx >= 0) {
                        c.releaseOutputBuffer(idx, true) // present immediately: lowest latency
                        _firstFrame.value = true
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun pumpVideo(s: AdbStream) {
        val c = codec ?: return
        try {
            while (!closed) {
                val ptsFlags = s.source.readLong()
                val size = s.source.readInt()
                val data = s.source.readByteArray(size.toLong())
                val config = ptsFlags and FLAG_CONFIG != 0L
                val key = ptsFlags and FLAG_KEY != 0L
                val pts = ptsFlags and PTS_MASK
                val idx = c.dequeueInputBuffer(-1)
                c.getInputBuffer(idx)!!.apply { clear(); put(data) }
                val flags = when {
                    config -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                    key -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                    else -> 0
                }
                c.queueInputBuffer(idx, 0, size, if (config) 0 else pts, flags)
            }
        } catch (e: Exception) {
            if (!closed) _phase.value = Phase.Lost("Display stream ended")
        }
    }

    private fun pumpAudio(s: AdbStream) {
        try {
            val id = s.source.readInt()
            if (id != CODEC_RAW) return // 0 = disabled (e.g. guest can't capture audio)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setBufferSizeInBytes(AudioTrack.getMinBufferSize(48_000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT) * 2)
                .build().also { audio = it }
            track.play()
            while (!closed) {
                s.source.readLong()
                val size = s.source.readInt()
                val pcm = s.source.readByteArray(size.toLong())
                track.write(pcm, 0, pcm.size)
            }
        } catch (_: Exception) {}
    }

    private fun pumpDeviceMessages(s: AdbStream) {
        try {
            while (!closed) {
                when (s.source.readByte().toInt()) {
                    0 -> { // clipboard changed in the guest
                        val text = s.source.readUtf8(s.source.readInt().toLong())
                        lastClipFromGuest = text
                        clipboard.setPrimaryClip(ClipData.newPlainText("Androimeda", text))
                    }
                    1 -> s.source.readLong() // clipboard ack
                    2 -> { s.source.readShort(); s.source.skip(s.source.readShort().toLong() and 0xffff) } // uhid
                    else -> return
                }
            }
        } catch (_: Exception) {}
    }

    // ---- Input -------------------------------------------------------------

    /** Event coordinates must already be relative to the video surface. */
    fun touch(e: MotionEvent, viewW: Int, viewH: Int) {
        if (width == 0 || viewW == 0) return
        val action = when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> MotionEvent.ACTION_DOWN
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> MotionEvent.ACTION_UP
            MotionEvent.ACTION_MOVE -> MotionEvent.ACTION_MOVE
            MotionEvent.ACTION_CANCEL -> MotionEvent.ACTION_UP
            else -> return
        }
        val indices = if (action == MotionEvent.ACTION_MOVE) 0 until e.pointerCount else listOf(e.actionIndex)
        for (i in indices) {
            val b = Buffer()
                .writeByte(2).writeByte(action)
                .writeLong(e.getPointerId(i).toLong())
                .writeInt((e.getX(i) * width / viewW).toInt().coerceIn(0, width - 1))
                .writeInt((e.getY(i) * height / viewH).toInt().coerceIn(0, height - 1))
                .writeShort(width).writeShort(height)
                .writeShort(if (action == MotionEvent.ACTION_UP) 0 else pressure(e.getPressure(i)))
                .writeInt(0).writeInt(0)
            send(b)
        }
    }

    fun scroll(e: MotionEvent, viewW: Int, viewH: Int) {
        if (width == 0 || viewW == 0) return
        fun fixed(v: Float) = (v.coerceIn(-1f, 1f) * 0x7fff).toInt()
        send(
            Buffer().writeByte(3)
                .writeInt((e.x * width / viewW).toInt()).writeInt((e.y * height / viewH).toInt())
                .writeShort(width).writeShort(height)
                .writeShort(fixed(e.getAxisValue(MotionEvent.AXIS_HSCROLL) / 16f))
                .writeShort(fixed(e.getAxisValue(MotionEvent.AXIS_VSCROLL) / 16f))
                .writeInt(0)
        )
    }

    fun key(e: KeyEvent): Boolean {
        val action = when (e.action) { KeyEvent.ACTION_DOWN -> 0; KeyEvent.ACTION_UP -> 1; else -> return false }
        send(Buffer().writeByte(0).writeByte(action).writeInt(e.keyCode).writeInt(e.repeatCount).writeInt(e.metaState))
        return true
    }

    fun back() {
        send(Buffer().writeByte(0).writeByte(0).writeInt(KeyEvent.KEYCODE_BACK).writeInt(0).writeInt(0))
        send(Buffer().writeByte(0).writeByte(1).writeInt(KeyEvent.KEYCODE_BACK).writeInt(0).writeInt(0))
    }

    fun pushHostClipboard() {
        val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString() ?: return
        if (text == lastClipFromGuest) return
        val bytes = text.encodeToByteArray()
        send(Buffer().writeByte(9).writeLong(0).writeByte(0).writeInt(bytes.size).write(bytes))
    }

    private fun pressure(p: Float) = if (p >= 1f) 0xffff else (p.coerceAtLeast(0f) * 65536).toInt()

    @Synchronized
    private fun send(b: Buffer) {
        val c = control ?: return
        runCatching { c.sink.write(b, b.size); c.sink.flush() }
    }

    fun close() {
        closed = true
        runCatching { codec?.stop(); codec?.release() }
        runCatching { audio?.stop(); audio?.release() }
        streams.forEach { runCatching { it.close() } }
        runCatching { adb?.close() }
    }

    private fun keyPair(): AdbKeyPair {
        val priv = File(keyDir, "adbkey"); val pub = File(keyDir, "adbkey.pub")
        if (!priv.exists()) AdbKeyPair.generate(priv, pub)
        return AdbKeyPair.read(priv, pub)
    }

    private suspend fun <T> retry(times: Int, block: () -> T): T {
        var last: Exception? = null
        repeat(times) {
            if (closed) throw IllegalStateException("closed")
            try { return block() } catch (e: Exception) { last = e; delay(500) }
        }
        throw last ?: IllegalStateException("timed out")
    }

    companion object {
        private const val TAG = "Androimeda"
        private const val REMOTE_JAR = "/data/local/tmp/androimeda-display.jar"
        private const val CODEC_H264 = 0x68323634
        private const val CODEC_RAW = 0x00726177
        private const val FLAG_CONFIG = 1L shl 63
        private const val FLAG_KEY = 1L shl 62
        private const val PTS_MASK = FLAG_KEY - 1
    }
}
