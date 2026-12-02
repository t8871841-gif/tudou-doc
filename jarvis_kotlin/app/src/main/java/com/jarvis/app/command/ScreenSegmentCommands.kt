package com.jarvis.app.command

import com.jarvis.app.screen.ScreenController
import org.json.JSONArray
import org.json.JSONObject

/**
 * 第 118 批：FoneClaw screen_run_segment 的执行器（目录 1:1）。
 *
 * 一次授权、连续做几件有依赖的界面操作，每步之间重新读屏。模型每次调用
 * 都要把步骤和停止条件一起传进来——Jarvis 没有存下来的“段落”库，
 * segmentId 只是这次运行的标签（比如 open-wechat-moments），不是库里的
 * 编号；skill/ 里存的是录好的操作序列，是另一回事，不拿来当段落跑。
 *
 * 步骤（JSON 数组，最多 20 步）：
 * - tap：{"action":"tap","eid":"e7"}（eid 是最新一次读屏里的编号）
 * - type：{"action":"type","text":"要填的字","eid":"e7"}（eid 不给就填已聚焦的框）
 * - ime_enter：{"action":"ime_enter"}（键盘动作：搜索/提交/发送，看当前框；不改文字）
 * - wait：{"action":"wait","ms":800}（单次最多 5000 毫秒）
 * - swipe：{"action":"swipe","x1":500,"y1":800,"x2":500,"y2":300}（0–1000 归一化坐标，不带甩）
 * - scroll：{"action":"scroll","eid":"e7","direction":"down","distance":2}（eid 不给就滚主列表）
 *
 * 停止条件（stopText 或 stopNodeId，至少给一个才有意义）：每步前后都
 * 用新鲜的读屏核对，命中就提前停。目录原话照办：
 * - 每步最多重试 2 次，每次重试前重新读屏；成功就清零重试计数。
 * - 重试耗尽只结束这一段，不抛错、不继续往下做——大脑用原子工具接手。
 * - 不重放结果不明的动作：一步返回 performed=false 或抛错都算没成，
 *   耗尽重试就停在那一步。
 * - 完成只是建议：返回里带最新界面，大脑自己核对再决定。
 */
object ScreenSegmentCommands {

    private const val MAX_STEPS = 20
    private const val RETRIES_PER_STEP = 2
    private const val MAX_WAIT_MS = 5000L
    private const val MAX_TREE_CHARS = 3000

    /** 一步的返回里没有 performed 键就算成了；明确写了 false 才算没成。 */
    private fun stepOk(result: JSONObject): Boolean =
        !result.has("performed") || result.optBoolean("performed", true)

    private fun treeElements(controller: ScreenController): String =
        runCatching { controller.dumpUiTree(verbose = false, withShot = false) }
            .getOrNull()?.optString("elements").orEmpty()

    private fun stopHit(elements: String, stopText: String, stopNodeId: String): String? {
        if (stopText.isNotEmpty() && stopText in elements) return "出现「$stopText」"
        if (stopNodeId.isNotEmpty() && "$stopNodeId|" in elements) return "出现节点 $stopNodeId"
        return null
    }

    fun runSegment(
        controller: ScreenController,
        segmentId: String,
        stepsJson: String,
        stopText: String,
        stopNodeId: String,
        maxSteps: Int,
    ): String {
        val id = segmentId.trim().ifEmpty { "未命名段落" }
        val steps = try {
            JSONArray(stepsJson.trim())
        } catch (_: Exception) {
            return "screen_run_segment 的 steps 解析失败：要 JSON 数组字符串，每步是 {action, eid/text/ms/…}"
        }
        if (steps.length() == 0) return "screen_run_segment 的 steps 是空的：至少给一步"
        val limit = maxSteps.coerceIn(1, MAX_STEPS)
        val runCount = minOf(steps.length(), limit)
        if (stopText.trim().isEmpty() && stopNodeId.trim().isEmpty()) {
            return "screen_run_segment 需要停止条件（stopText 或 stopNodeId）：没有它，段落不知道什么时候该停"
        }
        val done = ArrayList<String>()
        var tree = treeElements(controller)
        stopHit(tree, stopText.trim(), stopNodeId.trim())?.let { hit ->
            return "段落「$id」：开始时就已经$hit，一步都没做。\n最新界面：\n${tree.take(MAX_TREE_CHARS)}"
        }
        var stopped: String? = null
        for (i in 0 until runCount) {
            val step = steps.optJSONObject(i)
            if (step == null) {
                stopped = "第 ${i + 1} 步不是对象，段落停在这里"
                break
            }
            val action = step.optString("action").trim().lowercase()
            val label = describeStep(i + 1, step)
            var ok = false
            var lastErr = ""
            for (attempt in 0..RETRIES_PER_STEP) {
                if (attempt > 0) {
                    tree = treeElements(controller)
                    Thread.sleep(300)
                }
                val result = runCatching { runOneStep(controller, step, action) }
                if (result.isSuccess && stepOk(result.getOrThrow())) {
                    ok = true
                    break
                }
                lastErr = result.exceptionOrNull()?.message
                    ?: "返回说没做成（performed=false）"
            }
            if (!ok) {
                stopped = "第 ${i + 1} 步 $label 做了 ${RETRIES_PER_STEP + 1} 次都没成（$lastErr），段落停在这里；剩下的步骤没做，大脑用原子工具接手"
                break
            }
            done.add(label)
            tree = treeElements(controller)
            val hit = stopHit(tree, stopText.trim(), stopNodeId.trim())
            if (hit != null) {
                stopped = "做到第 ${i + 1} 步后$hit，提前停了"
                break
            }
        }
        val sb = StringBuilder()
        sb.append("段落「$id」：做了 ${done.size} 步")
        if (steps.length() > limit) sb.append("（步数上限 $limit 到了，剩下的 ${steps.length() - limit} 步没做）")
        sb.append("。\n")
        if (done.isNotEmpty()) {
            sb.append("已做的动作：\n")
            done.forEachIndexed { idx, d -> sb.append("${idx + 1}. $d\n") }
        }
        sb.append(stopped ?: "步骤全做完了——完成只是建议，请按下面的最新界面自己核对。")
        sb.append("\n最新界面：\n").append(tree.take(MAX_TREE_CHARS))
        if (tree.length > MAX_TREE_CHARS) sb.append("\n……（界面太长，只显示了前 $MAX_TREE_CHARS 字）")
        return sb.toString()
    }

    private fun describeStep(n: Int, step: JSONObject): String {
        val action = step.optString("action").trim().lowercase()
        return when (action) {
            "tap" -> "点 ${step.optString("eid").ifEmpty { "（没给 eid）" }}"
            "type" -> "输入「${step.optString("text").take(30)}」"
            "ime_enter" -> "键盘动作（搜索/提交/发送）"
            "wait" -> "等 ${step.optLong("ms", 0)} 毫秒"
            "swipe" -> "滑屏（${step.optInt("x1")},${step.optInt("y1")} → ${step.optInt("x2")},${step.optInt("y2")}）"
            "scroll" -> "滚 ${step.optString("direction").ifEmpty { "down" }}${step.optString("eid").let { if (it.isEmpty()) "" else "（$it）" }}"
            else -> "未知动作「$action」"
        }.let { "第 $n 步：$it" }
    }

    private fun runOneStep(controller: ScreenController, step: JSONObject, action: String): JSONObject {
        return when (action) {
            "tap" -> {
                val eid = step.optString("eid")
                require(eid.isNotEmpty()) { "tap 步骤要 eid（最新读屏里的编号，如 e7）" }
                controller.tapByEid(eid)
            }
            "type" -> {
                val text = step.optString("text")
                require(text.isNotEmpty()) { "type 步骤要 text" }
                val id = step.optString("eid").ifEmpty { step.optString("id") }.ifEmpty { null }
                controller.typeText(text, id)
            }
            "ime_enter" -> {
                val id = step.optString("eid").ifEmpty { step.optString("id") }.ifEmpty { null }
                controller.submitInput(id)
            }
            "wait" -> {
                val ms = step.optLong("ms", 0).coerceIn(0, MAX_WAIT_MS)
                if (ms > 0) Thread.sleep(ms)
                JSONObject().put("performed", true).put("waited_ms", ms)
            }
            "swipe" -> {
                val x1 = step.optInt("x1")
                val y1 = step.optInt("y1")
                val x2 = step.optInt("x2")
                val y2 = step.optInt("y2")
                require(x1 in 0..1000 && y1 in 0..1000 && x2 in 0..1000 && y2 in 0..1000) {
                    "swipe 步骤的坐标要 0–1000（归一化），你给的是 ($x1,$y1) → ($x2,$y2)"
                }
                controller.swipeNorm(x1, y1, x2, y2, 300L, false, null)
            }
            "scroll" -> {
                val eid = step.optString("eid").ifEmpty { null }
                val dir = step.optString("direction").ifEmpty { "down" }
                val dist = step.optInt("distance", 1)
                controller.scrollNode(eid, dir, dist)
            }
            else -> throw IllegalArgumentException(
                "段落步骤的 action 只要 tap/type/ime_enter/wait/swipe/scroll，你给的是「$action」"
            )
        }
    }
}
