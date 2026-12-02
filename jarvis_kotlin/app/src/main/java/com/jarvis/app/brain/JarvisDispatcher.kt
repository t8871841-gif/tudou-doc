package com.jarvis.app.brain

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.ContextCompat
import com.jarvis.app.command.AppCommands
import com.jarvis.app.command.BluetoothCommands
import com.jarvis.app.command.CalendarCommands
import com.jarvis.app.command.CommunicationCommands
import com.jarvis.app.command.DeviceAuditCommands
import com.jarvis.app.command.DeviceCommands
import com.jarvis.app.command.LocalCommands
import com.jarvis.app.command.MailCommands
import com.jarvis.app.command.MemoCommands
import com.jarvis.app.command.MemoryCommands
import com.jarvis.app.command.PluginCommands
import com.jarvis.app.command.ScheduledTaskCommands
import com.jarvis.app.command.ScreenSegmentCommands
import com.jarvis.app.command.SkillCommands
import com.jarvis.app.command.SysinfoCommands
import com.jarvis.app.command.SystemSettingsCommands
import com.jarvis.app.command.TaskCommands
import com.jarvis.app.command.TravelPlanCommands
import com.jarvis.app.command.VoiceMemoCommands
import com.jarvis.app.command.VolumeCommands
import com.jarvis.app.command.WorkflowCommands
import com.jarvis.app.command.WebCommands
import com.jarvis.app.command.WifiCommands
import com.jarvis.app.device.DeviceActionsController
import com.jarvis.app.net.ToolSchemas
import com.jarvis.app.screen.ScreenController
import com.jarvis.app.task.BrowserController
import org.json.JSONObject

/**
 * Jarvis 版 CommandDispatcher.dispatch：LocalBrain 调执行层的唯一口子。
 *
 * 换手第 3 批（2026-11-13）：这层只做路由，方法名直通 Andee 的手——
 * screen.* 走 ScreenController（Andee 原版），device.launch/volume/
 * brightness/open_url/alarm/facts/sensors 走 DeviceActionsController
 * （Andee 原版）；device.contacts/dial/connectivity/battery/apps/location
 * 是 Jarvis 自有的现成实现（通讯录、拨号盘、DeviceCommands），原样保留；
 * device.steps 在 Jarvis 里没有执行器，如实报不支持；device.call_log /
 * device.sms.* 的执行器是第 110 批第一次写出来的（以前也报不支持）。
 * TaskLoop 的整套执行层（dispatchToolCall / execute / FlowRuntime /
 * sendChatMessage）已随换手删掉，不再经过它。
 *
 * Andee 那边这个口子是 2123 行的 CommandDispatcher（场景、保险库、会议、
 * 机器狗、集市、ChatHistory 折叠、Scheduler 待办全在里面）；Jarvis 不需要
 * 那套——大脑真正调得到的只有工具表里的 142 个手机操作
 * （ToolSchemas.all()，第 110 批从 29 个加到 33 个，第 112 批加备忘录
 * 六个到 39 个，第 113 批加邮件六个、日历七个到 52 个，第 114 批加设备
 * 控制四十七个到 99 个，第 115 批加画面/位置/购物十六个到 115 个，
 * 第 116 批加任务/工作流/快捷方式/技能/插件二十三个到 138 个，
 * 第 117 批加系统信息四个到 142 个），把那
 * 2123 行搬过来等于把半个 Andee 也搬过来，所以这里只留路由表。手本身（ScreenController / DeviceActionsController）
 * 是 Andee 原版，一行没改。
 *
 * 带图的四件（ui_tree / wait / screenshot / look_region）直接调
 * ScreenController、原样返回它的 JSON——里面已经有真正的 png_base64，
 * LocalBrain 的 extractImages 会把它抽出来附到下一轮。
 *
 * Andee dispatch 门口的两道守卫原样保留：静默轮只准 note.*（Jarvis 没有
 * note.* 执行器，静默轮一律拒——Jarvis 也不跑 Andee 那种夜间扫读）；
 * 不可信轮（通知触发）关掉 vault 与场景写操作（Jarvis 没有这两套，守
 * 卫只是防以后接上时漏掉）。
 *
 * send_chat_message（Jarvis 自加的五步核验）不在这里：它不在 1:1 工具表
 * 里，LocalBrain 的工具列表里没有它，模型调不到——这道关换脑后就是没了，
 * 见换脑方案（用户已点头）。方法名不在表里时回 "No such tool"，与
 * LocalBrain 自己的兜底同款。
 *
 * 构造时就要传 controller（无障碍服务里的 ScreenController）；BrainRunner
 * 负责建这个适配器、传给 LocalBrain。
 */
class JarvisDispatcher(
    private val ctx: Context,
    private val controller: ScreenController,
) {
    private val deviceActions = DeviceActionsController(ctx)

    fun dispatch(
        method: String,
        params: JSONObject?,
        driving: Boolean = true,
        silent: Boolean = false,
        untrusted: Boolean = false,
    ): Any? {
        if (silent && !method.startsWith("note.")) {
            throw IllegalStateException(
                "A silent turn may only use the notebook (note.*); it must not touch the device: $method",
            )
        }
        if (untrusted && method.startsWith("device.vault.")) {
            throw IllegalStateException(
                "This turn started from a notification somebody else sent, so the vault is closed " +
                    "for it: $method. Tell the user what you were about to do and let them ask for " +
                    "it themselves.",
            )
        }
        if (untrusted && method in setOf("scene.save", "scene.enter", "scene.delete")) {
            throw IllegalStateException(
                "This turn started from a notification somebody else sent, so scenes cannot be " +
                    "created, entered or deleted from it: $method. If it seems worth doing, ask the " +
                    "user next time they talk to you.",
            )
        }
        // 第 111 批：工具审批关卡（FoneClaw 审批模型）。只有 DENY 拦下，
        // ASK 不在这里拦——确认卡在 LocalBrain.runTool 里等（循环线程上等，
        // 不卡分发；卡没地方可弹时退回提示词行为，见 ToolApproval.promptSummary）。
        if (!ToolApproval.check(ctx, method)) {
            return "工具 $method 当前未获批准：请到设置 → 工具审批里开启后再试"
        }
        val args = params ?: JSONObject()
        return when (method) {
            "screen.ui_tree" -> controller.dumpUiTree(
                verbose = args.optBoolean("verbose", false),
                withShot = args.optBoolean("with_shot", ToolSchemas.UI_TREE_WITH_SHOT_DEFAULT),
            )
            "screen.wait" -> {
                val seconds = args.optDouble("seconds", Double.NaN)
                if (seconds.isNaN() || seconds <= 0) {
                    "wait_for_screen 需要正数的 seconds"
                } else {
                    Thread.sleep((seconds * 1000).toLong().coerceAtMost(20000))
                    controller.dumpUiTree(verbose = false, withShot = true)
                }
            }
            "screen.screenshot" -> {
                when (args.optString("targetType", "current")) {
                    // 第 115 批：FoneClaw screenshot_take——targetType=app
                    // 先打开应用再截，notification_shade 拉下通知栏再截；
                    // 默认 current 直接截（老工具 take_screenshot 不传参）。
                    "app" -> {
                        val target = args.optString("targetApp")
                        if (target.isEmpty()) {
                            "screenshot_take 的 targetType=app 要 targetApp（包名或应用名）"
                        } else {
                            val launched = deviceActions.launchApp(
                                pkg = target.takeIf { it.contains(".") },
                                label = target.takeIf { !it.contains(".") },
                            )
                            if (launched.has("error")) {
                                "打开应用失败：${launched.optString("error")}"
                            } else {
                                Thread.sleep(1500)
                                controller.screenshot()
                            }
                        }
                    }
                    "notification_shade" -> {
                        controller.globalAction("notifications")
                        Thread.sleep(1200)
                        controller.screenshot()
                    }
                    else -> controller.screenshot()
                }
            }
            "screen.look_region" -> {
                val cell = args.optString("cell").ifEmpty { null }
                when {
                    cell != null -> controller.zoomAim(cell, args.optString("part").ifEmpty { null })
                    args.has("x") && args.has("y") ->
                        controller.lookRegion(
                            args.optInt("x"),
                            args.optInt("y"),
                            args.optInt("w", 0),
                            args.optInt("h", 0),
                        )
                    else -> "zoom_screen_region 需要 cell 或者 x/y"
                }
            }
            "screen.tap" -> controller.tapAim(
                on = args.optString("on").ifBlank { null },
                x = args.optInt("x", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE },
                y = args.optInt("y", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE },
                cell = args.optString("cell").ifBlank { null },
                part = args.optString("part").ifBlank { null },
            )
            "screen.tap_id" -> {
                // 第 115 批：FoneClaw tap_node 传 nodeId，Andee 工具传 eid，
                // 两个名字都接（schema 里各工具只声明自己那个）。
                val eid = args.optString("eid").ifEmpty { args.optString("nodeId") }
                require(eid.isNotEmpty()) { "screen.tap_id requires string eid (e.g. \"e7\", from get_screen_element's element list)" }
                controller.tapByEid(eid)
            }
            "screen.swipe" -> {
                val x1 = args.getInt("x1")
                val y1 = args.getInt("y1")
                val x2 = args.getInt("x2")
                val y2 = args.getInt("y2")
                val dur = args.optLong("duration_ms", 300L)
                val fling = args.optBoolean("fling", false)
                val screens = args.optInt("screens", 0).takeIf { it > 0 }
                controller.swipeNorm(x1, y1, x2, y2, dur, fling, screens)
            }
            "screen.long_press" -> {
                val dur = args.optLong("duration_ms", 600L)
                controller.longPressAim(
                    on = args.optString("on").ifBlank { null },
                    x = args.optInt("x", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE },
                    y = args.optInt("y", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE },
                    cell = args.optString("cell").ifBlank { null },
                    part = args.optString("part").ifBlank { null },
                    durationMs = dur,
                )
            }
            "screen.long_press_id" -> {
                val eid = args.optString("eid")
                require(eid.isNotEmpty()) { "screen.long_press_id requires string eid" }
                controller.longPressByEid(eid, 600L)
            }
            "screen.type" -> {
                val text = args.optString("text")
                // 第 115 批：FoneClaw input_text 传 nodeId，Andee 工具传 id
                // （老 schema 没声明 id，沿用它的做法：空就填已聚焦的框）。
                val id = args.optString("id").ifEmpty { args.optString("nodeId") }
                    .ifEmpty { null }
                controller.typeText(text, id)
            }
            "screen.submit_input" -> controller.submitInput(args.optString("id").ifEmpty { null })
            "screen.global" -> {
                // 第 118 批：FoneClaw 名字 system_panel_open 传 panel，Andee
                // 工具传 action，两个名字都接（panel 只要 notifications /
                // quick_settings 两个值）。
                val action = args.optString("action").ifEmpty { args.optString("panel") }
                require(action.isNotEmpty()) { "screen.global requires string action (or panel: notifications / quick_settings)" }
                controller.globalAction(action)
            }
            // 第 118 批：FoneClaw scroll——无障碍滚动动作优先，滑屏兜底；
            // 目录要回一份新鲜的树（不要截图），附在这里。
            "screen.scroll" -> {
                val result = controller.scrollNode(
                    eid = args.optString("eid").ifEmpty { null },
                    direction = args.optString("direction", "down"),
                    distance = args.optInt("distance", 1),
                )
                val tree = runCatching {
                    controller.dumpUiTree(verbose = false, withShot = false)
                }.getOrNull()
                if (tree != null) result.put("tree", tree.optString("elements")) else result
            }
            // 第 118 批：FoneClaw screen_run_segment——一次授权跑一段有依赖
            // 的界面操作，每步之间重新读屏，停在停止条件或重试耗尽。
            "screen.run_segment" -> ScreenSegmentCommands.runSegment(
                controller,
                segmentId = args.optString("segmentId"),
                stepsJson = args.optString("steps"),
                stopText = args.optString("stopText"),
                stopNodeId = args.optString("stopNodeId"),
                maxSteps = args.optInt("maxSteps", 20),
            )
            "device.launch" -> deviceActions.launchApp(
                pkg = args.optString("pkg").ifEmpty { null },
                label = args.optString("label").ifEmpty { null },
            )
            "device.volume" -> deviceActions.volume(
                level = args.optInt("level", -1).let { if (it < 0) null else it },
                mute = if (args.has("mute")) args.optBoolean("mute") else null,
            )
            "device.brightness" -> deviceActions.brightness(
                if (args.has("brightness")) args.optInt("brightness") else null,
            )
            "device.open_url" -> {
                val url = args.optString("url")
                if (url.isEmpty()) {
                    "open_url 需要 url"
                } else if (url.startsWith("http://") || url.startsWith("https://")) {
                    // Jarvis 自有内置浏览器（Mika）：http(s) 走它，不走系统浏览器。
                    val msg = BrowserController.open(ctx, url)
                    Thread.sleep(1500)
                    BrowserController.refreshSnapshot(3000)
                    val snap = BrowserController.lastSnapshot()
                    val snapNote = if (snap != null) {
                        "（当前页：${snap.url}${if (snap.title.isNotEmpty()) "「${snap.title}」" else ""}）"
                    } else {
                        "（页面快照还没拿到，可能还在加载）"
                    }
                    "$msg$snapNote"
                } else {
                    deviceActions.openUrl(url)
                }
            }
            "device.alarm" -> deviceActions.setAlarm(
                hour = args.optInt("hour", -1),
                minute = args.optInt("minute", -1),
                message = args.optString("message").ifEmpty { null },
            )
            "device.facts" -> deviceActions.deviceInfo()
            "device.sensors" -> deviceActions.sensors(args.optLong("timeout_ms", 1500L))
            "device.contacts" -> {
                if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    "没有通讯录权限：请到设置 → 功能自检页点「申请通讯录权限」，给了之后再查"
                } else {
                    val query = args.optString("query")
                    val limit = args.optInt("limit", 20).coerceIn(1, 100)
                    val hits = LocalCommands.queryContacts(ctx, query).take(limit)
                    if (hits.isEmpty()) {
                        "通讯录里没找到${if (query.isEmpty()) "" else "「$query」"}"
                    } else {
                        "找到 ${hits.size} 个：\n" + hits.joinToString("\n") { "${it.display}|${it.number}" }
                    }
                }
            }
            "device.dial" -> {
                // 第 110 批：FoneClaw phone_dial 1:1——number 与 contactName 二选一；
                // direct=true 直接拨出（用户 2026-12-02 定"直接打"，旧的"先问用户"
                // 规则取消）。直接拨出走"开拨号盘 → 找拨出键 → 点它"，找不到拨出键
                // 时回落 ACTION_CALL（同样不问就拨），并如实说走了哪条路。
                val contactName = args.optString("contactName")
                var number = args.optString("number")
                if (number.isEmpty() && contactName.isNotEmpty()) {
                    if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) !=
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        "没有通讯录权限：请到设置 → 功能自检页点「申请通讯录权限」，给了之后再查"
                    } else {
                        val hits = LocalCommands.queryContacts(ctx, contactName)
                        when {
                            hits.isEmpty() -> "通讯录里没找到「$contactName」"
                            hits.size > 1 -> {
                                val list = hits.take(5).joinToString("、") {
                                    "${it.display} 尾号${it.number.takeLast(4)}"
                                }
                                "找到 ${hits.size} 个叫「$contactName」的：$list。说清打给哪一个（名字或尾号），再打"
                            }
                            else -> {
                                number = hits.first().number
                                dialNumber(number, args.optBoolean("direct", false))
                            }
                        }
                    }
                } else if (number.isEmpty()) {
                    "phone_dial 需要 number 或 contactName（二选一）"
                } else {
                    dialNumber(number, args.optBoolean("direct", false))
                }
            }
            "device.connectivity" -> {
                val net = DeviceCommands.networkStatus(ctx)
                if (!net.optBoolean("online", false)) {
                    "联网状态：离线（没连上网）"
                } else {
                    val typeName = when (net.optString("type")) {
                        "wifi" -> "WiFi"
                        "cellular" -> "移动数据"
                        "ethernet" -> "有线网络"
                        else -> "未知网络"
                    }
                    val validated = if (net.optBoolean("validated", false)) "已验证，能上网" else "未验证，可能上不了网"
                    val metered = if (net.optBoolean("metered", false)) "按流量计费" else "不限流量"
                    "联网状态：在线（$typeName，$validated，$metered）"
                }
            }
            "device.battery" -> {
                val info = DeviceCommands.batteryStatus(ctx)
                if (info.has("error")) {
                    "电量读不到"
                } else {
                    val plugged = when (info.optString("plugged")) {
                        "usb" -> "（USB 充电）"
                        "ac" -> "（交流电充电）"
                        "wireless" -> "（无线充电）"
                        else -> ""
                    }
                    val save = if (info.optBoolean("power_save", false)) "，省电模式开着" else ""
                    "电量 ${info.optInt("percent")}%，${if (info.optBoolean("charging", false)) "正在充电" else "未充电"}$plugged$save"
                }
            }
            "device.apps" -> {
                val pm = ctx.packageManager
                val apps = try {
                    pm.getInstalledApplications(0)
                } catch (_: Exception) {
                    emptyList()
                }
                val lines = apps.mapNotNull { app ->
                    val label = try { pm.getApplicationLabel(app)?.toString().orEmpty() } catch (_: Exception) { "" }
                    val pkg = app.packageName.orEmpty()
                    if (label.isEmpty() || pkg.isEmpty()) null else "$label|$pkg"
                }.sorted().take(100)
                "已装应用 ${lines.size} 个（只列前 100 个）：\n" + lines.joinToString("\n")
            }
            "device.location" -> {
                val loc = DeviceCommands.requestFreshLocation(ctx)
                if (loc == null) "定位拿不到（可能没给定位权限、或定位服务没开）"
                else "位置：纬度 ${loc.latitude}，经度 ${loc.longitude}（精度约 ${loc.accuracy} 米）"
            }
            // 第 110 批：FoneClaw 通讯类工具——执行器第一次写出来。
            "device.sms.list" -> CommunicationCommands.listSms(
                ctx,
                box = args.optString("box", "inbox"),
                keyword = args.optString("keyword"),
                address = args.optString("address"),
                contact = args.optString("contact"),
                threadId = args.optString("threadId"),
                includeBody = args.optBoolean("includeBody", true),
            )
            "device.sms.send" -> CommunicationCommands.sendSms(
                ctx,
                number = args.optString("number"),
                body = args.optString("body"),
            )
            "device.call_log" -> CommunicationCommands.listCallLog(
                ctx,
                type = args.optString("type", "all"),
                limit = args.optInt("limit", 20),
            )
            "device.contacts.create" -> CommunicationCommands.createContact(
                ctx,
                displayName = args.optString("displayName"),
                phoneNumber = args.optString("phoneNumber"),
                emailAddress = args.optString("emailAddress"),
            )
            // 第 110 批：FoneClaw 设备状态工具——数值是现成的，拆成独立工具。
            "device.health_check" -> {
                val h = DeviceCommands.healthCheck(ctx)
                val mem = h.optJSONObject("memory")
                val sto = h.optJSONObject("storage")
                val bat = h.optJSONObject("battery")
                val net = h.optJSONObject("network")
                val memText = if (mem == null || mem.has("error")) "内存读不到"
                else "内存：可用 ${mem.optDouble("avail_gb")} GB / 总共 ${mem.optDouble("total_gb")} GB" +
                    if (mem.optBoolean("low_memory", false)) "（内存紧张）" else ""
                val stoText = if (sto == null || sto.has("error")) "存储读不到"
                else "存储：可用 ${sto.optDouble("avail_gb")} GB / 总共 ${sto.optDouble("total_gb")} GB"
                val batText = if (bat == null || bat.has("error")) "电量读不到"
                else "电量 ${bat.optInt("percent")}%，${if (bat.optBoolean("charging", false)) "正在充电" else "未充电"}"
                val netText = if (net == null || !net.optBoolean("online", false)) "网络：离线"
                else "网络：在线（${when (net.optString("type")) {
                    "wifi" -> "WiFi"
                    "cellular" -> "移动数据"
                    "ethernet" -> "有线网络"
                    else -> "未知网络"
                }}）"
                "设备健康快照：\n$memText\n$stoText\n$batText\n$netText"
            }
            "device.memory" -> {
                val mem = DeviceCommands.memoryStatus(ctx)
                if (mem.has("error")) "内存读不到"
                else "内存：可用 ${mem.optDouble("avail_gb")} GB / 总共 ${mem.optDouble("total_gb")} GB" +
                    if (mem.optBoolean("low_memory", false)) "（已低内存）" else "（不紧张）"
            }
            "device.storage" -> {
                val sto = DeviceCommands.storageStatus(ctx)
                if (sto.has("error")) "存储读不到"
                else "存储：可用 ${sto.optDouble("avail_gb")} GB / 总共 ${sto.optDouble("total_gb")} GB"
            }
            // 第 112 批：FoneClaw 备忘录工具（memo_* 六个，目录 1:1）。
            "memo.create" -> MemoCommands.createMemo(
                ctx,
                title = args.optString("title"),
                content = args.optString("content"),
                tags = args.optString("tags"),
                reminderAtMillis = args.optLong("reminderAtMillis", 0L),
            )
            "memo.list" -> MemoCommands.listMemos(
                ctx,
                status = args.optString("status", "active"),
                limit = args.optInt("limit", 20),
            )
            "memo.search" -> MemoCommands.searchMemos(
                ctx,
                keyword = args.optString("keyword"),
                status = args.optString("status", "active"),
                limit = args.optInt("limit", 20),
            )
            "memo.update" -> MemoCommands.updateMemo(
                ctx,
                id = args.optLong("id", 0L),
                title = args.optString("title"),
                content = args.optString("content"),
                tags = args.optString("tags"),
                status = args.optString("status"),
                reminderAtMillis = args.optLong("reminderAtMillis", 0L),
                clearReminder = args.optBoolean("clearReminder", false),
            )
            "memo.delete" -> MemoCommands.deleteMemo(ctx, id = args.optLong("id", 0L))
            "memo.mark_done" -> MemoCommands.markDone(
                ctx,
                id = args.optLong("id", 0L),
                done = args.optBoolean("done", true),
            )
            // 第 118 批：FoneClaw 长期记忆工具（memory_* 四个，目录 1:1）。
            "memory.add" -> MemoryCommands.addMemory(
                ctx,
                content = args.optString("content"),
                kind = args.optString("kind"),
                contactQuery = args.optString("contactQuery"),
                relationshipRole = args.optString("relationshipRole"),
                expiresAt = args.optString("expiresAt"),
            )
            "memory.batch" -> MemoryCommands.batchMemories(
                ctx,
                changesJson = args.optString("operations"),
            )
            "memory.remove" -> MemoryCommands.removeMemory(ctx, id = args.optLong("id", 0L))
            "memory.replace" -> MemoryCommands.replaceMemory(
                ctx,
                id = args.optLong("id", 0L),
                content = args.optString("content"),
                kind = args.optString("kind"),
                contactQuery = args.optString("contactQuery"),
                relationshipRole = args.optString("relationshipRole"),
                expiresAt = args.optString("expiresAt"),
                clearExpiry = args.optBoolean("clearExpiry", false),
            )
            // 第 118 批：FoneClaw 语音备忘工具（voice_memo_* 两个，目录 1:1）。
            "voice_memo.read" -> VoiceMemoCommands.readVoiceMemo(
                ctx,
                memoId = args.optLong("memoId", 0L),
            )
            "voice_memo.update" -> VoiceMemoCommands.updateVoiceMemo(
                ctx,
                memoId = args.optLong("memoId", 0L),
                revision = args.optLong("revision", 0L),
                summary = args.optString("summary"),
                keyPoints = args.optString("keyPoints"),
                actionItems = args.optString("actionItems"),
                navigationPlaces = args.optString("navigationPlaces"),
                chapterEdits = args.optString("chapterEdits"),
            )
            // 第 113 批：FoneClaw 邮件工具（mail_* 六个，目录 1:1；IMAP/SMTP）。
            "mail.account_list" -> MailCommands.listAccounts(
                ctx,
                query = args.optString("query"),
            )
            "mail.account_save" -> MailCommands.saveAccount(
                ctx,
                email = args.optString("email"),
                password = args.optString("password"),
                alias = args.optString("alias"),
                imapHost = args.optString("imapHost"),
                imapPort = args.optInt("imapPort", 0),
                imapSsl = args.optBoolean("imapSsl", true),
                smtpHost = args.optString("smtpHost"),
                smtpPort = args.optInt("smtpPort", 0),
                smtpSsl = args.optBoolean("smtpSsl", false),
                username = args.optString("username"),
                isDefault = args.optBoolean("isDefault", false),
            )
            "mail.list" -> MailCommands.listMail(
                ctx,
                accountId = args.optString("accountId"),
                folder = args.optString("folder", "ALL"),
                query = args.optString("query"),
                sender = args.optString("sender"),
                startLocalDateTime = args.optString("startLocalDateTime"),
                endLocalDateTime = args.optString("endLocalDateTime"),
                isRead = if (args.has("isRead")) args.optBoolean("isRead") else null,
                limit = args.optInt("limit", 20),
            )
            "mail.read" -> MailCommands.readMail(
                ctx,
                accountId = args.optString("accountId"),
                messageRef = args.optString("messageRef"),
            )
            "mail.send" -> MailCommands.sendMail(
                ctx,
                accountId = args.optString("accountId"),
                to = args.optString("to"),
                cc = args.optString("cc"),
                bcc = args.optString("bcc"),
                subject = args.optString("subject"),
                body = args.optString("body"),
                replyToRef = args.optString("replyToRef"),
                forwardRef = args.optString("forwardRef"),
                // 附件：模型可能按 schema 传逗号分隔的字符串，也可能传 JSON 数组，
                // 两种都接（MailCommands.parseAttachments 都认）。
                attachments = args.optJSONArray("attachments")
                    ?: args.optString("attachments").takeIf { it.isNotBlank() }?.let { raw ->
                        org.json.JSONArray().apply {
                            raw.split(",").forEach { p -> put(p.trim()) }
                        }
                    },
            )
            "mail.delete" -> MailCommands.deleteMail(
                ctx,
                accountId = args.optString("accountId"),
                messageRefs = args.optString("messageRefs"),
                permanent = args.optBoolean("permanent", false),
            )
            // 第 113 批：FoneClaw 日历工具（calendar_* 七个，目录 1:1；
            // 系统 CalendarContract，执行器在 command/CalendarCommands.kt）。
            "calendar.create" -> CalendarCommands.createEventTool(
                ctx,
                title = args.optString("title"),
                startLocalDateTime = args.optString("startLocalDateTime"),
                endLocalDateTime = args.optString("endLocalDateTime"),
                location = args.optString("location"),
                description = args.optString("description"),
                calendarId = args.optLong("calendarId", 0L),
                allDay = args.optBoolean("allDay", false),
                reminderMinutes = args.optInt("reminderMinutes", 30),
            )
            "calendar.delete" -> CalendarCommands.deleteEventTool(
                ctx,
                eventId = args.optLong("eventId", 0L),
            )
            "calendar.list_calendars" -> CalendarCommands.listCalendarsTool(ctx)
            "calendar.list_events" -> CalendarCommands.listEventsTool(
                ctx,
                startLocalDateTime = args.optString("startLocalDateTime"),
                endLocalDateTime = args.optString("endLocalDateTime"),
                calendarId = args.optLong("calendarId", 0L),
            )
            "calendar.open" -> CalendarCommands.openEventTool(
                ctx,
                eventId = args.optLong("eventId", 0L),
            )
            "calendar.search" -> CalendarCommands.searchEventsTool(
                ctx,
                keyword = args.optString("keyword"),
                startLocalDateTime = args.optString("startLocalDateTime"),
                endLocalDateTime = args.optString("endLocalDateTime"),
                calendarId = args.optLong("calendarId", 0L),
            )
            "calendar.update" -> CalendarCommands.updateEventTool(
                ctx,
                eventId = args.optLong("eventId", 0L),
                title = args.optString("title"),
                startLocalDateTime = args.optString("startLocalDateTime"),
                endLocalDateTime = args.optString("endLocalDateTime"),
                location = args.optString("location"),
                description = args.optString("description"),
                calendarId = args.optLong("calendarId", 0L),
                reminderMinutes = args.optInt("reminderMinutes", -2),
            )
            // 第 114 批：FoneClaw 设备控制工具（剩余 47 个）。Wi-Fi/蓝牙的
            // 直接开关在 Android 10+/13+ 上系统不让 App 代拨，执行器里先试
            // 老接口、读回核对，不成再开面板/确认框、如实报，不装成功。
            "device.alarm.modify" -> DeviceCommands.alarmModifyTool(ctx)
            "device.bluetooth.connected" -> BluetoothCommands.connectedDevices(ctx)
            "device.bluetooth.nearby" -> BluetoothCommands.nearbyDevices(
                ctx,
                includeNameless = args.optBoolean("includeNameless", false),
            )
            "device.bluetooth.pair" -> BluetoothCommands.pairDevice(
                ctx,
                mac = args.optString("mac"),
            )
            "device.bluetooth.paired" -> BluetoothCommands.pairedDevices(ctx)
            "device.bluetooth.state" -> BluetoothCommands.bluetoothState(ctx)
            "device.bluetooth.close" -> BluetoothCommands.closeBluetooth(ctx)
            "device.audit.activity" -> DeviceAuditCommands.appActivitySnapshot(ctx)
            "device.audit.permissions" -> DeviceAuditCommands.appPermissionAudit(ctx)
            "device.audit.sensitive" -> DeviceAuditCommands.appSensitiveAudit(ctx)
            "device.audit.hidden" -> DeviceAuditCommands.hiddenAppCheck(ctx)
            "device.time" -> DeviceAuditCommands.timeStatus(
                ctx,
                verifyWithNtp = args.optBoolean("verifyWithNtp", false),
            )
            "device.dnd.policy_settings" -> DeviceCommands.dndOpenPolicyTool(ctx)
            "device.dnd.set" -> DeviceCommands.dndSetModeTool(
                ctx,
                mode = args.optString("mode"),
            )
            "device.dnd.status" -> DeviceCommands.dndStatusTool(ctx)
            "device.flashlight.set" -> DeviceCommands.torchSetTool(
                ctx,
                on = args.optBoolean("enabled", false),
            )
            "device.flashlight.status" -> DeviceCommands.torchStatusTool(ctx)
            "device.flashlight.toggle" -> DeviceCommands.torchToggleTool(ctx)
            "device.permission_status" -> DeviceAuditCommands.permissionStatus(ctx)
            "device.bluetooth.open" -> BluetoothCommands.openBluetooth(ctx)
            "device.settings.open_battery_optimization" -> SystemSettingsCommands.openBatteryOptimization(
                ctx,
                appNameOrPackage = args.optString("appNameOrPackage"),
            )
            "device.settings.open_battery_saver" -> SystemSettingsCommands.openBatterySaver(ctx)
            "device.settings.open_date_time" -> SystemSettingsCommands.openDateTime(ctx)
            "device.settings.open_hotspot" -> SystemSettingsCommands.openHotspot(ctx)
            "device.settings.open_location" -> SystemSettingsCommands.openLocation(
                ctx,
                appNameOrPackage = args.optString("appNameOrPackage"),
            )
            "device.settings.set_auto_rotate" -> SystemSettingsCommands.setAutoRotate(
                ctx,
                enabled = args.optBoolean("enabled", false),
            )
            "device.settings.set_brightness" -> SystemSettingsCommands.setBrightness(
                ctx,
                mode = args.optString("mode", "manual"),
                percent = args.optInt("percent", 50),
            )
            "device.settings.set_eye_comfort" -> SystemSettingsCommands.setEyeComfort(ctx)
            "device.settings.set_font_scale" -> SystemSettingsCommands.setFontScale(
                ctx,
                scale = args.optDouble("scale", 1.0).toFloat(),
            )
            "device.settings.set_haptic" -> SystemSettingsCommands.setHapticFeedback(
                ctx,
                enabled = args.optBoolean("enabled", false),
            )
            "device.settings.set_screen_timeout" -> SystemSettingsCommands.setScreenTimeout(
                ctx,
                seconds = args.optInt("seconds", 60),
            )
            "device.settings.set_touch_sounds" -> SystemSettingsCommands.setTouchSounds(
                ctx,
                enabled = args.optBoolean("enabled", false),
            )
            "device.settings.set_user_rotation" -> SystemSettingsCommands.setUserRotation(
                ctx,
                rotation = args.optString("rotation"),
            )
            "device.settings.status" -> SystemSettingsCommands.settingsStatus(ctx)
            "device.volume.adjust" -> VolumeCommands.adjustStream(
                ctx,
                stream = args.optString("stream", "music"),
                direction = args.optString("direction"),
            )
            "device.volume.set_all_muted" -> VolumeCommands.setAllStreamsMuted(
                ctx,
                muted = args.optBoolean("muted", false),
            )
            "device.volume.set_ringer" -> VolumeCommands.setRingerMode(
                ctx,
                mode = args.optString("mode"),
            )
            "device.volume.set_stream" -> VolumeCommands.setStream(
                ctx,
                stream = args.optString("stream", "music"),
                percent = args.optInt("percent", 50),
            )
            "device.volume.set_stream_muted" -> VolumeCommands.setStreamMuted(
                ctx,
                stream = args.optString("stream", "music"),
                muted = args.optBoolean("muted", false),
            )
            "device.volume.status" -> VolumeCommands.volumeStatus(ctx)
            "device.wifi.configured" -> WifiCommands.configuredNetworks(ctx)
            "device.wifi.connect" -> WifiCommands.connect(
                ctx,
                ssid = args.optString("ssid"),
                password = args.optString("password"),
            )
            "device.wifi.disconnect" -> WifiCommands.disconnect(ctx)
            "device.wifi.forget" -> WifiCommands.forget(
                ctx,
                ssid = args.optString("ssid"),
            )
            "device.wifi.scan" -> WifiCommands.scanNetworks(ctx)
            "device.wifi.set_enabled" -> WifiCommands.setWifiEnabled(
                ctx,
                enabled = args.optBoolean("enabled", false),
            )
            "device.wifi.status" -> WifiCommands.wifiStatus(ctx)
            // 第 115 批：FoneClaw 画面与 App、位置导航、网页购物。
            // 画面类四个（get_screen_info / tap_node / input_text /
            // screenshot_take）是 Andee 工具的 FoneClaw 名字，method 直接
            // 指已有的 screen.*，上面三处只补了参数别名，这里不用新路由。
            "screen.cross_app_read" -> {
                val launched = deviceActions.launchApp(
                    pkg = args.optString("packageName").ifEmpty { null },
                    label = args.optString("appName").ifEmpty { null },
                )
                if (launched.has("error")) {
                    "打开应用失败：${launched.optString("error")}"
                } else {
                    Thread.sleep(1500)
                    controller.dumpUiTree(verbose = false, withShot = false)
                }
            }
            "camera.take_photo" -> AppCommands.takePhoto(
                ctx,
                lensFacing = args.optString("lensFacing", "auto"),
                explicitLensSelection = args.optBoolean("explicitLensSelection", false),
            )
            "camera.open_photo" -> AppCommands.openPhoto(
                ctx,
                indexFromLatest = args.optInt("indexFromLatest", 1),
            )
            "camera.open_screenshot" -> AppCommands.openScreenshot(
                ctx,
                index = args.optInt("index", 1),
                sortOrder = args.optString("sortOrder", "newest"),
            )
            "app.play_store_check" -> AppCommands.playStoreCheck(
                ctx,
                packageName = args.optString("packageName"),
            )
            "app.play_store_install" -> AppCommands.playStoreInstall(
                ctx,
                packageName = args.optString("packageName"),
                controller = controller,
            )
            "device.map_apps" -> AppCommands.listMapApps(ctx)
            "map.nearby_search" -> AppCommands.searchNearbyPlace(
                ctx,
                query = args.optString("query"),
                radiusMeters = args.optInt("radiusMeters", 5000),
                controller = controller,
            )
            "map.navigate" -> AppCommands.navigate(
                ctx,
                destination = args.optString("destination"),
                mode = args.optString("mode", "driving"),
                latitude = args.optDouble("latitude", Double.NaN).takeIf { !it.isNaN() },
                longitude = args.optDouble("longitude", Double.NaN).takeIf { !it.isNaN() },
            )
            "web.search" -> WebCommands.searchWeb(query = args.optString("query"))
            "web.fetch" -> WebCommands.fetchPage(
                url = args.optString("url"),
                maxChars = args.optInt("maxChars", 8000),
            )
            "web.shopping_compare" -> WebCommands.compareShopping(
                product = args.optString("product"),
            )
            // 第 116 批：FoneClaw 任务/工作流/快捷方式/技能/插件。
            // 任务是这次请求的内部执行清单（不是常驻待办）；工作流/快捷方式
            // 只存不跑（Jarvis 没有按触发句自动重播的快路）；技能走新建的
            // filesDir/skills/ 文件注册表（见 SkillCommands 的 KDoc，旧的
            // Room 录制技能系统不动）；插件只搜元数据、只立提案，不装。
            "task.create" -> TaskCommands.createTasks(
                ctx,
                items = args.optJSONArray("items"),
                itemsRaw = args.optString("items"),
            )
            "task.list" -> TaskCommands.listTasks(
                ctx,
                status = args.optString("status"),
                limit = args.optInt("limit", 20),
            )
            "task.update" -> TaskCommands.updateTask(
                ctx,
                taskId = args.optString("taskId"),
                status = args.optString("status"),
            )
            "workflow.save" -> WorkflowCommands.saveWorkflow(
                ctx,
                id = args.optString("id"),
                name = args.optString("name"),
                description = args.optString("description"),
                matchPhrases = args.optJSONArray("matchPhrases"),
                matchPhrasesRaw = args.optString("matchPhrases"),
                stepsJson = args.optString("stepsJson"),
            )
            "workflow.list" -> WorkflowCommands.listWorkflows(ctx)
            "workflow.delete" -> WorkflowCommands.deleteWorkflow(
                ctx,
                id = args.optString("id"),
            )
            "shortcut.save_agent_prompt" -> WorkflowCommands.saveAgentPromptShortcut(
                ctx,
                title = args.optString("title"),
                description = args.optString("description"),
                prompt = args.optString("prompt"),
            )
            "shortcut.save_direct_tool" -> WorkflowCommands.saveDirectToolShortcut(
                ctx,
                title = args.optString("title"),
                description = args.optString("description"),
                stepsJson = args.optString("stepsJson"),
            )
            // 第 118 批：FoneClaw 行程计划工具（travel_plan_* 四个，目录 1:1）。
            // 只存行程，不建日历、不订票；改行程要传当前修订号，对不上就报冲突。
            "travel_plan.create" -> TravelPlanCommands.createPlan(
                ctx,
                id = args.optString("id"),
                destination = args.optString("destination"),
                departure = args.optString("departure"),
                departureTime = args.optString("departureTime"),
                cityLegs = args.optString("cityLegs"),
                days = args.optString("days"),
                preparation = args.optString("preparation"),
                packing = args.optString("packing"),
                budget = args.optString("budget"),
                currency = args.optString("currency", "CNY"),
                travelers = args.optInt("travelers", 1),
                pace = args.optString("pace"),
                places = args.optString("places"),
                zoneId = args.optString("zoneId"),
                other = args.optString("other"),
            )
            "travel_plan.read" -> TravelPlanCommands.readPlan(
                ctx,
                id = args.optString("id"),
            )
            "travel_plan.update" -> TravelPlanCommands.updatePlan(
                ctx,
                id = args.optString("id"),
                revision = args.optInt("revision", 0),
                mode = args.optString("mode"),
                destination = args.optString("destination"),
                departure = args.optString("departure"),
                departureTime = args.optString("departureTime"),
                cityLegs = args.optString("cityLegs"),
                days = args.optString("days"),
                preparation = args.optString("preparation"),
                packing = args.optString("packing"),
                budget = args.optString("budget"),
                currency = args.optString("currency"),
                travelers = args.optInt("travelers", 0),
                pace = args.optString("pace"),
                places = args.optString("places"),
                zoneId = args.optString("zoneId"),
                other = args.optString("other"),
            )
            "travel_plan.append_days" -> TravelPlanCommands.appendDays(
                ctx,
                id = args.optString("id"),
                revision = args.optInt("revision", 0),
                newDays = args.optString("newDays"),
            )
            "skill.add" -> SkillCommands.addSkill(
                ctx,
                id = args.optString("id"),
                content = args.optString("content"),
            )
            "skill.enable" -> SkillCommands.enableSkill(
                ctx,
                // 技能工具的 id 也认 name 别名（目录里“技能名”就是 id）。
                id = args.optString("id").ifEmpty { args.optString("name") },
            )
            "skill.disable" -> SkillCommands.disableSkill(
                ctx,
                id = args.optString("id").ifEmpty { args.optString("name") },
            )
            "skill.remove" -> SkillCommands.removeSkill(
                ctx,
                id = args.optString("id").ifEmpty { args.optString("name") },
            )
            "skill.update" -> SkillCommands.updateSkill(
                ctx,
                id = args.optString("id"),
                content = args.optString("content"),
            )
            "skill.rollback" -> SkillCommands.rollbackSkill(
                ctx,
                id = args.optString("id").ifEmpty { args.optString("name") },
            )
            "skill.list" -> SkillCommands.listSkills(ctx)
            "skill.load" -> SkillCommands.loadSkillDetail(
                ctx,
                id = args.optString("id").ifEmpty { args.optString("name") },
            )
            "skill.save_draft" -> SkillCommands.saveSkillDraft(
                ctx,
                id = args.optString("id"),
                content = args.optString("content"),
            )
            "skill.preview_import" -> SkillCommands.previewSkillImport(
                ctx,
                content = args.optString("content"),
            )
            "skill.proposals_accept" -> SkillCommands.acceptSkillProposal(
                ctx,
                proposalId = args.optString("proposalId"),
            )
            "skill.proposals_reject" -> SkillCommands.rejectSkillProposal(
                ctx,
                proposalId = args.optString("proposalId"),
            )
            "skill.proposals_list" -> SkillCommands.listSkillProposals(ctx)
            "plugin.search" -> PluginCommands.searchPlugins(
                query = args.optString("query"),
            )
            "plugin.request_install" -> PluginCommands.requestInstall(
                ctx,
                pluginName = args.optString("pluginName"),
            )
            // 第 117 批：FoneClaw 系统信息（本地缓存查询）。只读缓存，不扫 live 源。
            "sysinfo.query" -> SysinfoCommands.querySysinfo(
                ctx,
                sourceType = args.optString("sourceType", "all"),
                keyword = args.optString("keyword"),
                startLocalDateTime = args.optString("startLocalDateTime"),
                endLocalDateTime = args.optString("endLocalDateTime"),
                limit = args.optInt("limit", 20),
            )
            "sysinfo.thread" -> SysinfoCommands.loadThread(
                ctx,
                threadKey = args.optString("threadKey"),
                limit = args.optInt("limit", 50),
            )
            "sysinfo.mark_reviewed" -> SysinfoCommands.markReviewed(
                ctx,
                eventIds = args.optJSONArray("eventIds"),
                eventIdsRaw = args.optString("eventIds"),
                threadKey = args.optString("threadKey"),
            )
            "sysinfo.delete" -> SysinfoCommands.deleteSysinfo(
                ctx,
                threadKey = args.optString("threadKey"),
                sourceType = args.optString("sourceType"),
                keyword = args.optString("keyword"),
                beforeLocalDateTime = args.optString("beforeLocalDateTime"),
                deleteAll = args.optBoolean("deleteAll", false),
            )
            // 第 119 批：FoneClaw 定时任务（本地自动化引擎）。
            "scheduled_task.create" -> ScheduledTaskCommands.createTask(
                ctx,
                title = args.optString("title"),
                prompt = args.optString("prompt"),
                hour = args.optInt("hour", -1),
                minute = args.optInt("minute", -1),
                repeat = args.optString("repeat", "daily"),
                daysOfWeekRaw = args.optString("daysOfWeek"),
                executionType = args.optString("executionType", "news_brief"),
                researchMode = args.optString("researchMode"),
            )
            "scheduled_task.update" -> ScheduledTaskCommands.updateTask(
                ctx,
                id = args.optString("id"),
                prompt = args.optString("prompt"),
                researchMode = args.optString("researchMode"),
            )
            "scheduled_task.delete" -> ScheduledTaskCommands.deleteTask(
                ctx,
                id = args.optString("id"),
            )
            "scheduled_task.list" -> ScheduledTaskCommands.listTasks(ctx)
            "scheduled_task.run_now" -> ScheduledTaskCommands.runNow(
                ctx,
                id = args.optString("id"),
            )
            "scheduled_task.set_enabled" -> ScheduledTaskCommands.setEnabled(
                ctx,
                id = args.optString("id"),
                enabled = args.optBoolean("enabled", true),
            )
            // Jarvis 里没有对应的执行器：如实报不支持，让模型换路线，不要假装做了。
            "device.steps" ->
                "$method 在 Jarvis 里暂不支持（没有对应的执行器），换一条路线做这件事"
            else -> "No such tool: $method"
        }
    }

    // ---------- 第 110 批：拨号 ----------

    /** 拨号盘路径：direct=false 只开拨号盘等用户点；direct=true 直接拨出。 */
    private fun dialNumber(number: String, direct: Boolean): String {
        if (!direct) {
            return try {
                val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
                "拨号盘已打开，号码 $number 已填好，等用户点拨出"
            } catch (e: Exception) {
                "拨号盘没打开：${e.message ?: e.javaClass.simpleName}"
            }
        }
        // direct=true：开拨号盘 → 在树里找拨出键 → 点它（FoneClaw phone_dial
        // 的做法）。拨号盘 1.2 秒内没起来或两轮都没找到拨出键时，回落
        // ACTION_CALL 直接拨——效果一样是"不问就拨"，并如实说走了哪条路。
        try {
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        } catch (e: Exception) {
            return "拨号盘没打开：${e.message ?: e.javaClass.simpleName}"
        }
        Thread.sleep(1200)
        for (attempt in 0 until 2) {
            val tree = runCatching { controller.dumpUiTree(verbose = false, withShot = false) }.getOrNull()
            val eid = tree?.optString("elements").orEmpty().lines().firstNotNullOfOrNull { findCallButtonEid(it) }
            if (eid != null) {
                val res = runCatching { controller.tapByEid(eid) }.getOrNull()
                return if (res?.optBoolean("completed", false) == true) {
                    "正在拨打 $number（已点拨出键）"
                } else {
                    "拨出键点了但没确认拨出去了，拨号盘还开着，点一下拨出键就能打"
                }
            }
            Thread.sleep(1000)
        }
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return try {
                val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$number")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
                "正在拨打 $number（直接拨出）"
            } catch (e: Exception) {
                "拨号盘已打开，但拨出没成：${e.message ?: e.javaClass.simpleName}"
            }
        }
        return "拨号盘已打开，但没找到拨出按钮，点一下拨出键就能打给 $number"
    }

    /**
     * 从 get_screen_element 的一行大纲里认拨出键：`e12*|ImageButton|拨打|[500,900]`。
     * 只要可点（带 *）且文案是"拨打/呼叫/拨出"，或资源 id 尾巴含 call。拨号盘标题、
     * 数字键不在此列——数字键没文案也不含 call，不会误认。
     */
    private fun findCallButtonEid(line: String): String? {
        // 行首有按深度缩进的空格（"  e12*|..."），eid 取之前必须先 trim，
        // 否则 lookupEid 的 removePrefix("e") 认不出 "  e12"，点按恒失败。
        val parts = line.split("|")
        if (parts.size < 3) return null
        val head = parts[0].trim()
        if (!head.endsWith("*")) return null
        val eid = head.trimEnd('*')
        val label = parts[2]
        val isCallButton = label.contains("拨打") || label.contains("呼叫") || label.contains("拨出") ||
            (label.startsWith("#") && label.lowercase().contains("call"))
        return if (isCallButton) eid else null
    }
}
