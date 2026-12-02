package com.jarvis.app.command

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
* 第 116 批：FoneClaw 技能与提案工具的执行器（skill_* 十三个，目录 1:1）。
*
* Jarvis 现成的 skill/（SkillItem /
* SkillService / SkillDatabase）存的是“录制的操作序列”（开应用/点按/
* 打字，Room 表 jarvis_skills），跟 FoneClaw 的技能（SKILL.md 知识包：
* Markdown + YAML front matter，教大脑怎么做一类事）不是一个东西，
* 不能复用——把一篇 Markdown 塞进录制技能的 stepsJson 里，匹配和重播
* 全会错。CallExtensionRegistry 和 MarketTools 也都是 Andee 的空壳
* （tools() 恒为空）。所以按 FoneClaw 的 skill-format.md 另建一套
* 文件注册表（FileSkillStore），旧的录制技能系统一根毛不动：
*
* filesDir/skills/<id>/SKILL.md 技能正文（身份就是目录名）
* filesDir/skills/<id>/meta.json {enabled, draft, version, updatedAt}
* filesDir/skills/<id>/archive/<毫秒>.md 每次 update 前存档的旧版（rollback 用）
* filesDir/skills/proposals.json 待确认的技能提案（accept/reject/list）
*
* 系统技能：FoneClaw 从 APK assets/skills/ 读；Jarvis 的 assets 里现在
* 没有 skills/ 目录，所以系统技能目前是空的——list_skills 会明说，
* 不编几个假技能出来。用户技能同名会覆盖系统技能（目录原话）。
*
* 校验：front matter 里 description 必填；name 有就必须跟 id 一致
* （slug 化后比）；没 name 就补一个。enable 只放行校验通过的。
*
* 提案箱目前是空的：目录里没有“新建提案”的工具，提案得由以后的一批
* （比如大脑发现重复任务时自动提）往里写；这批只做 accept / reject /
* list，accept 时把提案内容当技能导入（已存在就按 update 走，先存档）。
*
* 调用方是 JarvisDispatcher（toolExec 后台线程），文件读写直接同步做。
*/
object SkillCommands {

private const val PROPOSALS_FILE = "proposals.json"

private fun skillsDir(ctx: Context): File = File(ctx.filesDir, "skills").apply { mkdirs()}
private fun skillDir(ctx: Context, id: String): File = File(skillsDir(ctx), id)
private fun metaFile(ctx: Context, id: String): File = File(skillDir(ctx, id), "meta.json")
private fun docFile(ctx: Context, id: String): File = File(skillDir(ctx, id), "SKILL.md")
private fun proposalsFile(ctx: Context): File = File(skillsDir(ctx), PROPOSALS_FILE)

private fun fmtTime(ms: Long): String =
SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

/** id 只能是小写字母/数字/连字符一段（目录原话：目录名就是技能的身份）。 */
private fun validId(id: String): Boolean =
id.matches(Regex("^[a-z0-9][a-z0-9-]*$"))

/** 名字转 id：小写、空白变连字符、去掉非法字符；转出来是空的返回 null。 */
private fun slugify(name: String): String? {
val s = name.trim().lowercase(Locale.US)
.replace(Regex("[\\s_]+"), "-")
.replace(Regex("[^a-z0-9-]"), "")
.replace(Regex("-+"), "-")
.trim('-')
return s.takeIf { it.isNotEmpty() }
}

/** 解析一篇 SKILL.md：front matter + 正文 + 引用工具 + 校验。 */
private data class ParsedSkill(
val name: String?,
val description: String,
val version: String,
val body: String,
val tools: List<String>,
val problems: List<String>,
) {
val valid: Boolean get() = problems.isEmpty()
}

private fun parseSkillDoc(content: String): ParsedSkill {
val problems = ArrayList<String>()
val text = content.trim()
if (text.isEmpty()) {
return ParsedSkill(null, "", "1.0.0", "", emptyList(), listOf("内容是空的"))
}
var name: String? = null
var description = ""
var version = "1.0.0"
var body = text
var hasFrontMatter = false
if (text.startsWith("---")) {
val end = text.indexOf("\n---", 3)
if (end >= 0) {
hasFrontMatter = true
val fm = text.substring(3, end)
for (line in fm.lines()) {
val t = line.trim()
if (t.isEmpty() || t.startsWith("#")) continue
val colon = t.indexOf(':')
if (colon < 0) continue
val key = t.substring(0, colon).trim().lowercase(Locale.US)
val value = t.substring(colon + 1).trim().trim('"', '\'')
when (key) {
"name" -> name = value
"description" -> description = value
"version" -> if (value.isNotEmpty()) version = value
}
}
body = text.substring(end + 4).trim()
}
}
if (!hasFrontMatter) problems.add("开头没有 ---\n...\n--- 的 front matter")
if (description.isEmpty()) problems.add("front matter 里没有 description（一句话说明这个技能是干什么的）")
if (body.isEmpty()) problems.add("正文是空的（只有 front matter，没有教大脑怎么做）")
// 正文里反引号引的工具名（去重、按出现顺序）。
val tools = ArrayList<String>()
for (m in Regex("`([a-z][a-z0-9_]+)`").findAll(body)) {
val t = m.groupValues[1]
if (t!in tools) tools.add(t)
}
return ParsedSkill(name, description, version, body, tools, problems)
}

/**
* 正文规范化：front matter 里没 name 就补一个 name: <id>；其它原样不动。
* 没 front matter 的不补（调用方先校验过，不会走到这里）。
*/
private fun normalizeDoc(content: String, id: String, parsed: ParsedSkill): String {
if (parsed.name!= null) return content.trim()
val text = content.trim()
if (!text.startsWith("---")) return content.trim()
val end = text.indexOf("\n---", 3)
if (end < 0) return content.trim()
return text.substring(0, end) + "\nname: $id" + text.substring(end)
}

/** meta.json 读写；读不到按默认值（已启用、不是草稿）。 */
private fun readMeta(ctx: Context, id: String): JSONObject {
val f = metaFile(ctx, id)
if (!f.exists()) return JSONObject().put("enabled", true).put("draft", false)
return runCatching { JSONObject(f.readText())}.getOrDefault(
JSONObject().put("enabled", true).put("draft", false)
)
}

private fun writeMeta(ctx: Context, id: String, meta: JSONObject) {
runCatching { metaFile(ctx, id).writeText(meta.toString())}
}

/** 把当前 SKILL.md 存一份进 archive/（update / rollback 前调）。 */
private fun archiveCurrent(ctx: Context, id: String) {
val doc = docFile(ctx, id)
if (!doc.exists()) return
val dir = File(skillDir(ctx, id), "archive").apply { mkdirs()}
var stamp = System.currentTimeMillis()
var target = File(dir, "$stamp.md")
while (target.exists()) {
stamp += 1
target = File(dir, "$stamp.md")
}
runCatching { target.writeText(doc.readText())}
}

/** archive/ 里最新的存档文件，没有返回 null。 */
private fun latestArchive(ctx: Context, id: String): File? {
val dir = File(skillDir(ctx, id), "archive")
if (!dir.exists()) return null
return dir.listFiles { f -> f.isFile && f.name.endsWith(".md")}
?.maxByOrNull { it.nameWithoutExtension.toLongOrNull()?: 0L}
}

/** 只读 APK assets 里的系统技能正文（list 时不能走 user-first 的读法，否则被覆盖的系统技能会显示成用户版）。 */
private fun readSystemSkillText(ctx: Context, id: String): String? {
return try {
ctx.assets.open("skills/$id/SKILL.md").bufferedReader().use { it.readText()}
} catch (_: Exception) {
null
}
}

/** 读一个技能的正文：先用户目录，再 APK assets；都没有返回 null。 */
private fun readSkillText(ctx: Context, id: String): String? {
val userFile = docFile(ctx, id)
if (userFile.exists()) return runCatching { userFile.readText()}.getOrNull()
return readSystemSkillText(ctx, id)
}

/** 系统技能 id 列表（assets/skills/ 下的目录）；没有返回空列表。 */
private fun systemSkillIds(ctx: Context): List<String> {
return try {
ctx.assets.list("skills")?.filter { it.isNotBlank()}?.sorted().orEmpty()
} catch (_: Exception) {
emptyList()
}
}

/** 用户技能 id 列表（filesDir/skills/ 下的目录）。 */
private fun userSkillIds(ctx: Context): List<String> {
return skillsDir(ctx).listFiles { f -> f.isDirectory}
?.map { it.name}?.sorted().orEmpty()
}

/**
* 定 id：显式给的 id 优先；没给就从正文 name 转。name 有、转出来跟显式
* id 不一致时报错（目录里身份就是目录名，不能两边各叫各的）。
*/
private fun resolveId(idArg: String, parsed: ParsedSkill): Pair<String?, String?> {
val given = idArg.trim()
val fromName = parsed.name?.let { slugify(it)}
if (given.isEmpty()) {
if (fromName == null) return null to "定不了技能 id：既没传 id，正文 front matter 里的 name 也转不出来（要小写字母/数字/连字符）"
return fromName to null
}
if (!validId(given)) return null to "技能 id 只要小写字母、数字、连字符，你给的是「$given」"
if (fromName!= null && fromName!= given) {
return null to "正文 front matter 里的 name 是「${parsed.name}」，跟 id「$given」不一致，改成一致再存（目录里身份就是目录名）"
}
return given to null
}

// ---------- add_skill ----------

/** 加一个新技能：校验通过才写，默认已启用；已存在的不覆盖（用 update_skill 改）。 */
fun addSkill(ctx: Context, id: String, content: String): String {
val parsed = parseSkillDoc(content)
if (!parsed.valid) return "这个 SKILL.md 校验没过，加不进去：${parsed.problems.joinToString("；")}"
val (sid, idErr) = resolveId(id, parsed)
if (idErr!= null) return idErr
val dir = skillDir(ctx, sid!!)
if (dir.exists()) return "技能「$sid」已存在，add_skill 不覆盖——改内容用 update_skill"
dir.mkdirs()
val doc = normalizeDoc(content, sid, parsed)
runCatching { docFile(ctx, sid).writeText(doc)}
.onFailure { return "技能没存下来：${it.message?: it.javaClass.simpleName}"}
writeMeta(
ctx, sid,
JSONObject().put("enabled", true).put("draft", false)
.put("version", parsed.version).put("updatedAt", System.currentTimeMillis()),
)
return "技能「$sid」已加入：${parsed.description}（已启用，版本 ${parsed.version}）"
}

// ---------- update_skill ----------

/** 改一个已有的技能：旧版先存档，再写新版；启用/草稿状态不动。 */
fun updateSkill(ctx: Context, id: String, content: String): String {
val sid = id.trim()
if (sid.isEmpty()) return "update_skill 需要 id"
if (!skillDir(ctx, sid).exists()) return "技能「$sid」不存在，改不了（list_skills 先看看有哪些；新的用 add_skill 加）"
val parsed = parseSkillDoc(content)
if (!parsed.valid) return "这个 SKILL.md 校验没过，改不进去：${parsed.problems.joinToString("；")}"
val (resolved, idErr) = resolveId(sid, parsed)
if (idErr!= null) return idErr
archiveCurrent(ctx, resolved!!)
val doc = normalizeDoc(content, resolved, parsed)
runCatching { docFile(ctx, resolved).writeText(doc)}
.onFailure { return "技能没改成：${it.message?: it.javaClass.simpleName}"}
val meta = readMeta(ctx, resolved)
meta.put("version", parsed.version)
meta.put("updatedAt", System.currentTimeMillis())
writeMeta(ctx, resolved, meta)
return "技能「$resolved」已更新到版本 ${parsed.version}，旧版已存档（rollback_skill 能恢复）"
}

// ---------- enable_skill / disable_skill ----------

/** 启用：只放行校验通过的；草稿启用后就不再是草稿。 */
fun enableSkill(ctx: Context, id: String): String {
val sid = id.trim()
if (sid.isEmpty()) return "enable_skill 需要 id"
if (!skillDir(ctx, sid).exists()) return "技能「$sid」不存在（list_skills 先看看有哪些）"
val text = docFile(ctx, sid).takeIf { it.exists()}?.let { runCatching { it.readText()}.getOrNull()}
?: return "技能「$sid」的 SKILL.md 读不出来"
val parsed = parseSkillDoc(text)
if (!parsed.valid) return "技能「$sid」校验没过，启用不了：${parsed.problems.joinToString("；")}，先修好再启用"
val meta = readMeta(ctx, sid)
val wasDraft = meta.optBoolean("draft", false)
meta.put("enabled", true)
meta.put("draft", false)
meta.put("updatedAt", System.currentTimeMillis())
writeMeta(ctx, sid, meta)
return "技能「$sid」已启用" + if (wasDraft) "（草稿已转正）" else ""
}

/** 停用：从大脑的提示词里藏起来，文件不动。 */
fun disableSkill(ctx: Context, id: String): String {
val sid = id.trim()
if (sid.isEmpty()) return "disable_skill 需要 id"
if (!skillDir(ctx, sid).exists()) return "技能「$sid」不存在（list_skills 先看看有哪些）"
val meta = readMeta(ctx, sid)
meta.put("enabled", false)
meta.put("updatedAt", System.currentTimeMillis())
writeMeta(ctx, sid, meta)
return "技能「$sid」已停用（大脑看不到它了，文件还在）"
}

// ---------- remove_skill ----------

/** 删除一个技能：整个目录（含存档）一起删。 */
fun removeSkill(ctx: Context, id: String): String {
val sid = id.trim()
if (sid.isEmpty()) return "remove_skill 需要 id"
val dir = skillDir(ctx, sid)
if (!dir.exists()) return "技能「$sid」不存在，没什么可删的"
val ok = runCatching { dir.deleteRecursively()}.getOrDefault(false)
return if (ok) "技能「$sid」已删除（含存档）" else "技能「$sid」没删掉"
}

// ---------- rollback_skill ----------

/** 恢复到最近一次存档的版本；恢复前把当前版也存档（还能再滚回去）。 */
fun rollbackSkill(ctx: Context, id: String): String {
val sid = id.trim()
if (sid.isEmpty()) return "rollback_skill 需要 id"
if (!skillDir(ctx, sid).exists()) return "技能「$sid」不存在（list_skills 先看看有哪些）"
val latest = latestArchive(ctx, sid)
?: return "技能「$sid」没有存档（没改过就没存档，rollback 没东西可恢复）"
val stamp = latest.nameWithoutExtension
val restored = runCatching { latest.readText()}.getOrNull()
?: return "存档读不出来，恢复失败"
archiveCurrent(ctx, sid)
runCatching { docFile(ctx, sid).writeText(restored)}
.onFailure { return "恢复失败：${it.message?: it.javaClass.simpleName}"}
val parsed = parseSkillDoc(restored)
val meta = readMeta(ctx, sid)
meta.put("version", parsed.version)
meta.put("updatedAt", System.currentTimeMillis())
writeMeta(ctx, sid, meta)
val whenText = stamp.toLongOrNull()?.let { fmtTime(it)}?: stamp
return "技能「$sid」已恢复到 $whenText 的版本（${parsed.version}）；恢复前的版本也已存档"
}

// ---------- list_skills ----------

/** 列用户技能 + 系统技能：来源、启用状态、校验状态。 */
fun listSkills(ctx: Context): String {
val userIds = userSkillIds(ctx)
val systemIds = systemSkillIds(ctx)
if (userIds.isEmpty() && systemIds.isEmpty()) {
return "还没有技能：用户技能是空的，系统技能（assets/skills/）里也没有内置的；add_skill 可以加，save_skill_draft 可以先存草稿"
}
val lines = ArrayList<String>()
for (id in userIds) {
val text = runCatching { docFile(ctx, id).readText()}.getOrNull()
val meta = readMeta(ctx, id)
val state = when {
meta.optBoolean("draft", false) -> "草稿（停用）"
meta.optBoolean("enabled", true) -> "已启用"
else -> "已停用"
}
if (text == null) {
lines.add("[$id]（用户技能，SKILL.md 读不出来，$state）")
continue
}
val parsed = parseSkillDoc(text)
val check = if (parsed.valid) "校验通过" else "校验失败：${parsed.problems.joinToString("；")}"
lines.add("[$id] ${parsed.description.ifEmpty { "（没写描述）"}}（用户技能，$state，$check）")
}
for (id in systemIds) {
val text = readSystemSkillText(ctx, id)
val shadowed = id in userIds
if (text == null) {
lines.add("[$id]（系统技能，读不出来）")
continue
}
val parsed = parseSkillDoc(text)
val check = if (parsed.valid) "校验通过" else "校验失败"
val shadowNote = if (shadowed) "，被用户版覆盖" else ""
lines.add("[$id] ${parsed.description.ifEmpty { "（没写描述）"}}（系统技能，$check$shadowNote）")
}
return "技能 ${lines.size} 个（用户 ${userIds.size} 个，系统 ${systemIds.size} 个）：\n" + lines.joinToString("\n")
}

// ---------- load_skill_detail ----------

/** 读一个技能的全文（只返回文档正文，同一目录下的脚本/资源不加载，目录原话）。 */
fun loadSkillDetail(ctx: Context, id: String): String {
val sid = id.trim()
if (sid.isEmpty()) return "load_skill_detail 需要 id（技能名，list_skills 里看）"
val text = readSkillText(ctx, sid)
?: return "技能「$sid」不存在（list_skills 先看看有哪些）"
return text.trim()
}

// ---------- save_skill_draft ----------

/** 存草稿：校验一样做，存为停用的草稿（不进大脑提示词）。 */
fun saveSkillDraft(ctx: Context, id: String, content: String): String {
val parsed = parseSkillDoc(content)
if (!parsed.valid) return "这个 SKILL.md 校验没过，存不成草稿：${parsed.problems.joinToString("；")}"
val (sid, idErr) = resolveId(id, parsed)
if (idErr!= null) return idErr
val dir = skillDir(ctx, sid!!)
if (dir.exists()) return "技能「$sid」已存在，草稿不覆盖——改内容用 update_skill"
dir.mkdirs()
val doc = normalizeDoc(content, sid, parsed)
runCatching { docFile(ctx, sid).writeText(doc)}
.onFailure { return "草稿没存下来：${it.message?: it.javaClass.simpleName}"}
writeMeta(
ctx, sid,
JSONObject().put("enabled", false).put("draft", true)
.put("version", parsed.version).put("updatedAt", System.currentTimeMillis()),
)
return "技能草稿「$sid」已保存：${parsed.description}（停用状态，大脑看不到；enable_skill 可以启用）"
}

// ---------- preview_skill_import ----------

/** 预览一篇粘贴来的 SKILL.md：只解析、校验，不写盘。 */
fun previewSkillImport(ctx: Context, content: String): String {
val parsed = parseSkillDoc(content)
val (sid, idErr) = if (parsed.name!= null) {
val s = slugify(parsed.name)
if (s!= null) s to null else null to "name 转不成 id"
} else {
null to "正文里没写 name，导入时得另外给 id"
}
val sb = StringBuilder()
sb.append("预览（没保存）：\n")
sb.append("技能 id：${sid?: "（未定，$idErr）"}\n")
sb.append("描述：${parsed.description.ifEmpty { "（没写）"}}\n")
sb.append("版本：${parsed.version}\n")
sb.append("引用工具：${if (parsed.tools.isEmpty()) "（没提到）" else parsed.tools.joinToString("、")}\n")
sb.append("校验：${if (parsed.valid) "通过" else "没过——${parsed.problems.joinToString("；")}"}\n")
if (sid!= null) {
val exists = skillDir(ctx, sid).exists()
sb.append("当前状态：${if (exists) "已存在同名技能（add_skill 会拒绝，update_skill 可以覆盖）" else "不存在，可以导入"}\n")
}
sb.append("导入方式：add_skill 新建为已启用，或 save_skill_draft 存为停用的草稿")
return sb.toString()
}

// ---------- skill proposals ----------

private fun readProposals(ctx: Context): JSONArray {
val f = proposalsFile(ctx)
if (!f.exists()) return JSONArray()
return try {
JSONArray(f.readText())
} catch (_: Exception) {
JSONArray()
}
}

private fun writeProposals(ctx: Context, arr: JSONArray) {
runCatching { proposalsFile(ctx).writeText(arr.toString())}
}

private fun proposalLine(o: JSONObject): String {
val id = o.optString("id")
val skillId = o.optString("skillId")
val name = o.optString("name")
val desc = o.optString("description")
val created = o.optLong("createdAt", 0L)
val whenText = if (created > 0) "，${fmtTime(created)}" else ""
return "[$id] 技能「$skillId」${if (name.isNotEmpty()) "（$name）" else ""}——${desc.ifEmpty { "（没写描述）"}}$whenText"
}

/** 列待确认的技能提案（目前是空的：没有“新建提案”的工具，提案得以后再接）。 */
fun listSkillProposals(ctx: Context): String {
val arr = readProposals(ctx)
if (arr.length() == 0) return "没有待确认的技能提案"
val lines = ArrayList<String>()
for (i in 0 until arr.length()) {
arr.optJSONObject(i)?.let { lines.add(proposalLine(it))}
}
return "待确认的技能提案 ${lines.size} 个：\n" + lines.joinToString("\n")
}

/** 接受一条提案：内容当技能导入（已存在就按 update 走，先存档），提案从箱子里拿掉。 */
fun acceptSkillProposal(ctx: Context, proposalId: String): String {
val pid = proposalId.trim()
if (pid.isEmpty()) return "accept_skill_proposal 需要 proposalId"
val arr = readProposals(ctx)
var target: JSONObject? = null
var targetIdx = -1
for (i in 0 until arr.length()) {
val o = arr.optJSONObject(i)?: continue
if (o.optString("id") == pid) {
target = o
targetIdx = i
break
}
}
if (target == null) return "没有 [$pid] 这条提案（list_skill_proposals 先看看有哪些）"
val skillId = target.optString("skillId").trim()
val content = target.optString("content")
if (skillId.isEmpty() || content.isEmpty()) {
return "提案 [$pid] 内容不全（缺技能 id 或正文），接受不了——reject_skill_proposal 可以把它清掉"
}
val parsed = parseSkillDoc(content)
if (!parsed.valid) {
return "提案 [$pid] 的 SKILL.md 校验没过，接受不了：${parsed.problems.joinToString("；")}——reject_skill_proposal 可以把它清掉"
}
val dir = skillDir(ctx, skillId)
val result = if (dir.exists()) {
archiveCurrent(ctx, skillId)
runCatching { docFile(ctx, skillId).writeText(normalizeDoc(content, skillId, parsed))}
.onFailure { return "提案接受失败：${it.message?: it.javaClass.simpleName}"}
val meta = readMeta(ctx, skillId)
meta.put("enabled", true)
meta.put("draft", false)
meta.put("version", parsed.version)
meta.put("updatedAt", System.currentTimeMillis())
writeMeta(ctx, skillId, meta)
"提案 [$pid] 已接受：技能「$skillId」已更新到版本 ${parsed.version}（旧版已存档），已启用"
} else {
dir.mkdirs()
runCatching { docFile(ctx, skillId).writeText(normalizeDoc(content, skillId, parsed))}
.onFailure { return "提案接受失败：${it.message?: it.javaClass.simpleName}"}
writeMeta(
ctx, skillId,
JSONObject().put("enabled", true).put("draft", false)
.put("version", parsed.version).put("updatedAt", System.currentTimeMillis()),
)
"提案 [$pid] 已接受：技能「$skillId」已导入：${parsed.description}（已启用）"
}
arr.remove(targetIdx)
writeProposals(ctx, arr)
return result
}

/** 拒绝一条提案：从箱子里拿掉，不留档。 */
fun rejectSkillProposal(ctx: Context, proposalId: String): String {
val pid = proposalId.trim()
if (pid.isEmpty()) return "reject_skill_proposal 需要 proposalId"
val arr = readProposals(ctx)
for (i in 0 until arr.length()) {
val o = arr.optJSONObject(i)?: continue
if (o.optString("id") == pid) {
arr.remove(i)
writeProposals(ctx, arr)
return "提案 [$pid] 已拒绝并移除"
}
}
return "没有 [$pid] 这条提案（list_skill_proposals 先看看有哪些）"
}
}
