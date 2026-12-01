package app.noisecut.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import app.noisecut.agent.NoiseAgent
import kotlin.math.sqrt

/** Jalur nyata: perangkat input -> AudioRecord -> Pipeline -> AudioTrack -> perangkat output. */
class AudioEngine(
    private val ctx: Context,
    val agent: NoiseAgent,
    private val onLevels: (inRms: Float, outRms: Float) -> Unit
) {
    @Volatile var bypass = false
    @Volatile var inputDeviceId: Int? = null // null = pilihan Android
    @Volatile var outputDeviceId: Int? = null // null = pilihan Android
    @Volatile var info = ""
        private set
    @Volatile var latencyMs = 0f
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile private var running = false
    @Volatile private var activeRecord: AudioRecord? = null
    private var thread: Thread? = null

    fun inputDevices(): List<AudioDeviceInfo> = ctx.getSystemService(AudioManager::class.java)
        .getDevices(AudioManager.GET_DEVICES_INPUTS).toList()

    fun outputDevices(): List<AudioDeviceInfo> = ctx.getSystemService(AudioManager::class.java)
        .getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()

    fun bluetoothOutput(): Boolean = outputDevices().any {
        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
    }

    @Synchronized fun start() {
        if (running) return
        running = true
        lastError = null
        thread = Thread({
            try { loop() }
            catch (t: Throwable) { lastError = "${t.javaClass.simpleName}: ${t.message ?: "galat audio"}" }
            finally { activeRecord = null; running = false }
        }, "noisecut-audio").also { it.start() }
    }

    @Synchronized fun stop() {
        running = false
        try { activeRecord?.stop() } catch (_: Exception) { }
        val t = thread
        if (t != null && t !== Thread.currentThread()) t.join(1500)
        if (t?.isAlive != true) thread = null
    }

    private fun deviceName(d: AudioDeviceInfo?): String = d?.productName?.toString()?.takeIf { it.isNotBlank() } ?: "otomatis"

    @SuppressLint("MissingPermission")
    private fun openRecord(rates: List<Int>, bytesFor: (Int) -> Int): Pair<AudioRecord, Pair<Int, String>> {
        val sources = listOf(
            MediaRecorder.AudioSource.MIC to "MIC",
            MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED",
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION"
        )
        var last: String? = null
        for (rate in rates.distinct()) {
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) { last = "sample rate input $rate tidak didukung ($min)"; continue }
            for ((src, name) in sources) {
                val rec = try {
                    AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, bytesFor(rate)))
                } catch (e: Exception) { last = e.message; null }
                if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                    val wanted = inputDeviceId?.let { id -> inputDevices().firstOrNull { it.id == id } }
                    if (wanted != null && !rec.setPreferredDevice(wanted)) info = "Peringatan: rute mic pilihan ditolak; memakai rute Android."
                    return rec to (rate to name)
                }
                rec?.release()
            }
        }
        throw IllegalStateException(last ?: "AudioRecord gagal dibuka pada semua sample rate")
    }

    private fun writeFully(track: AudioTrack, data: ShortArray, count: Int) {
        var offset = 0
        while (offset < count && running) {
            val n = track.write(data, offset, count - offset, AudioTrack.WRITE_BLOCKING)
            if (n < 0) throw IllegalStateException("AudioTrack.write error $n")
            if (n == 0) Thread.yield() else offset += n
        }
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val am = ctx.getSystemService(AudioManager::class.java)
        val nativeRate = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
        val rates = listOf(nativeRate, 48000, 44100, 32000, 16000).distinct().filter {
            AudioTrack.getMinBufferSize(it, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0
        }
        if (rates.isEmpty()) throw IllegalStateException("Tidak ada sample rate audio yang didukung untuk input/output")
        val burst = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull()?.takeIf { it > 0 } ?: 192
        // Ukuran sementara untuk membuka recorder; sesudah rate diketahui hop disesuaikan.
        val (rec, opened) = openRecord(rates) { maxOf(4096, it / 10 * 2) }
        activeRecord = rec
        val rate = opened.first
        val srcName = opened.second
        val pipe = Pipeline(rate, agent)
        val hop = pipe.hopSize
        val minPlay = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minPlay <= 0) { rec.release(); activeRecord = null; throw IllegalStateException("AudioTrack tidak mendukung $rate Hz ($minPlay)") }
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(minPlay, (hop + burst * 2) * 2))
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) { rec.release(); throw IllegalStateException("AudioTrack tidak berhasil diinisialisasi") }
        try {
            val wantedOut = outputDeviceId?.let { id -> outputDevices().firstOrNull { it.id == id } }
            val outAccepted = wantedOut == null || track.setPreferredDevice(wantedOut)
            val inRoute = rec.routedDevice
            val outRoute = track.routedDevice

            var outFrames = ((hop + burst + burst - 1) / burst) * burst
            outFrames = track.setBufferSizeInFrames(outFrames).takeIf { it > 0 } ?: outFrames
            val maxOutFrames = outFrames + burst * 6
            var underruns = track.underrunCount
            val ring = ShortArray(hop * 16)
            var rHead = 0; var rCount = 0
            val chunk = ShortArray(maxOf(hop * 4, burst * 2))
            val maxBacklog = hop * 2 + burst
            var dropped = 0L
            val f = FloatArray(hop); val outPcm = ShortArray(hop)
            var lvIn = 0f; var lvOut = 0f; var lvN = 0
            val uiEvery = maxOf(1, rate / hop / 15)
            var tick = 0
            pipe.bypass = bypass
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IllegalStateException("Mic tidak masuk status RECORDING")
            track.play()
            try {
                while (running) {
                    var r = rec.read(chunk, 0, minOf(burst, chunk.size), AudioRecord.READ_BLOCKING)
                    if (r < 0) { if (!running) break else throw IllegalStateException("AudioRecord.read error $r") }
                    if (r == 0) continue
                    while (r > 0) {
                        for (i in 0 until r) {
                            if (rCount < ring.size) { ring[(rHead + rCount) % ring.size] = chunk[i]; rCount++ }
                            else { ring[rHead] = chunk[i]; rHead = (rHead + 1) % ring.size }
                        }
                        r = rec.read(chunk, 0, chunk.size, AudioRecord.READ_NON_BLOCKING)
                        if (r < 0) { if (!running) break else throw IllegalStateException("AudioRecord.read non-blocking error $r") }
                    }
                    if (rCount > maxBacklog) {
                        val drop = rCount - hop
                        rHead = (rHead + drop) % ring.size; rCount -= drop; dropped += drop
                    }
                    while (rCount >= hop && running) {
                        for (i in 0 until hop) f[i] = ring[(rHead + i) % ring.size] / 32768f
                        rHead = (rHead + hop) % ring.size; rCount -= hop
                        pipe.bypass = bypass
                        val processed = pipe.process(f)
                        var si = 0f; var so = 0f
                        for (i in 0 until hop) {
                            val y = processed[i].coerceIn(-1f, 1f)
                            outPcm[i] = (y * 32767f).toInt().toShort()
                            si += f[i] * f[i]; so += y * y
                        }
                        writeFully(track, outPcm, hop)
                        lvIn += si / hop; lvOut += so / hop; lvN++
                        if (++tick % uiEvery == 0) {
                            if (lvN > 0) onLevels(sqrt(lvIn / lvN), sqrt(lvOut / lvN))
                            lvIn = 0f; lvOut = 0f; lvN = 0
                            val u = track.underrunCount
                            if (u > underruns && outFrames < maxOutFrames) {
                                outFrames = track.setBufferSizeInFrames(outFrames + burst).takeIf { it > 0 } ?: (outFrames + burst)
                            }
                            underruns = u
                            latencyMs = (pipe.latencySamples + outFrames + rCount + burst) * 1000f / rate
                            val actualIn = rec.routedDevice ?: inRoute
                            val actualOut = track.routedDevice ?: outRoute
                            info = "%d Hz · mic %s (%s) · keluar %s · buffer %d · underrun %d · sampel dibuang %d%s".format(
                                rate, srcName, deviceName(actualIn), deviceName(actualOut), outFrames, underruns, dropped,
                                if (!outAccepted) " · rute output pilihan ditolak" else "")
                        }
                    }
                }
            } finally {
                try { if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop() } catch (_: Exception) { }
                try { track.pause() } catch (_: Exception) { }
                try { track.flush() } catch (_: Exception) { }
            }
        } finally {
            activeRecord = null
            rec.release()
            track.release()
        }
    }
}
