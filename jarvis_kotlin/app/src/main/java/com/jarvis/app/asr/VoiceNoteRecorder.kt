package com.jarvis.app.asr

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream

/**
 * 第 112 批：语音纪要的录音器——只管“开麦 → 写 PCM 文件 → 停”，不管识别。
 *
 * 直接用 AudioRecord 录 16kHz 单声道 16bit PCM（与 OfflineAsr.SAMPLE_RATE
 * 一致），文件本身就是识别器要的格式，转写时不用解码、不用重采样，直接把
 * 文件按块喂给 OfflineAsr（见 VoiceNoteTranscriber）。录音源与
 * OfflineAsrSession 同款 VOICE_RECOGNITION（平台自带降噪，不另挂 AEC/NS，
 * Andee 实测挂了会 stall HAL）。
 *
 * 录音状态是对象级的单例：开始/停止只认这一份，录音页关了再开也能看到
 * 正在录（页重建不丢状态）。最长 10 分钟自动停——32KB/秒，10 分钟约 19MB，
 * 再长转写与摘要的等待都太久。
 */
object VoiceNoteRecorder {
    private const val TAG = "VoiceNoteRecorder"
    private const val SAMPLE_RATE = OfflineAsr.SAMPLE_RATE // 16000
    private const val CHUNK_BYTES = SAMPLE_RATE * 2 * 100 / 1000 // 100ms 一块
    private const val MAX_DURATION_MS = 10 * 60 * 1000L

    @Volatile
    private var recording = false

    @Volatile
    private var startedAt = 0L

    @Volatile
    private var lastLevel01 = 0f

    private var recordThread: Thread? = null
    private var recorder: AudioRecord? = null
    private var outFile: File? = null

    fun isRecording(): Boolean = recording
    fun level(): Float = lastLevel01
    fun elapsedMs(): Long = if (startedAt == 0L) 0 else SystemClock.uptimeMillis() - startedAt

    /**
     * 开始录音。返回 null = 已开始；非空 = 没录成的原因（权限/开麦失败）。
     * onLevel 在录音线程回调，调用方自己转到主线程再动 UI。
     */
    fun start(ctx: Context, onLevel: (Float) -> Unit): String? {
        if (recording) return "已经在录了"
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return "缺少录音权限"
        }
        val dir = File(ctx.filesDir, "voicenotes").apply { mkdirs() }
        val file = File(dir, "voicenote-${System.currentTimeMillis()}.pcm")
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return "麦克风不可用（getMinBufferSize=$minBuf）"
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, CHUNK_BYTES * 4),
            )
        } catch (e: Exception) {
            return "麦克风打开失败：${e.message}"
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            return "麦克风打开失败（state=${rec.state}）"
        }
        // startRecording 放在调用线程做：开麦失败（被别的 App 占着）要立刻报给
        // 调用方，别等录音线程死了才发现；读循环里只读不写状态。
        try {
            rec.startRecording()
        } catch (e: Exception) {
            runCatching { rec.release() }
            return "麦克风开始录音失败：${e.message}"
        }
        recorder = rec
        outFile = file
        startedAt = SystemClock.uptimeMillis()
        lastLevel01 = 0f
        recording = true
        val t = Thread({
            try {
                FileOutputStream(file).use { out ->
                    val buf = ByteArray(CHUNK_BYTES)
                    while (recording) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n <= 0) {
                            Log.w(TAG, "capture read returned $n — stopping")
                            break
                        }
                        out.write(buf, 0, n)
                        lastLevel01 = (frameRms(buf, n) / 4000f).coerceIn(0f, 1f)
                        onLevel(lastLevel01)
                        if (SystemClock.uptimeMillis() - startedAt >= MAX_DURATION_MS) {
                            Log.i(TAG, "hit ${MAX_DURATION_MS}ms ceiling — auto-stop")
                            break
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "capture failed", t)
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                try { rec.release() } catch (_: Exception) {}
                recording = false
                lastLevel01 = 0f
            }
        }, "VoiceNoteRecord").apply { isDaemon = true }
        recordThread = t
        t.start()
        return null
    }

    /**
     * 停录，返回录好的 PCM 文件；没在录、或文件为空时返回 null。
     * read() 是阻塞的但 100ms 一块就会回来，join 最多等 3 秒，不会卡住调用方。
     */
    fun stop(): File? {
        if (!recording && recordThread == null) return null
        recording = false
        try { recordThread?.join(3000) } catch (_: InterruptedException) {}
        recordThread = null
        recorder = null
        val f = outFile
        outFile = null
        if (f == null || !f.exists() || f.length() == 0L) {
            f?.delete()
            return null
        }
        return f
    }

    /** 一块 PCM 的真均方根（OfflineAsrSession.frameRms 同款算法）。 */
    private fun frameRms(pcm: ByteArray, len: Int): Float {
        val samples = len / 2
        if (samples == 0) return 0f
        var sum = 0.0
        for (i in 0 until samples) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val s = (hi shl 8) or lo
            sum += s.toDouble() * s
        }
        return kotlin.math.sqrt(sum / samples).toFloat()
    }
}
