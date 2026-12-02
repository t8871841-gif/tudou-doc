package com.jarvis.app.command

import android.content.Context
import android.util.Log
import com.jarvis.app.asr.VoiceNoteTranscriber
import com.jarvis.app.net.LlmRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
* 第 112 批：语音纪要的整理流水线——转写 → 摘要 → 存备忘，在后台线程跑完，
* 结果走 onDone 回调（调用方自己转到主线程再动 UI）。
*
* 摘要走 LlmRegistry.chatClient()（CustomClient 适配）：自由文本短问答，
* 不走 taskClient——任务模型在 GLM 模式下只回 JSON 动作串、问不出摘要；
* chatClient 是注册表里的自由文本通道，CustomClient 内部按模式开关解析
* 聊天模型（GLM 模式 glm-4.7-flash / 自定义模式用户填的模型），不硬编码
* 任何一家提供方。摘要失败不丢转写：全文照样存成备忘，只报一句没摘要。
*
* 录音文件：成功转写后删掉（全文已存备忘，PCM 留着只占地方）；转写失败时
* 留着，调用方可以在日志里找到路径再试。
*/
object VoiceNoteProcessor {
private const val TAG = "VoiceNoteProcessor"

/** 摘要问模型的话：只输出“摘要 + 章节”两部分，不要多余的话。 */
private const val SUMMARY_SYSTEM =
"你是语音纪要的整理员。把下面这段语音转写整理成两部分，只输出这两部分，不要多余的话：\n" +
"第一行写“摘要：”加一句话概括整段话在说什么；\n" +
"然后写“章节：”，每条一行“- 标题：要点”，不超过 5 条，按说话顺序排。\n" +
"标题不要超过 8 个字。"

/** 送去摘要的转写上限：太长截断（全文照样存备忘，只摘要这部分）。 */
private const val SUMMARY_MAX_CHARS = 6000

/**
* 处理一段录音：转写 → 摘要 → 存备忘。onDone 在后台线程回调，内容是报给
* 用户的一句话（已存 / 没存及原因）。调用方负责转主线程、进对话、朗读。
* 任何一步抛异常都走 onDone 报失败，不让线程悄悄死掉、页卡在“正在转写…”。
*/
fun process(ctx: Context, pcmFile: File, onDone: (String) -> Unit) {
Thread({
var pcmDeleted = false
try {
val appCtx = ctx.applicationContext
val transcribed = VoiceNoteTranscriber.transcribe(appCtx, pcmFile)
val transcript = transcribed.getOrNull()
if (transcript.isNullOrBlank()) {
Log.w(TAG, "transcribe failed: ${transcribed.exceptionOrNull()?.message}")
onDone("这段录音没整理成：${transcribed.exceptionOrNull()?.message?: "转写失败"}，录音文件还在，下次再试")
return@Thread
}
// 转写成功就删录音文件（全文已进备忘）。
pcmDeleted = runCatching { pcmFile.delete() }.getOrDefault(false)
val summary = summarize(appCtx, transcript)
val (title, content) = buildMemo(transcript, summary)
val id = MemoCommands.insertMemo(appCtx, title, content)
val reply = if (summary!= null) {
val oneLine = summary.lines().firstOrNull { it.startsWith("摘要：")}
?.removePrefix("摘要：")?.trim().orEmpty()
"语音纪要已存成备忘「$title」（#$id）" +
if (oneLine.isNotEmpty()) "：$oneLine" else ""
} else {
"语音转写好了，摘要没生成（模型没回话），全文已存成备忘「$title」（#$id）"
}
onDone(reply)
} catch (t: Throwable) {
Log.w(TAG, "process failed", t)
// 录音文件只在转写成功后才删：走到这里时如果已删，就别再说“录音文件还在”。
val tail = if (pcmDeleted) "（转写已完成，录音文件已删）" else "，录音文件还在"
onDone("语音纪要没整理成：${t.message?: t.javaClass.simpleName}$tail")
}
}, "VoiceNoteProcess").apply { isDaemon = true; start()}
}

/**
* 调模型出摘要。chatClient.askOnce 是回调式，这里用闩锁等一次结果；
* askOnce 读超时 180 秒，闩锁等 200 秒，哪个先到算哪个。
*/
private fun summarize(ctx: Context, transcript: String): String? {
val input = transcript.take(SUMMARY_MAX_CHARS)
val latch = CountDownLatch(1)
val result = AtomicReference<String?>(null)
try {
LlmRegistry.chatClient().askOnce(
ctx, SUMMARY_SYSTEM, "以下是语音纪要的全文转写：\n$input", null,
isAlive = null,
onResult = { result.set(it); latch.countDown()},
onError = { Log.w(TAG, "summarize failed: $it"); latch.countDown()},
)
} catch (t: Throwable) {
Log.w(TAG, "summarize call failed", t)
return null
}
latch.await(200, TimeUnit.SECONDS)
return result.get()?.trim()?.takeIf { it.isNotEmpty()}
}

/**
* 拼备忘：标题取摘要第一行（去“摘要：”前缀，超 14 字截断），没有摘要时
* 取转写开头 14 字；正文是三段，摘要失败时只有全文。
*/
private fun buildMemo(transcript: String, summary: String?): Pair<String, String> {
val cleanTranscript = transcript.trim()
var title = ""
var summaryBlock = ""
if (!summary.isNullOrBlank()) {
val lines = summary.lines().map { it.trim()}.filter { it.isNotEmpty()}
val absLine = lines.firstOrNull { it.startsWith("摘要：")}?.removePrefix("摘要：")?.trim()
val chapterLines = lines.filter { it.startsWith("- ") || it.startsWith("• ")}
title = absLine.orEmpty()
val sb = StringBuilder()
if (!absLine.isNullOrBlank()) sb.append("【摘要】\n").append(absLine).append("\n")
if (chapterLines.isNotEmpty()) {
sb.append("\n【章节】\n").append(chapterLines.joinToString("\n")).append("\n")
}
summaryBlock = sb.toString().trim()
}
if (title.isBlank()) title = cleanTranscript.replace("\n", " ").take(14)
if (title.isBlank()) title = "语音纪要"
val content = StringBuilder()
if (summaryBlock.isNotEmpty()) content.append(summaryBlock).append("\n")
content.append("\n【全文】\n").append(cleanTranscript)
return title to content.toString()
}
}
