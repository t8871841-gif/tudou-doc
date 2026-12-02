package com.jarvis.app.command

import android.content.Context
import com.jarvis.app.memory.MemoItem
import com.jarvis.app.memory.MemoryDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
* 第 118 批：FoneClaw 语音备忘工具的执行器（voice_memo_* 两个，目录 1:1）。
*
* 读/改的是第 112 批语音纪要存下来的备忘（jarvis_memos）：内容是
* 【摘要】【章节】【全文】三段式，录音转写在【全文】里。语音备忘就
* 是这类备忘——按内容里有【全文】认，不靠标签（VoiceNoteProcessor
* 存的时候 tags 就是空的）。
*
* 目录的模型比 Jarvis 的备忘细（句子、说话人、章节、关键点、待办、地点
* 都有索引），Jarvis 的备忘是扁平文本，所以如实映射：
* - 读：返回摘要、带序号的章节、全文（截 3000 字，注总字数），以及
* 修订号（= 备忘的 updatedAt，模型改之前原样传回）。
* - 改：summary 换、keyPoints 换、actionItems 换、
* navigationPlaces 换；chapterEdits 按 1 起的章节序号逐条改。
* 修订号对不上就报冲突、不覆盖（目录原话：先重读再合）。说话人、
* 句子级逐句改 Jarvis 没有——工具描述里明说，不装作有。
* - 音频本身不动：改的是整理后的文字，不重转写录音。
*/
object VoiceMemoCommands {

private const val H_SUMMARY = "\u3010\u6458\u8981\u3011"
private const val H_CHAPTERS = "\u3010\u7ae0\u8282\u3011"
private const val H_TRANSCRIPT = "\u3010\u5168\u6587\u3011"
private const val H_TODO = "\u3010\u5f85\u529e\u3011"
private const val H_PLACES = "\u3010\u5730\u70b9\u3011"
private val SECTIONS = listOf(H_SUMMARY, H_CHAPTERS, H_TRANSCRIPT, H_TODO, H_PLACES)

private fun dao(ctx: Context) = MemoryDatabase.getDatabase(ctx).memoDao()

private fun fmtTime(ms: Long): String =
SimpleDateFormat("M月d日 HH:mm", Locale.US).format(Date(ms))

/** 是语音备忘（语音纪要存下来的格式），还是普通手写备忘。 */
private fun isVoiceMemo(m: MemoItem): Boolean = H_TRANSCRIPT in m.content

/** 按【】段头拆段；没头的行归到上一段。 */
private fun splitSections(content: String): LinkedHashMap<String, ArrayList<String>> {
val out = LinkedHashMap<String, ArrayList<String>>()
var cur: String? = null
for (line in content.lines()) {
val t = line.trim()
if (t in SECTIONS) {
cur = t
out.getOrPut(t) { ArrayList()}
} else if (t.isNotEmpty() && cur!= null) {
out.getOrPut(cur) { ArrayList()}.add(t)
}
}
return out
}

private fun joinSections(sections: Map<String, List<String>>): String {
val sb = StringBuilder()
for (h in SECTIONS) {
val lines = sections[h].orEmpty()
if (lines.isEmpty()) continue
if (sb.isNotEmpty()) sb.append("\n")
sb.append(h).append("\n").append(lines.joinToString("\n")).append("\n")
}
return sb.toString().trim()
}

private fun latestVoiceMemo(ctx: Context): MemoItem? {
val all = runBlocking { dao(ctx).listMemos("all", 50)}
return all.firstOrNull { it.status!= "archived" && isVoiceMemo(it)}
}

private fun parseStringArray(raw: String, what: String): Pair<List<String>?, String?> {
val t = raw.trim()
if (t.isEmpty()) return null to null
return try {
val arr = JSONArray(t)
val out = ArrayList<String>()
for (i in 0 until arr.length()) {
val s = arr.opt(i)?.toString().orEmpty().trim()
if (s.isNotEmpty()) out.add(s)
}
out to null
} catch (_: Exception) {
null to "$what 解析失败：要 JSON 数组字符串，如 [\"第一条\", \"第二条\"]"
}
}

// ---------- voice_memo_read ----------

/** 读最近一条语音备忘（或指定 id 的那条）：摘要、章节、全文与修订号。 */
fun readVoiceMemo(ctx: Context, memoId: Long): String {
val memo = if (memoId > 0) {
runBlocking { dao(ctx).getMemoById(memoId)}
?: return "没有 id 是 $memoId 的备忘"
} else {
latestVoiceMemo(ctx)?: return "还没有语音备忘（语音纪要功能先录一段，才有可读的语音备忘）"
}
if (!isVoiceMemo(memo)) {
return "[#${memo.id}]「${memo.title}」不是语音备忘（它是手写备忘，没有转写全文），voice_memo_read 只读语音纪要存下来的备忘"
}
val sections = splitSections(memo.content)
val summary = sections[H_SUMMARY].orEmpty().joinToString("\n")
val chapters = sections[H_CHAPTERS].orEmpty()
val transcript = sections[H_TRANSCRIPT].orEmpty().joinToString("\n")
val sb = StringBuilder()
sb.append("语音备忘 [#${memo.id}]「${memo.title}」（${fmtTime(memo.updatedAt)}，修订号 ${memo.updatedAt}）\n")
if (summary.isNotEmpty()) sb.append("摘要：$summary\n")
if (chapters.isNotEmpty()) {
sb.append("章节：\n")
chapters.forEachIndexed { i, c -> sb.append("${i + 1}. $c\n")}
}
val todo = sections[H_TODO].orEmpty()
if (todo.isNotEmpty()) sb.append("待办：\n").append(todo.joinToString("\n") { "- $it"}).append("\n")
val places = sections[H_PLACES].orEmpty()
if (places.isNotEmpty()) sb.append("地点：\n").append(places.joinToString("\n") { "- $it"}).append("\n")
sb.append("全文（共 ${transcript.length} 字）：\n")
sb.append(transcript.take(3000))
if (transcript.length > 3000) sb.append("\n……（全文太长，只显示了前 3000 字）")
sb.append("\n改之前先记好修订号 ${memo.updatedAt}：voice_memo_update 要原样传回，对不上会报冲突。")
sb.append("\n注意：Jarvis 不做说话人区分，句子也没有单独的索引，改章节用 chapterEdits 按序号改。")
return sb.toString()
}

// ---------- voice_memo_update ----------

/**
* 改一条语音备忘：revision 必须跟读到的修订号一致；summary 换、
* keyPoints 换、actionItems 换、navigationPlaces 换
* 、chapterEdits 按章节序号逐条改；不传的段不动。
*/
fun updateVoiceMemo(
ctx: Context,
memoId: Long,
revision: Long,
summary: String,
keyPoints: String,
actionItems: String,
navigationPlaces: String,
chapterEdits: String,
): String {
val memo = if (memoId > 0) {
runBlocking { dao(ctx).getMemoById(memoId)}
?: return "没有 id 是 $memoId 的备忘"
} else {
latestVoiceMemo(ctx)?: return "还没有语音备忘，没什么可改的"
}
if (!isVoiceMemo(memo)) {
return "[#${memo.id}]「${memo.title}」不是语音备忘，改不了"
}
if (revision <= 0) return "voice_memo_update 需要 revision（voice_memo_read 返回的修订号，原样传回）"
if (revision!= memo.updatedAt) {
return "修订号对不上：你传的是 $revision，现在是 ${memo.updatedAt}——先 voice_memo_read 重读，再合进去改，不要直接覆盖"
}
val (keys, keysErr) = parseStringArray(keyPoints, "keyPoints")
if (keysErr!= null) return keysErr
val (actions, actionsErr) = parseStringArray(actionItems, "actionItems")
if (actionsErr!= null) return actionsErr
val (places, placesErr) = parseStringArray(navigationPlaces, "navigationPlaces")
if (placesErr!= null) return placesErr
val sections = splitSections(memo.content)
if (summary.trim().isNotEmpty()) {
sections[H_SUMMARY] = ArrayList(listOf(summary.trim()))
}
if (keys!= null) {
sections[H_CHAPTERS] = ArrayList(keys.map { if (it.startsWith("- ") || it.startsWith("• ")) it else "- $it"})
}
if (chapterEdits.trim().isNotEmpty()) {
val edits = try {
JSONArray(chapterEdits.trim())
} catch (_: Exception) {
return "chapterEdits 解析失败：要 JSON 数组，如 [{\"index\": 2, \"text\": \"新内容\"}]"
}
val current = sections[H_CHAPTERS]?.toMutableList() ?: ArrayList()
for (i in 0 until edits.length()) {
val e = edits.optJSONObject(i)
?: return "chapterEdits 第 ${i + 1} 条不是对象，格式是 {\"index\": 序号, \"text\": \"新内容\"}"
val idx = e.optInt("index", 0)
val text = e.optString("text").trim()
if (idx < 1 || idx > current.size) {
return "chapterEdits 第 ${i + 1} 条的 index 不对：章节现在只有 ${current.size} 条，你给的是 $idx"
}
if (text.isEmpty()) return "chapterEdits 第 ${i + 1} 条的 text 是空的"
val old = current[idx - 1]
val prefix = if (old.startsWith("- ")) "- " else if (old.startsWith("• ")) "• " else ""
current[idx - 1] = prefix + text
}
sections[H_CHAPTERS] = ArrayList(current)
}
if (actions!= null) {
sections[H_TODO] = ArrayList(actions.map { if (it.startsWith("- ")) it else "- $it"})
}
if (places!= null) {
sections[H_PLACES] = ArrayList(places.map { if (it.startsWith("- ")) it else "- $it"})
}
val now = System.currentTimeMillis()
runBlocking {
dao(ctx).updateMemo(memo.copy(content = joinSections(sections), updatedAt = now))
}
return "语音备忘 [#${memo.id}] 已更新，新修订号 $now（改的是整理后的文字，录音本身没动，也没重转写）"
}
}
