package dev.alfianriv.macdesk

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * One TCP connection to macdesk-agent.
 * Out: newline JSON (hello + input). In: [u32 len][u8 flags][Annex-B H.264].
 */
class Client(
    private val host: String,
    private val port: Int,
    private val token: String,
    private val scale: Int,
    private val onError: (String) -> Unit,
) {
    private val socket = Socket()
    // Single writer thread: connect runs first, so every later send is ordered after it.
    private val writer = Executors.newSingleThreadExecutor()
    @Volatile private var closed = false

    private val lock = Any()
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var codec: MediaCodec? = null
    private var inputSlots = LinkedBlockingQueue<Int>()
    private var lastConfig: ByteArray? = null

    fun connect() = writer.execute {
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), 4000)
            thread(name = "macdesk-read") { readLoop() }
        } catch (e: Exception) {
            fail("Connect failed: ${e.message}")
        }
    }

    /** Surface (re)sized: tell the Mac to rebuild its virtual display at this size. */
    fun attach(s: Surface, w: Int, h: Int) {
        synchronized(lock) {
            releaseCodec()
            surface = s; width = w; height = h
        }
        send(JSONObject().put("t", "hello").put("token", token).put("w", w).put("h", h).put("scale", scale))
    }

    fun detach() = synchronized(lock) {
        releaseCodec()
        surface = null
    }

    fun send(msg: JSONObject) {
        if (closed) return
        writer.execute {
            try {
                socket.getOutputStream().apply { write((msg.toString() + "\n").toByteArray()); flush() }
            } catch (e: Exception) {
                fail("Disconnected: ${e.message}")
            }
        }
    }

    fun close() {
        closed = true
        runCatching { socket.close() }
        writer.shutdownNow()
        detach()
    }

    private fun readLoop() {
        try {
            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 1 shl 16))
            while (!closed) {
                val len = input.readInt()
                val flags = input.readUnsignedByte()
                val buf = ByteArray(len)
                input.readFully(buf)
                onPacket(flags, buf)
            }
        } catch (e: Exception) {
            fail("Disconnected: ${e.message}")
        }
    }

    private fun onPacket(flags: Int, data: ByteArray) {
        val slots: LinkedBlockingQueue<Int>
        val c: MediaCodec
        synchronized(lock) {
            if (flags and FLAG_CONFIG != 0) {
                if (codec != null && data.contentEquals(lastConfig)) return  // repeated SPS/PPS on keyframes
                startCodec(data)
                return
            }
            c = codec ?: return  // no config yet (or surface gone): drop
            slots = inputSlots
        }
        // Wait outside the lock so detach() never blocks on the decoder.
        val idx = slots.poll(100, TimeUnit.MILLISECONDS) ?: return
        try {
            c.getInputBuffer(idx)!!.apply { clear(); put(data) }
            c.queueInputBuffer(idx, 0, data.size, System.nanoTime() / 1000,
                if (flags and FLAG_KEY != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        } catch (_: IllegalStateException) {
            // codec was released by detach()/attach() mid-frame; next config restarts it
        }
    }

    /** Caller holds [lock]. */
    private fun startCodec(config: ByteArray) {
        releaseCodec()
        val s = surface ?: return
        val slots = LinkedBlockingQueue<Int>()
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) { slots.offer(index) }
            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                codec.releaseOutputBuffer(index, true)  // render immediately, no pacing
            }
            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) { fail("Decoder error: ${e.diagnosticInfo}") }
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
        })
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, width * height)
        }
        c.configure(format, s, null, 0)
        c.start()
        codec = c
        val idx = slots.poll(500, TimeUnit.MILLISECONDS) ?: return releaseCodec()
        c.getInputBuffer(idx)!!.put(config)
        c.queueInputBuffer(idx, 0, config.size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
        inputSlots = slots
        lastConfig = config
    }

    /** Caller holds [lock]. */
    private fun releaseCodec() {
        codec?.let { runCatching { it.stop() }; it.release() }
        codec = null
        lastConfig = null
    }

    private fun fail(msg: String) {
        if (closed) return
        closed = true
        onError(msg)
    }

    companion object {
        const val FLAG_CONFIG = 1
        const val FLAG_KEY = 2
    }
}
