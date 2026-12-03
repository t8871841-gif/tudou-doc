package com.jarvis.app.local

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.jarvis.app.JarvisPrefs
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * 批五：端侧小模型（MediaPipe LLM Inference）。逻辑移植自旧 Flutter 版已验证的
 * LocalLlmBridge（tasks-genai 0.10.24，只吃 .task）：单线程串行加载/生成、模型由用户
 * 经系统文件选择器导入 filesDir/models，App 不内置、不联网下载。
 * 与旧桥的一处差别：maxTokens 旧桥强制 ≥1024，用户那颗 gemma3-tudou.task 上下文上限就是
 * 1024、超了会加载失败，故本版改为设置里可调（256..1024，默认 1024，Prefs 层再钳一次）。
 */
object LocalLlm {

    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    private var llm: LlmInference? = null
    private var loadedPath: String? = null
    private var loadedMaxTokens: Int = -1

    fun modelFile(ctx: Context): File? {
        val path = JarvisPrefs.getLocalLlmPath(ctx)
        if (path.isBlank()) return null
        return File(path).takeIf { it.exists() }
    }

    fun isReady(ctx: Context): Boolean = modelFile(ctx) != null

    fun statusText(ctx: Context): String {
        val f = modelFile(ctx) ?: return "未导入模型"
        val mb = f.length() / 1024.0 / 1024.0
        return "当前模型：${f.name}（${"%.0f".format(mb)} MB）"
    }

    // 第二梯队批六：给本地模型的记忆片段，字符数硬顶一个上限——即使调用方按 topN=2 要了精简版，
    // 单条记忆内容本身长度不受 MemoryService 控制（用户可以"记住："一大段话），这里再兜底
    // 截一刀，确保不会把 1024 token 的上下文预算大半吃掉在记忆片段上。
    private const val MEMORY_CONTEXT_MAX_CHARS = 150

    /**
     * 把用户的话套进 Gemma 指令模型的对话模板（jk-v11 真机教训：直喂原话会胡言乱语、复读数字串）。
     * 第二梯队批六新增 [memoryContext]：原来本地模型完全不带记忆注入（见本文件头部注释的
     * 历史说明），现在调用方可以传一份已经按 topN 精简过的记忆片段，这里再做一次字符数
     * 兜底截断后拼进提示词——这是本地模型第一次真正用上检索到的记忆，不再是空着问。
     */
    private fun buildPrompt(userText: String, memoryContext: String = ""): String {
        val memPart = if (memoryContext.isBlank()) "" else {
            val trimmed = memoryContext.trim().take(MEMORY_CONTEXT_MAX_CHARS)
            "\n\n$trimmed"
        }
        // 批九硬约束（与 CustomClient 同一条线）：本地模型同样不许编造实时信息。
        return "<start_of_turn>user\n你是 Jarvis，用户的个人助理。用中文简短回答，不要用列表、不要发表情。天气、气温、时间、新闻、价格这类实时信息你没有数据来源，查不到就明说查不到，绝对不要编造具体数值。$memPart\n\n$userText<end_of_turn>\n<start_of_turn>model\n"
    }

    /** 清洗模型输出：砍模板残留、截断复读、数字垃圾直接判失败（返回 null 让上层回退云端）。 */
    private fun cleanOutput(raw: String): String? {
        var s = raw
        for (marker in listOf("<end_of_turn>", "<start_of_turn>", "<eos>")) {
            val idx = s.indexOf(marker)
            if (idx >= 0) s = s.substring(0, idx)
        }
        s = s.trim()
        if (s.isBlank()) return null
        val junkRatio = s.count { it.isDigit() || it == '-' || it == ' ' }.toDouble() / s.length
        if (junkRatio > 0.6) return null
        return cutRepetition(s).takeIf { it.isNotBlank() }
    }

    /** 同一短片段连续重复 6 次以上视为复读机，在重复处截断。 */
    private fun cutRepetition(s: String): String {
        if (s.length < 24) return s
        for (unitLen in 4..12) {
            var i = 0
            while (i + unitLen * 6 <= s.length) {
                val unit = s.substring(i, i + unitLen)
                var count = 1
                var j = i + unitLen
                while (j + unitLen <= s.length && s.substring(j, j + unitLen) == unit) {
                    count++
                    j += unitLen
                }
                if (count >= 6) return s.substring(0, i + unitLen).trim()
                i++
            }
        }
        return s
    }

    /** 确保模型已加载（路径或 maxTokens 变了就重载）；返回 false 表示加载失败。调用方须已在 dispatcher 上。 */
    private fun ensureLoaded(ctx: Context, path: String, maxTokens: Int): Boolean {
        if (llm != null && loadedPath == path && loadedMaxTokens == maxTokens) return true
        try { llm?.close() } catch (_: Throwable) {}
        llm = null
        return try {
            val opts = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(path)
                .setMaxTokens(maxTokens)
                .build()
            llm = LlmInference.createFromOptions(ctx.applicationContext, opts)
            loadedPath = path
            loadedMaxTokens = maxTokens
            true
        } catch (_: Throwable) {
            loadedPath = null
            false
        }
    }

    /**
     * 确保已加载并生成；任何失败返回 null（上层据此回退云端），不在这里抛错或假装答了。
     * [memoryContext] 第二梯队批六新增，可选——不传就是原来的行为（空着问，不带记忆）。
     */
    suspend fun generate(ctx: Context, prompt: String, memoryContext: String = ""): String? = withContext(dispatcher) {
        val path = JarvisPrefs.getLocalLlmPath(ctx)
        if (path.isBlank() || !File(path).exists()) return@withContext null
        val maxTokens = JarvisPrefs.getLocalMaxTokens(ctx)
        try {
            if (!ensureLoaded(ctx, path, maxTokens)) return@withContext null
            llm!!.generateResponse(buildPrompt(prompt, memoryContext))?.let { cleanOutput(it) }
        } catch (_: Throwable) {
            try { llm?.close() } catch (_: Throwable) {}
            llm = null
            loadedPath = null
            null
        }
    }

    /**
     * 视觉问答（Gemma 3n 多模态）：暂不可用，固定返回 null，上层回退云端看屏。
     *
     * 2026-10-29 核实（tasks-genai 0.10.24 发布件字节码 + Google Maven）：旧写法调的三个 API 在该版本里都不存在——
     * 视觉开关不在 `LlmInferenceSessionOptions` 上，在 `GraphOptions.Builder.setEnableVisionModality`；
     * 建会话不是 `LlmInference.createSession`，是静态 `LlmInferenceSession.createFromOptions`；
     * `generateResponseAsync` 的回调是 `ProgressListener`（run(partial, done)），不是 lambda。
     * 且喂图要的 `MPImage` / `BitmapImageBuilder` 根本不在 tasks-genai 0.10.24 发布件里（66 个类，无 framework/image），
     * Google Maven 上也没有提供它们的 0.10.24 构件（tasks-core / tasks-vision 均 404；0.10.27 发布件同样没有）。
     * 恢复接线（等 MPImage 依赖解决后）：加载时 `LlmInferenceOptions.setMaxNumImages(1)`；
     * 会话用 `createFromOptions` + `GraphOptions.setEnableVisionModality(true)`；
     * `addImage(BitmapImageBuilder(bitmap).build())` 后 `generateResponseAsync(ProgressListener)`。
     * 在此之前不要恢复旧写法——编不过。文字路不受影响。
     */
    suspend fun generateWithImage(ctx: Context, prompt: String, bitmap: Bitmap): String? {
        return null
    }

    /** 视觉问答的模板：只套 Gemma 对话壳，不加文字路那段 Jarvis 人设（看屏提示词自带完整指令，勿冲突）。 */
    private fun buildVisionPrompt(prompt: String): String =
        "<start_of_turn>user\n$prompt<end_of_turn>\n<start_of_turn>model\n"

    fun unload() {
        try { llm?.close() } catch (_: Throwable) {}
        llm = null
        loadedPath = null
        loadedMaxTokens = -1
    }

    /** 把文件选择器选中的模型复制进 filesDir/models（文件名清洗），成功返回绝对路径。 */
    suspend fun importPicked(ctx: Context, uri: Uri): String? = withContext(dispatcher) {
        try {
            var name = "local_model.task"
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx) ?: name
            }
            val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val dir = File(ctx.filesDir, "models").apply { mkdirs() }
            val dest = File(dir, safe)
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { out -> input.copyTo(out, 1 shl 20) }
            } ?: throw IllegalStateException("无法读取所选文件")
            dest.absolutePath
        } catch (_: Throwable) {
            null
        }
    }

    /** 删除已导入的模型文件并清路径。 */
    fun deleteModel(ctx: Context): Boolean {
        unload()
        val f = modelFile(ctx)
        JarvisPrefs.setLocalLlmPath(ctx, "")
        return f?.delete() ?: true
    }

    // NPU 档已删（用户 2026-11-28 定），但 filesDir/npu/ 里的 3.16GB 模型文件还在手机上。
    // NPU 代码已全删，这里只剩删文件：npu 目录里只有 .litertlm 模型 + marker，整目录删干净没副作用。
    private const val NPU_DIR = "npu"

    fun npuResidualBytes(ctx: Context): Long {
        val dir = File(ctx.filesDir, NPU_DIR)
        if (!dir.exists()) return 0
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /** 删掉整个 filesDir/npu/，返回腾出的字节数（没有残留时返回 0）。 */
    fun deleteNpuResidual(ctx: Context): Long {
        val freed = npuResidualBytes(ctx)
        File(ctx.filesDir, NPU_DIR).deleteRecursively()
        return freed
    }
}
