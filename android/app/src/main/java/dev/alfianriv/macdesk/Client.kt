package dev.alfianriv.macdesk

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import kotlin.concurrent.thread

/** What the phone asks the Mac for; sent in every hello. */
data class StreamPrefs(
    val scale: Int,          // UI size: phone pixels per Mac point
    val fps: Int,            // max frame rate (phone refresh rate by default)
    val quality: Double,     // encoded size as a fraction of the screen (0.5..1)
    val localCursor: Boolean,
    val audio: Boolean,
)

/**
 * One encrypted TCP connection to macdesk-agent — see the protocol comment in the agent's main.swift.
 * Addresses are raced (LAN first, the next one 400 ms later) and the first to connect wins.
 */
class Client(
    private val addresses: List<String>,
    private val port: Int,
    private val secret: ByteArray,
    private val prefs: StreamPrefs,
    private val downloads: Downloads?,                         // Mac -> phone files; reader thread only
    private val onInfo: (JSONObject) -> Unit,                  // reader thread
    private val onError: (msg: String, retry: Boolean) -> Unit, // any thread, once
) {
    private var socket = Socket()
    private lateinit var out: DataOutputStream
    @Volatile private var channel: SecureChannel? = null
    // Single writer thread: connect + handshake run first, so every later send is ordered after it
    // (and frame counters stay in wire order).
    private val writer = Executors.newSingleThreadExecutor()
    @Volatile private var closed = false
    @Volatile private var sentAny = false
    @Volatile private var receivedAny = false

    private val lock = Any()
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var mime = MediaFormat.MIMETYPE_VIDEO_AVC
    private var encW = 0
    private var encH = 0
    private var codec: MediaCodec? = null
    private var inputSlots = LinkedBlockingQueue<Int>()
    private var lastConfig: ByteArray? = null
    private val decoded = AtomicInteger()
    private val fileIds = AtomicInteger()
    private var audio: AudioPlayer? = null  // reader thread only

    fun connect() = writer.execute {
        try {
            socket = connectAny()
            socket.tcpNoDelay = true
            socket.soTimeout = 3000  // agent pings every 500 ms; silence = dead link => reconnect
            out = DataOutputStream(socket.getOutputStream())
            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 1 shl 16))
            val clientNonce = SecureChannel.randomBytes(32)
            out.write(clientNonce); out.flush()
            val serverNonce = ByteArray(32).also { input.readFully(it) }
            channel = SecureChannel(secret, clientNonce, serverNonce)
            thread(name = "macdesk-read") { readLoop(input) }
        } catch (e: Exception) {
            fail("Can't reach ${addresses.joinToString()}: ${e.message}", retry = true)
        }
    }

    private fun connectAny(): Socket {
        require(addresses.isNotEmpty()) { "no address" }
        val results = LinkedBlockingQueue<Result<Socket>>()
        val sockets = addresses.map { Socket() }
        val done = AtomicBoolean(false)
        addresses.forEachIndexed { i, addr ->
            thread(name = "macdesk-dial-$addr") {
                Thread.sleep(i * 400L)
                if (done.get()) return@thread results.put(Result.failure(IllegalStateException("cancelled")))
                results.put(runCatching { sockets[i].apply { connect(InetSocketAddress(addr, port), 4000) } })
            }
        }
        var lastError: Throwable? = null
        repeat(addresses.size) {
            results.take().onSuccess { winner ->
                done.set(true)
                sockets.filter { it !== winner }.forEach { runCatching { it.close() } }
                return winner
            }.onFailure { lastError = it }
        }
        throw lastError ?: IllegalStateException("connect failed")
    }

    /** Surface (re)sized: tell the Mac to rebuild its virtual display at this size. */
    fun attach(s: Surface, w: Int, h: Int) {
        synchronized(lock) {
            releaseCodec()
            surface = s; width = w; height = h
        }
        // hint the compositor so 120 Hz panels don't drop to 60 for "video"
        runCatching { s.setFrameRate(prefs.fps.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_DEFAULT) }
        send(
            JSONObject().put("t", "hello").put("w", w).put("h", h)
                .put("scale", prefs.scale).put("fps", prefs.fps).put("q", prefs.quality)
                .put("codecs", JSONArray(if (HEVC_SUPPORTED) listOf("hevc", "h264") else listOf("h264")))
                .put("lc", prefs.localCursor).put("audio", prefs.audio)
        )
    }

    fun detach() = synchronized(lock) {
        releaseCodec()
        surface = null
    }

    fun send(msg: JSONObject) {
        if (closed) return
        writer.execute { writeFrame(msg.toString().toByteArray()) }
    }

    fun sendClip(text: String) = send(JSONObject().put("t", "clip").put("s", text))

    /**
     * Phone -> Mac (~/Downloads/MacDesk). Each chunk is its own writer task, so input events keep
     * flowing between chunks instead of waiting behind the whole file.
     */
    fun sendFile(name: String, size: Long, input: java.io.InputStream) = thread(name = "macdesk-upload") {
        val id = fileIds.incrementAndGet()
        send(JSONObject().put("t", "file").put("id", id).put("name", name).put("size", size))
        input.use { src ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = src.read(buf)
                if (n < 0) break
                val plain = ByteBuffer.allocate(5 + n).put(1).putInt(id).put(buf, 0, n).array()
                val ok = runCatching { writer.submit<Boolean> { writeFrame(plain) }.get() }.getOrDefault(false)
                if (!ok) return@thread
            }
        }
        send(JSONObject().put("t", "file_end").put("id", id))
    }

    /** Writer thread only. */
    private fun writeFrame(plain: ByteArray): Boolean {
        val ch = channel ?: return false  // connect failed; fail() already reported it
        return try {
            val frame = ch.seal(plain)
            out.writeInt(frame.size); out.write(frame); out.flush()
            sentAny = true
            true
        } catch (e: Exception) {
            fail("Disconnected: ${e.message}", retry = true)
            false
        }
    }

    /** Frames rendered since the last call. */
    fun takeDecodedFrames() = decoded.getAndSet(0)

    fun close() {
        closed = true
        runCatching { socket.close() }
        writer.shutdownNow()
        detach()
    }

    private fun readLoop(input: DataInputStream) {
        val ch = channel!!
        try {
            while (!closed) {
                val len = input.readInt()
                if (len !in 16..(64 shl 20)) throw AEADBadTagException("bad frame length $len")
                val frame = ByteArray(len).also { input.readFully(it) }
                val plain = ch.open(frame)
                receivedAny = true
                val flags = plain[0].toInt() and 0xff
                val buf = plain.copyOfRange(1, plain.size)
                when (flags) {
                    FLAG_PING -> send(JSONObject().put("t", "pong").put("ts", ByteBuffer.wrap(buf).long))
                    FLAG_JSON -> onJson(JSONObject(String(buf)))
                    FLAG_AUDIO -> (audio ?: AudioPlayer().also { audio = it }).write(buf)
                    FLAG_FILE -> downloads?.chunk(ByteBuffer.wrap(buf).int, buf, 4)
                    else -> onVideo(flags, buf)
                }
            }
        } catch (e: AEADBadTagException) {
            fail("Mac's key doesn't match this pairing. Re-pair with the QR code.", retry = false)
        } catch (e: EOFException) {
            // The agent hangs up right away when our frames don't decrypt with its secret.
            if (sentAny && !receivedAny) fail("Mac rejected this phone (wrong token?). Re-pair with the QR code.", retry = false)
            else fail("Disconnected", retry = true)
        } catch (e: Exception) {
            fail("Disconnected: ${e.message}", retry = true)
        } finally {
            audio?.release()
            downloads?.abortAll()
        }
    }

    private fun onJson(json: JSONObject) {
        json.optJSONObject("file")?.let { downloads?.start(it.getInt("id"), it.getString("name")) }
        if (json.has("file_end")) {
            val id = json.getInt("file_end")
            if (downloads?.end(id) == true) send(JSONObject().put("t", "got").put("id", id))
        }
        // stream info arrives before the first config of every (re)started stream
        if (json.has("w")) synchronized(lock) {
            mime = if (json.optString("codec") == "hevc") MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            encW = json.getInt("w"); encH = json.getInt("h")
            releaseCodec()
        }
        onInfo(json)
    }

    private fun onVideo(flags: Int, data: ByteArray) {
        val slots: LinkedBlockingQueue<Int>
        val c: MediaCodec
        synchronized(lock) {
            if (flags == FLAG_CONFIG) {
                if (codec != null && data.contentEquals(lastConfig)) return  // repeated parameter sets on keyframes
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
                if (flags == FLAG_KEY) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        } catch (_: IllegalStateException) {
            // codec was released by detach()/attach() mid-frame; next config restarts it
        }
    }

    /** Caller holds [lock]. */
    private fun startCodec(config: ByteArray) {
        releaseCodec()
        val s = surface ?: return
        val slots = LinkedBlockingQueue<Int>()
        val c = MediaCodec.createDecoderByType(mime)
        c.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) { slots.offer(index) }
            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                codec.releaseOutputBuffer(index, true)  // render immediately, no pacing
                decoded.incrementAndGet()
            }
            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) { fail("Decoder error: ${e.diagnosticInfo}", retry = true) }
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
        })
        // Encoded size may be smaller than the surface ("quality"); the decoder scales to fit.
        val format = MediaFormat.createVideoFormat(mime, if (encW > 0) encW else width, if (encH > 0) encH else height).apply {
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

    private fun fail(msg: String, retry: Boolean) {
        if (closed) return
        closed = true
        runCatching { socket.close() }
        onError(msg, retry)
    }

    companion object {
        const val FLAG_CONFIG = 1
        const val FLAG_KEY = 2
        const val FLAG_PING = 4
        const val FLAG_JSON = 8
        const val FLAG_AUDIO = 16
        const val FLAG_FILE = 32

        /** Hardware HEVC decoder present? Software HEVC is too slow to be worth it. */
        val HEVC_SUPPORTED: Boolean by lazy {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                !info.isEncoder && info.isHardwareAccelerated &&
                    info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
            }
        }
    }
}
