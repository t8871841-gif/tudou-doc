package com.jarvis.app.command

import android.content.Context
import com.jarvis.app.net.ToolSchemas
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 第 116 批：FoneClaw 工作流与快捷方式工具的执行器（workflow_* 三个、
 * shortcut_* 两个，目录 1:1）。
 *
 * 存法：FoneClaw 原样——filesDir/workflows/<id>.json、filesDir/shortcuts/
 * <id>.json，一个文件一个定义。Jarvis 现成的 skill/ 是 Room 里存的
 * “录制的操作序列”（开应用/点按/打字），跟工作流（工具调用序列）不是
 * 一回事，不混用；工作流只存不跑——Jarvis 没有 WorkflowAgent 那种
 * “按触发句自动匹配重播”的快路，保存只是保存，执行仍走大脑调工具。
 *
 * 工作流文件格式照抄目录的 workflow-format.md：{id, name, description,
 * matchPhrases[], steps[{toolName, arguments}], createdAtMillis,
 * updatedAtMillis}。步骤校验：stepsJson 必须是非空 JSON 数组，每步要有
 * toolName（字符串）+ arguments（对象）；toolName 只认目录给的五个
 * mail 工具（mail_list / mail_read / mail_send / mail_delete /
 * mail_account_list）——目录原话“目前只支持这五个”，别的工具名存了
 * 也跑不起来，不如保存时就明说。
 *
 * 快捷方式是同一套定义、两种触发：agent_prompt 是“一点就把一段话发给
 * 大脑”；direct_tool 是“一点就按保存好的工具步骤跑”。保存都不执行。
 * direct_tool 的步骤校验比工作流宽：toolName 只要是 ToolSchemas 里有
 * 的工具名就行（目录原话“能完整对应到已知原子工具步骤”）。
 */
object WorkflowCommands {

    // 目录原话：工作流步骤目前只支持这五个 mail 工具。
    private val WORKFLOW_TOOLS = setOf(
        "mail_list", "mail_read", "mail_send", "mail_delete", "mail_account_list",
    )

    private fun workflowsDir(ctx: Context): File = File(ctx.filesDir, "workflows").apply { mkdirs() }
    private fun shortcutsDir(ctx: Context): File = File(ctx.filesDir, "shortcuts").apply { mkdirs() }

    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    /** id 只能是小写字母/数字/连字符一段（目录原话：目录名就是技能/工作流的身份）。 */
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

    /** matchPhrases：JSON 数组或逗号分隔字符串都接；空的返回空列表。 */
    private fun parsePhrases(raw: JSONArray?, rawString: String): List<String> {
        val out = ArrayList<String>()
        if (raw != null) {
            for (i in 0 until raw.length()) {
                val p = raw.opt(i)?.toString().orEmpty().trim()
                if (p.isNotEmpty()) out.add(p)
            }
            return out
        }
        rawString.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { out.add(it) }
        return out
    }

    /**
     * stepsJson 校验：必须是 JSON 数组字符串，每步 {toolName, arguments}。
     * allowAnyTool=false 时 toolName 只认五个 mail 工具；true 时只要是
     * ToolSchemas 里有的工具名。返回 (步骤数组, 错误信息)，错了数组为空。
     */
    private fun parseSteps(stepsJson: String, allowAnyTool: Boolean): Pair<JSONArray, String?> {
        val raw = stepsJson.trim()
        if (raw.isEmpty()) return JSONArray() to "stepsJson 不能为空（要 JSON 数组字符串，如 [{\"toolName\": \"mail_list\", \"arguments\": {}}]）"
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return JSONArray() to "stepsJson 解析失败：不是合法的 JSON 数组"
        }
        if (arr.length() == 0) return JSONArray() to "stepsJson 是空数组，至少要一步"
        for (i in 0 until arr.length()) {
            val step = arr.optJSONObject(i)
                ?: return JSONArray() to "第 ${i + 1} 步不是对象，每步都要是 {toolName, arguments}"
            val tool = step.optString("toolName").trim()
            if (tool.isEmpty()) return JSONArray() to "第 ${i + 1} 步没有 toolName"
            if (!step.has("arguments") || step.opt("arguments") !is JSONObject) {
                return JSONArray() to "第 ${i + 1} 步（$tool）没有 arguments 对象"
            }
            if (!allowAnyTool && tool !in WORKFLOW_TOOLS) {
                return JSONArray() to "第 ${i + 1} 步的工具 $tool 现在还不支持：工作流目前只支持 mail_list / mail_read / mail_send / mail_delete / mail_account_list 五个"
            }
            if (allowAnyTool && ToolSchemas.methodOf(tool) == null) {
                return JSONArray() to "第 ${i + 1} 步的工具 $tool 不认识（ToolSchemas 里没有这个工具名）"
            }
        }
        return arr to null
    }

    // ---------- workflow_save ----------

    /** 存工作流：id 不给就从名字转；同 id 已存在就覆盖（updatedAt 更新），并明说。 */
    fun saveWorkflow(
        ctx: Context,
        id: String,
        name: String,
        description: String,
        matchPhrases: JSONArray?,
        matchPhrasesRaw: String,
        stepsJson: String,
    ): String {
        val n = name.trim()
        if (n.isEmpty()) return "workflow_save 需要 name（工作流名字）"
        val wid = id.trim().takeIf { it.isNotEmpty() } ?: slugify(n)
?: return "workflow_save 的 id 转不出来：名字里至少要有一个字母或数字"
        if (!validId(wid)) return "workflow_save 的 id 只要小写字母、数字、连字符，你给的是「$wid」"
        val (steps, err) = parseSteps(stepsJson, allowAnyTool = false)
        if (err != null) return err
        val phrases = parsePhrases(matchPhrases, matchPhrasesRaw)
        val now = System.currentTimeMillis()
        val file = File(workflowsDir(ctx), "$wid.json")
        val existed = file.exists()
        val createdAt = if (existed) {
            runCatching { JSONObject(file.readText()).optLong("createdAtMillis", now) }.getOrDefault(now)
        } else now
        val doc = JSONObject()
            .put("id", wid)
            .put("name", n)
            .put("description", description.trim())
            .put("matchPhrases", JSONArray(phrases))
            .put("steps", steps)
            .put("createdAtMillis", createdAt)
            .put("updatedAtMillis", now)
        runCatching { file.writeText(doc.toString()) }
            .onFailure { return "工作流没存下来：${it.message ?: it.javaClass.simpleName}" }
        val verbs = if (phrases.isEmpty()) "" else "，触发句：${phrases.joinToString("、")}"
        return "工作流「$n」（$wid）已保存${if (existed) "（覆盖了旧的）" else ""}，${steps.length()} 步$verbs；只保存、不执行、不排期"
    }

    // ---------- workflow_list ----------

    /** 列已存的工作流：读 filesDir/workflows/ 下的 json 文件。 */
    fun listWorkflows(ctx: Context): String {
        val dir = workflowsDir(ctx)
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.sortedBy { it.name }.orEmpty()
        if (files.isEmpty()) return "还没有保存的工作流"
        val lines = ArrayList<String>()
        for (f in files) {
            val doc = runCatching { JSONObject(f.readText()) }.getOrNull()
            if (doc == null) {
                lines.add("「${f.nameWithoutExtension}」（文件损坏，读不出来）")
                continue
            }
            val steps = doc.optJSONArray("steps")?.length() ?: 0
            val phrases = doc.optJSONArray("matchPhrases")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotEmpty() } }
            }.orEmpty()
            val updated = doc.optLong("updatedAtMillis", 0L)
            val whenText = if (updated > 0) "，${fmtTime(updated)}" else ""
            val phraseText = if (phrases.isEmpty()) "" else "，触发句：${phrases.take(3).joinToString("、")}"
            lines.add("[${doc.optString("id")}] ${doc.optString("name")} — ${doc.optString("description")}（$steps 步$phraseText$whenText）")
        }
        return "工作流 ${lines.size} 个：\n" + lines.joinToString("\n")
    }

    // ---------- workflow_delete ----------

    /** 按 id 删工作流定义；已跑过的动作不会撤销（目录原话）。 */
    fun deleteWorkflow(ctx: Context, id: String): String {
        val wid = id.trim()
        if (wid.isEmpty()) return "workflow_delete 需要 id"
        val file = File(workflowsDir(ctx), "$wid.json")
        if (!file.exists()) return "没有 id 是「$wid」的工作流（workflow_list 先看看有哪些）"
        val ok = runCatching { file.delete() }.getOrDefault(false)
        return if (ok) "工作流「$wid」已删除（已跑过的动作不受影响）" else "工作流「$wid」没删掉，文件删失败了"
    }

    // ---------- shortcut_save_agent_prompt ----------

    /** 存“发一句话给大脑”的快捷方式：只存不执行；同名覆盖并明说。 */
    fun saveAgentPromptShortcut(ctx: Context, title: String, description: String, prompt: String): String {
        val t = title.trim()
        if (t.isEmpty()) return "shortcut_save_agent_prompt 需要 title（快捷方式名字）"
        val p = prompt.trim()
        if (p.isEmpty()) return "shortcut_save_agent_prompt 需要 prompt（点一下要发给大脑的那句话）"
        val sid = slugify(t) ?: return "shortcut_save_agent_prompt 的 title 转不成 id：名字里至少要有一个字母或数字"
        val now = System.currentTimeMillis()
        val file = File(shortcutsDir(ctx), "$sid.json")
        val existed = file.exists()
        val createdAt = if (existed) {
            runCatching { JSONObject(file.readText()).optLong("createdAt", now) }.getOrDefault(now)
        } else now
        val doc = JSONObject()
            .put("id", sid)
            .put("title", t)
            .put("description", description.trim())
            .put("type", "agent_prompt")
            .put("prompt", p)
            .put("createdAt", createdAt)
            .put("updatedAt", now)
        runCatching { file.writeText(doc.toString()) }
            .onFailure { return "快捷方式没存下来：${it.message ?: it.javaClass.simpleName}" }
        return "快捷方式「$t」已保存${if (existed) "（覆盖了旧的）" else ""}：点一下就把「$p」发给大脑；只保存、不执行"
    }

    // ---------- shortcut_save_direct_tool ----------

    /** 存“直接跑工具步骤”的快捷方式：步骤必须能完整对应到已知工具；只存不执行。 */
    fun saveDirectToolShortcut(ctx: Context, title: String, description: String, stepsJson: String): String {
        val t = title.trim()
        if (t.isEmpty()) return "shortcut_save_direct_tool 需要 title（快捷方式名字）"
        val sid = slugify(t) ?: return "shortcut_save_direct_tool 的 title 转不成 id：名字里至少要有一个字母或数字"
        val (steps, err) = parseSteps(stepsJson, allowAnyTool = true)
        if (err != null) return err
        val now = System.currentTimeMillis()
        val file = File(shortcutsDir(ctx), "$sid.json")
        val existed = file.exists()
        val createdAt = if (existed) {
            runCatching { JSONObject(file.readText()).optLong("createdAt", now) }.getOrDefault(now)
        } else now
        val doc = JSONObject()
            .put("id", sid)
            .put("title", t)
            .put("description", description.trim())
            .put("type", "direct_tool")
            .put("steps", steps)
            .put("createdAt", createdAt)
            .put("updatedAt", now)
        runCatching { file.writeText(doc.toString()) }
            .onFailure { return "快捷方式没存下来：${it.message ?: it.javaClass.simpleName}" }
        return "快捷方式「$t」已保存${if (existed) "（覆盖了旧的）" else ""}，${steps.length()} 步工具调用；只保存、不执行"
    }
}
