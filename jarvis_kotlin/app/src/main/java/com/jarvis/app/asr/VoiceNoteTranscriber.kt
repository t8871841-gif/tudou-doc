package com.jarvis.app.asr

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 第 112 批：语音纪要的转写——把录好的 PCM 文件喂给离线识别器。
 *
 * OfflineAsr 本身没有“转写文件”的接口（只有流式 sendAudio），但流式识别器
 * 不在乎 PCM 是实时来的还是文件里来的：这里直接把文件按 100ms 一块喂给
 * 一个新 OfflineAsr 实例，最后一块发 isLast，等 onFinal。16kHz 单声道
 * 16bit PCM 是 VoiceNoteRecorder 直接录出来的格式，不用解码、不用重采样。
 *
 * 超时按录音时长算：时长 + 120 秒，夹在 60 秒到 300 秒之间。模型首次使用
 * 要先下载约 190MB（prepareModelDir 在 start() 里做），120 秒的余量就是
 * 给这个的；真超了就报超时，文件留着（调用方决定删不删）。
 */
object VoiceNoteTranscriber {
    private const val TAG = "VoiceNoteTranscriber"
    private const val CHUNK_BYTES = OfflineAsr.SAMPLE_RATE * 2 * 100 / 1000 // 100ms 一块

    /** 转写一个 PCM 文件。成功 Result 里是全文；失败 Result 里是原因。 */
    fun transcribe(ctx: Context, pcmFile: File): Result<String> {
        if (!pcmFile.exists() || pcmFile.length() == 0L) {
            return Result.failure(IllegalStateException("录音文件是空的"))
        }
        // 16kHz 16bit 单声道 = 每毫秒 32 字节。
        val durationMs = pcmFile.length() / 32
        val timeoutMs = (durationMs + 120_000L).coerceIn(60_000L, 300_000L)
        val latch = CountDownLatch(1)
        val finalText = AtomicReference<String?>(null)
        val errorText = AtomicReference<String?>(null)
        val engine = OfflineAsr(object : AsrEngine.Listener {
            override fun onPartial(text: String) {}
            override fun onFinal(text: String) {
                finalText.set(text)
                latch.countDown()
            }

            override fun onError(msg: String) {
                errorText.set(msg)
                latch.countDown()
            }

            override fun onClosed() {}
        }, ctx.applicationContext)
        return try {
            engine.start(OfflineAsr.SAMPLE_RATE, 1)
            FileInputStream(pcmFile).use { input ->
                val buf = ByteArray(CHUNK_BYTES)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    engine.sendAudio(if (n == buf.size) buf else buf.copyOf(n), false)
                }
            }
            engine.sendAudio(ByteArray(0), true)
            val done = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            if (!done) {
                Result.failure(IllegalStateException("转写超时（${timeoutMs / 1000} 秒没出结果）"))
            } else if (errorText.get() != null) {
                Result.failure(IllegalStateException(errorText.get()))
            } else {
                val text = finalText.get().orEmpty().trim()
                if (text.isEmpty()) Result.failure(IllegalStateException("录音里没听到说话声"))
                else Result.success(text)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "transcribe failed", t)
            Result.failure(IllegalStateException("转写失败：${t.message ?: t.javaClass.simpleName}"))
        } finally {
            runCatching { engine.close() }
        }
    }
}
