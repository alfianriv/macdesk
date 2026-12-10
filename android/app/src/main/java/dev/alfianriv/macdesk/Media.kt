package dev.alfianriv.macdesk

import android.content.ContentValues
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/** Mac system audio: 48 kHz stereo s16le. Non-blocking writes: when the buffer is full the chunk is
 *  dropped, so latency stays bounded instead of growing behind a slow link. */
class AudioPlayer {
    private val track: AudioTrack = run {
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        val min = AudioTrack.getMinBufferSize(48000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(format)
            // ponytail: ~4x min buffer (~40-80 ms); the knob if audio crackles on Wi-Fi jitter
            .setBufferSizeInBytes(min * 4)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { it.play() }
    }

    fun write(pcm: ByteArray) {
        track.write(ByteBuffer.wrap(pcm), pcm.size, AudioTrack.WRITE_NON_BLOCKING)
    }

    fun release() = runCatching { track.stop(); track.release() }
}

/** Mac -> phone files, saved to Download/MacDesk via MediaStore (no storage permission needed). */
class Downloads(private val context: Context, private val onSaved: (String) -> Unit) {
    private val open = HashMap<Int, Pair<Uri, OutputStream>>()
    private val names = HashMap<Int, String>()

    fun start(id: Int, name: String) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/MacDesk")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
        val out = resolver.openOutputStream(uri) ?: return
        open[id] = uri to out
        names[id] = name
    }

    fun chunk(id: Int, data: ByteArray, offset: Int) {
        open[id]?.second?.write(data, offset, data.size - offset)
    }

    /** true = saved (the Mac then moves it out of its Send folder). */
    fun end(id: Int): Boolean {
        val (uri, out) = open.remove(id) ?: return false
        out.close()
        context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        onSaved(names.remove(id) ?: "file")
        return true
    }

    /** Connection dropped mid-transfer: remove partial files (the Mac re-sends them next time). */
    fun abortAll() {
        for ((uri, out) in open.values) {
            runCatching { out.close() }
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
        open.clear(); names.clear()
    }
}

object WakeOnLan {
    /** Magic packet (6x 0xFF + 16x MAC) to the global broadcast and each address's /24 broadcast. */
    fun send(mac: String, addresses: List<String>) = thread(name = "macdesk-wol") {
        val macBytes = mac.split(":", "-").mapNotNull { it.toIntOrNull(16)?.toByte() }
        if (macBytes.size != 6) return@thread
        val packet = ByteArray(6) { 0xFF.toByte() } + List(16) { macBytes }.flatten()
        val targets = listOf("255.255.255.255") +
            addresses.filter { it.count { c -> c == '.' } == 3 }.map { it.substringBeforeLast('.') + ".255" }
        runCatching {
            DatagramSocket().use { s ->
                s.broadcast = true
                for (t in targets.distinct()) {
                    runCatching { s.send(DatagramPacket(packet, packet.size, InetAddress.getByName(t), 9)) }
                }
            }
        }
    }
}
