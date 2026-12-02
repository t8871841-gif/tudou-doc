package com.jarvis.app.command

import android.content.Context
import com.jarvis.app.memory.MemoryDatabase
import com.jarvis.app.memory.MemoryDomain
import com.jarvis.app.memory.MemoryItem
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Locale

/**
* 第 118 批：FoneClaw 记忆工具的执行器（memory_* 四个，目录 1:1）。
*
* 直接写 Jarvis 现成的长期记忆库（jarvis_memories，MemoryItem）——大脑
* 本来就从这里取记忆注入提示词（MemoryService.getInjectableMemories，
* JarvisAgent / MainActivity 里调），所以工具存进去的不是死数据，下次
* 对话大脑就能用上。不是另起一套。
*
* 条目模型（MemoryItem 原样）：domain（PROFILE 画像 / PREFERENCE 偏好 /
* FACT 事实 / GENERAL 通用）、content、source（STATED 用户明说，权重高、
* 永久保留）、importance、expiresAt（null = 永久）。FoneClaw 的
* relationship_context 没有单独字段：contactQuery + relationshipRole
* 拼进 content 开头（【与联系人/角色的关系】），这样大脑读到时关系还在。
*
* memory_batch：1–32 条改动一个事务（MemoryDao.applyBatch），调用方先
* 校验（目标存在、每个目标只用一次），再执行；最后报总数（Jarvis 的
* 记忆库没有硬性容量上限，注入时只取最相关的 8 条，所以容量检查就是
* 报总数，不编一个上限出来）。
*/
object MemoryCommands {

private const val MAX_BATCH = 32

private fun dao(ctx: Context) = MemoryDatabase.getDatabase(ctx).memoryDao()

private fun parseExpiresAt(raw: String): Long? {
val t = raw.trim()
if (t.isEmpty()) return null
t.toLongOrNull()?.let { if (it > 0) return it}
for (f in arrayOf("yyyy-MM-dd HH:mm", "yyyy-MM-dd")) {
runCatching {
val sdf = SimpleDateFormat(f, Locale.US)
sdf.isLenient = false
return sdf.parse(t)?.time
}
}
return -1L // 调用方认出来：解析失败。
}

private fun domainOf(kind: String): MemoryDomain = when (kind.trim().lowercase(Locale.US)) {
"fact" -> MemoryDomain.FACT
"preference" -> MemoryDomain.PREFERENCE
"profile" -> MemoryDomain.PROFILE
"relationship_context" -> MemoryDomain.PROFILE
else -> MemoryDomain.GENERAL
}

/** 关系条目：联系人 + 角色拼进 content 开头，关系本身留在库里。 */
private fun composeContent(
content: String,
kind: String,
contactQuery: String,
relationshipRole: String,
): String {
if (kind.trim().lowercase(Locale.US)!= "relationship_context") return content
val who = contactQuery.trim()
val role = relationshipRole.trim()
val head = if (role.isEmpty()) "\u3010\u4e0e${who}\u7684\u5173\u7cfb\u3011" else "\u3010\u4e0e${who}\u7684\u5173\u7cfb\uff08$role\uff09\u3011"
return "$head$content"
}

private fun oneLine(m: MemoryItem): String {
val exp = m.expiresAt?.let {
"，有效期到 " + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date(it))
}.orEmpty()
return "[#${m.id}] ${m.content}（${m.domain}$exp）"
}

// ---------- memory_add ----------

/** 记一条新记忆：用户明说的（source=STATED，重要度 2，默认永久保留）。 */
fun addMemory(
ctx: Context,
content: String,
kind: String,
contactQuery: String,
relationshipRole: String,
expiresAt: String,
): String {
val c = content.trim()
if (c.isEmpty()) return "memory_add 需要 content（要记的内容）"
val k = kind.trim().lowercase(Locale.US)
if (k == "relationship_context" && contactQuery.trim().isEmpty()) {
return "relationship_context 的记忆要给 contactQuery（联系人是谁）"
}
val exp = parseExpiresAt(expiresAt)
if (exp == -1L) return "expiresAt 看不懂：写 yyyy-MM-dd（如 2027-06-01）或毫秒时间戳，不写就是永久保留"
val stored = composeContent(c, k, contactQuery, relationshipRole)
val id = runBlocking {
dao(ctx).insertMemory(
MemoryItem(
domain = domainOf(k).name,
content = stored,
source = "STATED",
importance = 2,
expiresAt = exp,
)
)
}
return "已记住 [#$id]：$stored"
}

// ---------- memory_remove ----------

/** 删一条记忆（按 id，只删这一条）。 */
fun removeMemory(ctx: Context, id: Long): String {
if (id <= 0) return "memory_remove 需要 id（记忆条目的 [#数字]）"
val exists = runBlocking { dao(ctx).getAllMemories().any { it.id == id}}
if (!exists) return "没有 [#$id] 这条记忆（先用 memory 的方式查一下有哪些——记忆没有单独的列表工具，大脑注入时按相关性取）"
runBlocking { dao(ctx).deleteMemoryById(id)}
return "已删除 [#$id] 的记忆"
}

// ---------- memory_replace ----------

/**
* 整条替换：内容全文更新；kind/contact/role 不给就沿用旧条目的分域，
* expiresAt 与 clearExpiry 都不给就保留旧的有效期。
*/
fun replaceMemory(
ctx: Context,
id: Long,
content: String,
kind: String,
contactQuery: String,
relationshipRole: String,
expiresAt: String,
clearExpiry: Boolean,
): String {
if (id <= 0) return "memory_replace 需要 id（记忆条目的 [#数字]）"
val c = content.trim()
if (c.isEmpty()) return "memory_replace 需要 content（替换后的全文）"
val old = runBlocking { dao(ctx).getAllMemories().firstOrNull { it.id == id}}
?: return "没有 [#$id] 这条记忆，替换不了"
val k = kind.trim().lowercase(Locale.US)
if (k == "relationship_context" && contactQuery.trim().isEmpty()) {
return "relationship_context 的记忆要给 contactQuery（联系人是谁）"
}
val exp = parseExpiresAt(expiresAt)
if (exp == -1L) return "expiresAt 看不懂：写 yyyy-MM-dd（如 2027-06-01）或毫秒时间戳，不写就保留旧的有效期"
val newExpiresAt = when {
clearExpiry -> null
exp!= null -> exp
else -> old.expiresAt
}
val domain = if (k.isEmpty()) old.domain else domainOf(k).name
val stored = if (k.isEmpty()) c else composeContent(c, k, contactQuery, relationshipRole)
runBlocking {
dao(ctx).insertMemory(
old.copy(
domain = domain,
content = stored,
expiresAt = newExpiresAt,
timestamp = System.currentTimeMillis(),
)
)
}
return "已替换 [#$id] 的记忆：$stored"
}

// ---------- memory_batch ----------

/**
* 一批改动（1–32 条）一个事务：operations 是 JSON 数组，每条
* {op: add|remove|replace, id?, content?, kind?, contactQuery?,
* relationshipRole?, expiresAt?, clearExpiry?}。先全校验再执行；
* 每个目标 id 最多用一次；add 的 content 与 replace 的 content 不能为空。
*/
fun batchMemories(ctx: Context, changesJson: String): String {
val raw = changesJson.trim()
if (raw.isEmpty()) return "memory_batch 需要 operations（1–32 条改动的 JSON 数组）"
val arr = try {
JSONArray(raw)
} catch (_: Exception) {
return "memory_batch 的 operations 解析失败：要 JSON 数组，如 [{\"op\": \"add\", \"content\": \"...\"}]"
}
if (arr.length() == 0 || arr.length() > MAX_BATCH) {
return "memory_batch 一次 1–32 条改动，你给了 ${arr.length()} 条"
}
val all = runBlocking { dao(ctx).getAllMemories()}
val byId = all.associateBy { it.id}
val usedTargets = HashSet<Long>()
val inserts = ArrayList<MemoryItem>()
val removes = ArrayList<Long>()
val applied = ArrayList<String>()
for (i in 0 until arr.length()) {
val ch = arr.optJSONObject(i)
?: return "第 ${i + 1} 条改动不是对象，每条都要是 {op,...}"
val op = ch.optString("op").trim().lowercase(Locale.US)
when (op) {
"add" -> {
val c = ch.optString("content").trim()
if (c.isEmpty()) return "第 ${i + 1} 条（add）没有 content"
val k = ch.optString("kind").trim().lowercase(Locale.US)
if (k == "relationship_context" && ch.optString("contactQuery").trim().isEmpty()) {
return "第 ${i + 1} 条（add，relationship_context）没有 contactQuery"
}
val exp = parseExpiresAt(ch.optString("expiresAt"))
if (exp == -1L) return "第 ${i + 1} 条（add）的 expiresAt 看不懂：写 yyyy-MM-dd 或毫秒时间戳"
inserts.add(
MemoryItem(
domain = domainOf(k).name,
content = composeContent(c, k, ch.optString("contactQuery"), ch.optString("relationshipRole")),
source = "STATED",
importance = 2,
expiresAt = exp,
)
)
applied.add("新增：${c.take(40)}")
}
"remove" -> {
val id = ch.optLong("id", 0L)
if (id <= 0) return "第 ${i + 1} 条（remove）没有 id"
if (!usedTargets.add(id)) return "第 ${i + 1} 条的 [#$id] 在这一批里已经改过一次，一个目标只能改一次"
if (id!in byId) return "第 ${i + 1} 条（remove）：没有 [#$id] 这条记忆"
removes.add(id)
applied.add("删除 [#$id]")
}
"replace" -> {
val id = ch.optLong("id", 0L)
if (id <= 0) return "第 ${i + 1} 条（replace）没有 id"
if (!usedTargets.add(id)) return "第 ${i + 1} 条的 [#$id] 在这一批里已经改过一次，一个目标只能改一次"
val old = byId[id]?: return "第 ${i + 1} 条（replace）：没有 [#$id] 这条记忆"
val c = ch.optString("content").trim()
if (c.isEmpty()) return "第 ${i + 1} 条（replace）没有 content（要替换后的全文）"
val k = ch.optString("kind").trim().lowercase(Locale.US)
if (k == "relationship_context" && ch.optString("contactQuery").trim().isEmpty()) {
return "第 ${i + 1} 条（replace，relationship_context）没有 contactQuery"
}
val exp = parseExpiresAt(ch.optString("expiresAt"))
if (exp == -1L) return "第 ${i + 1} 条（replace）的 expiresAt 看不懂：写 yyyy-MM-dd 或毫秒时间戳"
val newExpiresAt = when {
ch.optBoolean("clearExpiry", false) -> null
exp!= null -> exp
else -> old.expiresAt
}
val domain = if (k.isEmpty()) old.domain else domainOf(k).name
val stored = if (k.isEmpty()) c else composeContent(c, k, ch.optString("contactQuery"), ch.optString("relationshipRole"))
inserts.add(
old.copy(
domain = domain,
content = stored,
expiresAt = newExpiresAt,
timestamp = System.currentTimeMillis(),
)
)
applied.add("替换 [#$id]")
}
else -> return "第 ${i + 1} 条的 op 看不懂：只要 add / remove / replace，你给的是「${ch.optString("op")}」"
}
}
runBlocking { dao(ctx).applyBatch(inserts, removes)}
val total = runBlocking { dao(ctx).getAllMemories().size}
return "一批 ${applied.size} 条改动已保存（一个事务）：\n" +
applied.joinToString("\n") + "\n记忆库现在共 $total 条"
}
}
