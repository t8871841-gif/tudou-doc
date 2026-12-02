package com.jarvis.app.brain

import android.content.Context
import com.jarvis.app.JarvisPrefs
import com.jarvis.app.net.ToolSchemas

/**
 * 第 111 批：工具审批（FoneClaw 审批模型 1:1 接入）。
 *
 * FoneClaw 给每个工具定风险分级，Jarvis 照搬这套分级与默认档：
 * LOW 自动放行；SENSITIVE_READ / DEVICE_CONTROL / EXTERNAL_EFFECT /
 * DESTRUCTIVE 默认每次确认；拒绝（DENY）永不做默认，只能用户亲手设。
 *
 * 三档的意思：
 * - AUTO（自动放行）：分发器直接跑，提示词里不提。
 * - ASK（每次确认）：分发器照常放行，大脑在调之前弹一张确认卡、等用户
 *   点按（见 LocalBrain.askApproval；卡在对话里，工具名 + 脱敏参数 +
 *   风险，同意/拒绝两个钮）。分发器里不加等待——等在循环线程上，不卡
 *   分发；卡没地方可弹（App 在后台）时才退回提示词行为：模型在对话里问。
 * - DENY（拒绝）：分发器门口拦下，返回“未获批准”，模型也从提示词
 *   里知道绝不能调、也不能换个工具绕过去。
 *
 * 存法：JarvisPrefs 里每工具一个 key（approval_<method>），值
 * "auto"/"ask"/"deny"；没存 = 按风险默认。清掉就是恢复默认。
 *
 * [RISK] 是 142 个工具的唯一事实来源：FoneClaw 目录里有的按目录分级；
 * Andee 独有的工具按同一套定义分级（只读无副作用=LOW；读隐私数据=
 * SENSITIVE_READ；改本机状态=DEVICE_CONTROL；对外生效=EXTERNAL_EFFECT；
 * 删数据=DESTRUCTIVE）。新工具加进 ToolSchemas 必须先补这一行；
 * 没补的按 SENSITIVE_READ 保守处理（默认每次确认）。
 *
 * 参数传的是分发键（method，如 device.sms.send），它是工具在 Jarvis
 * 里的唯一身份，与 ToolSchemas.methodOf 是一一对应的；提示词里出现
 * 的是模型调工具用的 name。
 */
object ToolApproval {

    enum class Risk { LOW, SENSITIVE_READ, DEVICE_CONTROL, EXTERNAL_EFFECT, DESTRUCTIVE }
    enum class Mode { AUTO, ASK, DENY }

    private val RISK: Map<String, Risk> = mapOf(
        // LOW：只读、无副作用、不读隐私——FoneClaw 目录里都是 Auto。
        "screen.ui_tree" to Risk.LOW,
        "screen.tap_id" to Risk.LOW,
        "screen.tap" to Risk.LOW,
        "screen.long_press_id" to Risk.LOW,
        "screen.long_press" to Risk.LOW,
        "screen.swipe" to Risk.LOW,
        // 第 118 批：scroll 是只读式滚动（目录原话：LOW）。
        "screen.scroll" to Risk.LOW,
        "screen.wait" to Risk.LOW,
        "screen.look_region" to Risk.LOW,
        "device.connectivity" to Risk.LOW,
        "device.steps" to Risk.LOW,
        "device.battery" to Risk.LOW,
        "device.facts" to Risk.LOW,
        "device.sensors" to Risk.LOW,
        "device.health_check" to Risk.LOW,
        "device.memory" to Risk.LOW,
        "device.storage" to Risk.LOW,
        // 第 113 批：邮件账号列表是 LOW（目录原话）；mail_list 在 Jarvis
        // 里按 SENSITIVE_READ 分级（读私人邮件内容，不是无隐私的只读）。
        "mail.account_list" to Risk.LOW,
        // 第 114 批：设备控制——只读状态类是 LOW（目录原话）。
        "device.bluetooth.state" to Risk.LOW,
        "device.time" to Risk.LOW,
        "device.dnd.status" to Risk.LOW,
        "device.flashlight.status" to Risk.LOW,
        "device.permission_status" to Risk.LOW,
        "device.settings.status" to Risk.LOW,
        "device.volume.status" to Risk.LOW,
        // 第 115 批：画面/位置/购物——打开并读屏、查 Play、查地图应用、
        // 网页搜索/抓取/比价是只读、无副作用（目录原话都是 LOW）。
        "screen.cross_app_read" to Risk.LOW,
        "app.play_store_check" to Risk.LOW,
        "device.map_apps" to Risk.LOW,
        "web.search" to Risk.LOW,
        "web.fetch" to Risk.LOW,
        "web.shopping_compare" to Risk.LOW,
        // 第 116 批：任务是内部执行清单、技能导入预览、插件只搜元数据，
        // 都是只读、无副作用（目录原话都是 LOW）。
        "task.create" to Risk.LOW,
        "task.list" to Risk.LOW,
        "task.update" to Risk.LOW,
        "skill.preview_import" to Risk.LOW,
        "plugin.search" to Risk.LOW,
        // 第 118 批：记一条、换一条记忆是 LOW（目录原话都是 Auto；只存用户
        // 说过或让记的事实，不编造）。
        "memory.add" to Risk.LOW,
        "memory.replace" to Risk.LOW,
        // 第 119 批：列定时任务是只读（目录原话 LOW）。
        "scheduled_task.list" to Risk.LOW,
        // SENSITIVE_READ：读隐私数据——FoneClaw 目录里都是 Require approval。
        // 第 117 批：系统信息查询与读会话（目录原话）。
        "sysinfo.query" to Risk.SENSITIVE_READ,
        "sysinfo.thread" to Risk.SENSITIVE_READ,
        "screen.screenshot" to Risk.SENSITIVE_READ,
        "device.apps" to Risk.SENSITIVE_READ,
        "device.location" to Risk.SENSITIVE_READ,
        "device.contacts" to Risk.SENSITIVE_READ,
        "device.call_log" to Risk.SENSITIVE_READ,
        "device.sms.list" to Risk.SENSITIVE_READ,
        // 第 112 批：备忘录——查/搜是读本地用户数据，SENSITIVE_READ。
        "memo.list" to Risk.SENSITIVE_READ,
        "memo.search" to Risk.SENSITIVE_READ,
        // 第 113 批：邮件列表/读信、日历列表/查日程是读隐私数据。
        "mail.list" to Risk.SENSITIVE_READ,
        "mail.read" to Risk.SENSITIVE_READ,
        "calendar.list_calendars" to Risk.SENSITIVE_READ,
        "calendar.list_events" to Risk.SENSITIVE_READ,
        "calendar.search" to Risk.SENSITIVE_READ,
        // 第 114 批：蓝牙设备清单、应用审计、Wi-Fi 扫描/状态/已保存网络
        // 是读隐私数据（目录原话；Wi-Fi 扫描结果能定位）。
        "device.bluetooth.connected" to Risk.SENSITIVE_READ,
        "device.bluetooth.nearby" to Risk.SENSITIVE_READ,
        "device.bluetooth.paired" to Risk.SENSITIVE_READ,
        "device.audit.activity" to Risk.SENSITIVE_READ,
        "device.audit.permissions" to Risk.SENSITIVE_READ,
        "device.audit.sensitive" to Risk.SENSITIVE_READ,
        "device.audit.hidden" to Risk.SENSITIVE_READ,
        "device.wifi.configured" to Risk.SENSITIVE_READ,
        "device.wifi.scan" to Risk.SENSITIVE_READ,
        "device.wifi.status" to Risk.SENSITIVE_READ,
        // 第 115 批：拍照、打开照片/截图、搜附近地点是读隐私数据
        // （目录原话都是 SENSITIVE_READ）。
        "camera.take_photo" to Risk.SENSITIVE_READ,
        "camera.open_photo" to Risk.SENSITIVE_READ,
        "camera.open_screenshot" to Risk.SENSITIVE_READ,
        "map.nearby_search" to Risk.SENSITIVE_READ,
        // 第 116 批：列工作流、列技能、读技能全文、列技能提案是读本地用户数据。
        "workflow.list" to Risk.SENSITIVE_READ,
        "skill.list" to Risk.SENSITIVE_READ,
        "skill.load" to Risk.SENSITIVE_READ,
        "skill.proposals_list" to Risk.SENSITIVE_READ,
        // 第 118 批：读行程计划、读语音备忘是读本地用户数据（目录原话）。
        "travel_plan.read" to Risk.SENSITIVE_READ,
        "voice_memo.read" to Risk.SENSITIVE_READ,
        // DEVICE_CONTROL：改本机状态——FoneClaw 目录里都是 Require approval。
        "screen.type" to Risk.DEVICE_CONTROL,
        "screen.global" to Risk.DEVICE_CONTROL,
        "device.launch" to Risk.DEVICE_CONTROL,
        "device.volume" to Risk.DEVICE_CONTROL,
        "device.brightness" to Risk.DEVICE_CONTROL,
        "device.open_url" to Risk.DEVICE_CONTROL,
        "device.alarm" to Risk.DEVICE_CONTROL,
        // 第 112 批：备忘录——建/改/标完成是改本机状态，DEVICE_CONTROL。
        "memo.create" to Risk.DEVICE_CONTROL,
        "memo.update" to Risk.DEVICE_CONTROL,
        "memo.mark_done" to Risk.DEVICE_CONTROL,
        // 第 113 批：存邮箱账号、建/改日程、打开日程详情是改本机状态
        // （写系统日历，不出本机；目录把建/改日程算 EXTERNAL_EFFECT，
        // Jarvis 按“改本机状态”分到 DEVICE_CONTROL）。
        "mail.account_save" to Risk.DEVICE_CONTROL,
        "calendar.create" to Risk.DEVICE_CONTROL,
        "calendar.update" to Risk.DEVICE_CONTROL,
        "calendar.open" to Risk.DEVICE_CONTROL,
        // 第 114 批：设备控制——闹钟页、蓝牙开关/配对、勿扰、手电筒、
        // 设置项开关/设置页打开、音量、Wi-Fi 开关/连/断是改本机状态
        // （目录原话都是 DEVICE_CONTROL）。
        "device.alarm.modify" to Risk.DEVICE_CONTROL,
        "device.bluetooth.pair" to Risk.DEVICE_CONTROL,
        "device.bluetooth.close" to Risk.DEVICE_CONTROL,
        "device.bluetooth.open" to Risk.DEVICE_CONTROL,
        "device.dnd.policy_settings" to Risk.DEVICE_CONTROL,
        "device.dnd.set" to Risk.DEVICE_CONTROL,
        "device.flashlight.set" to Risk.DEVICE_CONTROL,
        "device.flashlight.toggle" to Risk.DEVICE_CONTROL,
        "device.settings.open_battery_optimization" to Risk.DEVICE_CONTROL,
        "device.settings.open_battery_saver" to Risk.DEVICE_CONTROL,
        "device.settings.open_date_time" to Risk.DEVICE_CONTROL,
        "device.settings.open_hotspot" to Risk.DEVICE_CONTROL,
        "device.settings.open_location" to Risk.DEVICE_CONTROL,
        "device.settings.set_auto_rotate" to Risk.DEVICE_CONTROL,
        "device.settings.set_brightness" to Risk.DEVICE_CONTROL,
        "device.settings.set_eye_comfort" to Risk.DEVICE_CONTROL,
        "device.settings.set_font_scale" to Risk.DEVICE_CONTROL,
        "device.settings.set_haptic" to Risk.DEVICE_CONTROL,
        "device.settings.set_screen_timeout" to Risk.DEVICE_CONTROL,
        "device.settings.set_touch_sounds" to Risk.DEVICE_CONTROL,
        "device.settings.set_user_rotation" to Risk.DEVICE_CONTROL,
        "device.volume.adjust" to Risk.DEVICE_CONTROL,
        "device.volume.set_all_muted" to Risk.DEVICE_CONTROL,
        "device.volume.set_ringer" to Risk.DEVICE_CONTROL,
        "device.volume.set_stream" to Risk.DEVICE_CONTROL,
        "device.volume.set_stream_muted" to Risk.DEVICE_CONTROL,
        "device.wifi.connect" to Risk.DEVICE_CONTROL,
        "device.wifi.disconnect" to Risk.DEVICE_CONTROL,
        "device.wifi.set_enabled" to Risk.DEVICE_CONTROL,
        // 第 116 批：存工作流/快捷方式、加/启用/停用/改/回滚/存草稿技能、
        // 接受技能提案是改本机状态（目录原话都是 DEVICE_CONTROL）。
        "workflow.save" to Risk.DEVICE_CONTROL,
        "shortcut.save_agent_prompt" to Risk.DEVICE_CONTROL,
        "shortcut.save_direct_tool" to Risk.DEVICE_CONTROL,
        "skill.add" to Risk.DEVICE_CONTROL,
        "skill.enable" to Risk.DEVICE_CONTROL,
        "skill.disable" to Risk.DEVICE_CONTROL,
        "skill.update" to Risk.DEVICE_CONTROL,
        "skill.rollback" to Risk.DEVICE_CONTROL,
        "skill.save_draft" to Risk.DEVICE_CONTROL,
        "skill.proposals_accept" to Risk.DEVICE_CONTROL,
        // 第 117 批：系统信息标已读（目录原话：DEVICE_CONTROL）。
        "sysinfo.mark_reviewed" to Risk.DEVICE_CONTROL,
        // 第 118 批：跑一段界面操作、建/改/续行程计划、改语音备忘是改本机
        // 状态（目录原话都是 DEVICE_CONTROL）。
        "screen.run_segment" to Risk.DEVICE_CONTROL,
        "travel_plan.create" to Risk.DEVICE_CONTROL,
        "travel_plan.update" to Risk.DEVICE_CONTROL,
        "travel_plan.append_days" to Risk.DEVICE_CONTROL,
        "voice_memo.update" to Risk.DEVICE_CONTROL,
        // 第 119 批：手动跑一次、开关定时任务是改本机状态（目录原话 DEVICE_CONTROL）。
        "scheduled_task.run_now" to Risk.DEVICE_CONTROL,
        "scheduled_task.set_enabled" to Risk.DEVICE_CONTROL,
        // EXTERNAL_EFFECT：对外生效——FoneClaw 目录里都是 Require approval。
        "screen.submit_input" to Risk.EXTERNAL_EFFECT,
        "device.dial" to Risk.EXTERNAL_EFFECT,
        "device.sms.send" to Risk.EXTERNAL_EFFECT,
        "device.contacts.create" to Risk.EXTERNAL_EFFECT,
        // 第 113 批：发邮件是对外生效。
        "mail.send" to Risk.EXTERNAL_EFFECT,
        // 第 115 批：装应用、开导航是对外生效（目录原话）。
        "app.play_store_install" to Risk.EXTERNAL_EFFECT,
        "map.navigate" to Risk.EXTERNAL_EFFECT,
        // 第 116 批：插件安装提案是对外生效（目录原话；只立提案，不真装）。
        "plugin.request_install" to Risk.EXTERNAL_EFFECT,
        // 第 119 批：建/改定时任务是对外生效（目录原话 EXTERNAL_EFFECT；
        // 任务到点会自动跑，所以创建本身要先确认）。
        "scheduled_task.create" to Risk.EXTERNAL_EFFECT,
        "scheduled_task.update" to Risk.EXTERNAL_EFFECT,
        // DESTRUCTIVE：删数据——第 112 批之前 Jarvis 没有这类工具。
        // 第 112 批：备忘录删除（软删除也是删）是第一个 DESTRUCTIVE。
        "memo.delete" to Risk.DESTRUCTIVE,
        // 第 113 批：删邮件、删日程。
        "mail.delete" to Risk.DESTRUCTIVE,
        "calendar.delete" to Risk.DESTRUCTIVE,
        // 第 114 批：忘掉已保存的 Wi-Fi 网络（目录原话：DESTRUCTIVE）。
        "device.wifi.forget" to Risk.DESTRUCTIVE,
        // 第 116 批：删工作流、删技能、拒绝技能提案（目录原话都是 DESTRUCTIVE）。
        "workflow.delete" to Risk.DESTRUCTIVE,
        "skill.remove" to Risk.DESTRUCTIVE,
        "skill.proposals_reject" to Risk.DESTRUCTIVE,
        // 第 117 批：删系统信息缓存（目录原话：DESTRUCTIVE；只删缓存，不动原件）。
        "sysinfo.delete" to Risk.DESTRUCTIVE,
        // 第 118 批：批量改记忆、删记忆（目录原话都是 DESTRUCTIVE；批量里
        // 含删/换，一律按最严重的算）。
        "memory.batch" to Risk.DESTRUCTIVE,
        "memory.remove" to Risk.DESTRUCTIVE,
        // 第 119 批：删定时任务（目录原话 DESTRUCTIVE；触发器一起取消）。
        "scheduled_task.delete" to Risk.DESTRUCTIVE,
    )

    fun riskOf(method: String): Risk = RISK[method] ?: Risk.SENSITIVE_READ

    /** 风险对应的默认档：LOW 自动放行，其余一律每次确认。 */
    fun defaultMode(method: String): Mode =
        if (riskOf(method) == Risk.LOW) Mode.AUTO else Mode.ASK

    /** 当前档：设置里存了就用存的，没存（或存了非法值）按风险默认。 */
    fun mode(ctx: Context, method: String): Mode = when (JarvisPrefs.getToolApprovalModeRaw(ctx, method)) {
        "auto" -> Mode.AUTO
        "ask" -> Mode.ASK
        "deny" -> Mode.DENY
        else -> defaultMode(method)
    }

    fun setMode(ctx: Context, method: String, mode: Mode) {
        JarvisPrefs.setToolApprovalMode(ctx, method, mode.name.lowercase())
    }

    /**
     * 分发器门口的关（JarvisDispatcher.dispatch 开头调）：只有 DENY 拦下，
     * 其余放行。ASK 不在这里拦——见类 KDoc。
     */
    fun check(ctx: Context, method: String): Boolean = mode(ctx, method) != Mode.DENY

    /** 全部恢复默认：清掉所有 approval_* 存值，没存的就是默认。 */
    fun resetAll(ctx: Context) {
        JarvisPrefs.clearToolApprovalModes(ctx)
    }

    fun modeLabel(mode: Mode): String = when (mode) {
        Mode.AUTO -> "自动放行"
        Mode.ASK -> "每次确认"
        Mode.DENY -> "拒绝"
    }

    fun riskLabel(risk: Risk): String = when (risk) {
        Risk.LOW -> "低风险"
        Risk.SENSITIVE_READ -> "读隐私数据"
        Risk.DEVICE_CONTROL -> "改设备状态"
        Risk.EXTERNAL_EFFECT -> "对外生效"
        Risk.DESTRUCTIVE -> "删数据"
    }

    /**
     * 审批页显示用的中文名：key 是 method（审批页按 method 去重，一行
     * 一个 method），value 是 2–6 个汉字的中文名，动词开头。英文名 name
     * 只留在提示词摘要里给模型读，设置页里不出现。
     * 新工具加进 ToolSchemas 后要在这里补一行；没补的 entries() 会用
     * 英文名兜底，不留空行。
     */
    private val DISPLAY_NAME: Map<String, String> = mapOf(
        // 屏幕操作
        "screen.ui_tree" to "读屏幕元素",
        "screen.tap_id" to "按编号点屏",
        "screen.tap" to "按坐标点屏",
        "screen.long_press_id" to "按节点长按",
        "screen.long_press" to "按坐标长按",
        "screen.swipe" to "滑动屏幕",
        "screen.type" to "输入文字",
        "screen.submit_input" to "提交输入",
        "screen.wait" to "等屏幕加载",
        "screen.look_region" to "放大看区域",
        "screen.screenshot" to "截取屏幕",
        "screen.global" to "执行系统操作",
        "screen.run_segment" to "执行屏幕流程",
        "screen.cross_app_read" to "开应用读屏",
        "screen.scroll" to "滚动屏幕",
        // 设备状态（只读）
        "device.connectivity" to "查联网状态",
        "device.apps" to "列已装应用",
        "device.location" to "查当前位置",
        "device.steps" to "读计步数",
        "device.battery" to "查电量",
        "device.facts" to "查硬件信息",
        "device.sensors" to "读传感器",
        "device.memory" to "查内存",
        "device.storage" to "查存储空间",
        "device.health_check" to "整机体检",
        "device.time" to "查系统时间",
        "device.permission_status" to "查本机权限",
        // 设备动作
        "device.launch" to "打开应用",
        "device.volume" to "调媒体音量",
        "device.brightness" to "读写屏幕亮度",
        "device.open_url" to "打开链接",
        "device.alarm" to "设系统闹钟",
        "device.alarm.modify" to "改闹钟",
        "device.contacts" to "查通讯录",
        "device.contacts.create" to "新建联系人",
        "device.dial" to "打电话",
        "device.call_log" to "查通话记录",
        "device.sms.list" to "查短信",
        "device.sms.send" to "发短信",
        // 备忘 / 记忆 / 语音备忘
        "memo.create" to "新建备忘",
        "memo.list" to "列备忘",
        "memo.search" to "搜备忘",
        "memo.update" to "改备忘",
        "memo.delete" to "删备忘",
        "memo.mark_done" to "备忘标完成",
        "memory.add" to "记长期记忆",
        "memory.batch" to "批量改记忆",
        "memory.remove" to "删长期记忆",
        "memory.replace" to "换长期记忆",
        "voice_memo.read" to "读语音备忘",
        "voice_memo.update" to "改语音备忘",
        // 邮件 / 日历
        "mail.account_list" to "列邮箱账号",
        "mail.account_save" to "保存邮箱账号",
        "mail.list" to "查邮件",
        "mail.read" to "读邮件",
        "mail.send" to "发邮件",
        "mail.delete" to "删邮件",
        "calendar.create" to "新建日程",
        "calendar.delete" to "删日程",
        "calendar.list_calendars" to "列日历",
        "calendar.list_events" to "查日程",
        "calendar.open" to "打开日程",
        "calendar.search" to "搜日程",
        "calendar.update" to "改日程",
        // 蓝牙
        "device.bluetooth.connected" to "查已连蓝牙",
        "device.bluetooth.nearby" to "扫描附近蓝牙",
        "device.bluetooth.pair" to "配对蓝牙设备",
        "device.bluetooth.paired" to "列已配对蓝牙",
        "device.bluetooth.state" to "查蓝牙状态",
        "device.bluetooth.close" to "关闭蓝牙",
        "device.bluetooth.open" to "打开蓝牙",
        // 应用审计
        "device.audit.activity" to "查应用活动",
        "device.audit.permissions" to "查应用权限",
        "device.audit.sensitive" to "查敏感状态",
        "device.audit.hidden" to "查隐藏应用",
        // 勿扰 / 手电筒
        "device.dnd.policy_settings" to "开勿扰授权页",
        "device.dnd.set" to "设勿扰模式",
        "device.dnd.status" to "查勿扰状态",
        "device.flashlight.set" to "开关手电筒",
        "device.flashlight.status" to "查手电筒状态",
        "device.flashlight.toggle" to "切换手电筒",
        // 系统设置（打开设置页）
        "device.settings.open_battery_optimization" to "开电池优化页",
        "device.settings.open_battery_saver" to "打开省电设置",
        "device.settings.open_date_time" to "开日期时间页",
        "device.settings.open_hotspot" to "打开热点设置",
        "device.settings.open_location" to "打开定位设置",
        "device.settings.set_auto_rotate" to "设自动旋转",
        "device.settings.set_brightness" to "设系统亮度",
        "device.settings.set_eye_comfort" to "打开护眼设置",
        "device.settings.set_font_scale" to "设系统字号",
        "device.settings.set_haptic" to "设触感反馈",
        "device.settings.set_screen_timeout" to "设熄屏时间",
        "device.settings.set_touch_sounds" to "设触摸音效",
        "device.settings.set_user_rotation" to "锁定屏幕方向",
        "device.settings.status" to "查系统设置",
        // 音量
        "device.volume.adjust" to "调音量一档",
        "device.volume.set_all_muted" to "静音全部音量",
        "device.volume.set_ringer" to "设铃声模式",
        "device.volume.set_stream" to "设某路音量",
        "device.volume.set_stream_muted" to "静音某路音量",
        "device.volume.status" to "查音量状态",
        // 无线网
        "device.wifi.configured" to "列已存无线网",
        "device.wifi.connect" to "连无线网",
        "device.wifi.disconnect" to "断开无线网",
        "device.wifi.forget" to "忘掉无线网",
        "device.wifi.scan" to "扫描无线网",
        "device.wifi.set_enabled" to "开关无线网",
        "device.wifi.status" to "查无线网状态",
        // 相机 / 商店 / 地图 / 网页
        "camera.take_photo" to "拍照",
        "camera.open_photo" to "看相册照片",
        "camera.open_screenshot" to "看相册截图",
        "app.play_store_check" to "查商店上架",
        "app.play_store_install" to "去商店装应用",
        "device.map_apps" to "查已装地图",
        "map.nearby_search" to "搜附近地点",
        "map.navigate" to "打开导航",
        "web.search" to "上网搜索",
        "web.fetch" to "抓网页正文",
        "web.shopping_compare" to "给商品比价",
        // 任务 / 工作流 / 快捷方式
        "task.create" to "新建执行计划",
        "task.list" to "列执行计划",
        "task.update" to "改计划状态",
        "workflow.save" to "保存工作流",
        "workflow.list" to "列工作流",
        "workflow.delete" to "删工作流",
        "shortcut.save_agent_prompt" to "存对话快捷",
        "shortcut.save_direct_tool" to "存工具快捷",
        // 行程计划
        "travel_plan.create" to "新建旅行计划",
        "travel_plan.read" to "读旅行计划",
        "travel_plan.update" to "改旅行计划",
        "travel_plan.append_days" to "旅行加天数",
        // 技能
        "skill.add" to "加技能",
        "skill.enable" to "启用技能",
        "skill.disable" to "停用技能",
        "skill.remove" to "删除技能",
        "skill.update" to "更新技能",
        "skill.rollback" to "回滚技能",
        "skill.list" to "列技能",
        "skill.load" to "读技能全文",
        "skill.save_draft" to "存技能草稿",
        "skill.preview_import" to "预览技能导入",
        "skill.proposals_accept" to "接受技能提案",
        "skill.proposals_reject" to "拒绝技能提案",
        "skill.proposals_list" to "列技能提案",
        // 插件
        "plugin.search" to "搜插件",
        "plugin.request_install" to "申请装插件",
        // 系统信息
        "sysinfo.query" to "查系统信息",
        "sysinfo.thread" to "读信息会话",
        "sysinfo.mark_reviewed" to "标信息已读",
        "sysinfo.delete" to "删信息缓存",
        // 定时任务
        "scheduled_task.create" to "新建定时任务",
        "scheduled_task.update" to "改定时任务",
        "scheduled_task.delete" to "删定时任务",
        "scheduled_task.list" to "列定时任务",
        "scheduled_task.run_now" to "马上跑任务",
        "scheduled_task.set_enabled" to "开关定时任务",
    )

    /** 一条工具：(name, method, risk, displayName)，名单按 ToolSchemas 的表取，不另抄一份；displayName 是审批页显示的中文名（见 DISPLAY_NAME）。 */
    data class Entry(val name: String, val method: String, val risk: Risk, val displayName: String)

    /**
     * 全部工具，按风险分组（LOW → SENSITIVE_READ → DEVICE_CONTROL →
     * EXTERNAL_EFFECT → DESTRUCTIVE），组内保持 ToolSchemas 的顺序。
     * sortedBy 是稳定排序，组内顺序不会乱。
     */
    fun entries(): List<Entry> {
        val all = ToolSchemas.all()
        val list = ArrayList<Entry>()
        // 第 115 批：同 method 有两个名字时（FoneClaw 别名，如 get_screen_info 与
        // get_screen_element 共用 screen.ui_tree）只留第一行——审批页按 method
        // 存档位，重名行不仅多余，点按后第一行的档位文字还不会刷新。
        val seen = HashSet<String>()
        for (i in 0 until all.length()) {
            val t = all.optJSONObject(i) ?: continue
            val method = t.optString("method")
            if (method.isEmpty() || !seen.add(method)) continue
            val toolName = t.optString("name")
            list.add(Entry(toolName, method, riskOf(method), DISPLAY_NAME[method] ?: toolName))
        }
        val order = Risk.values().toList()
        return list.sortedBy { order.indexOf(it.risk) }
    }

    /**
     * 给系统提示词的审批摘要（英文，模型读）：DENY 的工具绝不能调；ASK 的
     * 工具调之前会弹确认卡等用户点按，模型不用先在对话里问（卡没地方可弹
     * 时 tool 结果会说，让模型再问）。两边都空时返回 ""，提示词里不加这一节。
     * LocalBrain.systemPrompt() 每轮经 reseatPersona() 比对，设置改了下一轮
     * 就生效，只丢一次前缀缓存（与场景切换同款代价）。
     */
    fun promptSummary(ctx: Context): String {
        val denied = ArrayList<String>()
        val asked = ArrayList<String>()
        for (e in entries()) {
            when (mode(ctx, e.method)) {
                Mode.DENY -> denied.add(e.name)
                Mode.ASK -> asked.add(e.name)
                Mode.AUTO -> {}
            }
        }
        if (denied.isEmpty() && asked.isEmpty()) return ""
        val sb = StringBuilder()
        if (denied.isNotEmpty()) {
            sb.append("Tools the user turned OFF in Settings → Tool approval — never call these, and do not work around them by doing the same thing with another tool or by hand:\n")
            denied.forEach { sb.append("- ").append(it).append('\n') }
        }
        if (asked.isNotEmpty()) {
            sb.append("Tools that need a yes first — when you call one of these, a confirmation card appears in the chat and the call waits for the user to tap Approve or Deny; do not ask in chat first, the card is the question. If the card cannot be shown, the tool result will say so — then ask the user in chat and wait for their answer before calling it again:\n")
            asked.forEach { sb.append("- ").append(it).append('\n') }
        }
        sb.append("Everything else is approved to call freely when the job needs it.")
        return sb.toString()
    }
}
