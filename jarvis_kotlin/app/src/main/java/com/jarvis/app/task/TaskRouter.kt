package com.jarvis.app.task

import android.content.Context
import com.jarvis.app.JarvisPrefs
import com.jarvis.app.data.WeatherTool

/**
 * 自动选模型·第 1 批：按任务文本定本次任务用哪个脑子。
 *
 * - 简单任务（单应用、查状态、调设置、打电话）→ GLM（glm-4v-plus；autoglm-phone 不发工具调用，2026-11-14 改）；
 * - 跨应用多步骤（找人/发消息、钱/账单、导航、多步骤、两个以上应用）→ DeepSeek
 *   （原生工具调用 + contacts_list + send_chat_message）。
 * - 打电话先判：以前 GLM 就能正常打，单应用拨号不走 DeepSeek。
 * - 拿不准默认 DeepSeek：把复杂任务误判给 GLM 的代价更大——GLM 的 do() 词汇表里
 *   没有 zoom、没有找人、没有确定性发送，接了也做不成。
 *
 * 判断是纯规则（关键字 + 应用名计数），不额外调模型、不花钱、没延迟。
 * 规则边界靠真机跑出来的例子慢慢调——自动档下每次选了谁都写进审计日志，看得见。
 * 手动档（GLM/自定义/DeepSeek）不受影响：resolve() 原样返回开关值。
 */
object TaskRouter {

    /** 一次路由的结果：用的模式 + 选它的原因（写审计用）。 */
    data class Route(val mode: String, val reason: String)

    // 打电话先判：含打电话/拨打/打给的任务一律 GLM（以前 GLM 就能正常打），
    // 优先于下面所有 DeepSeek 规则。
    private val CALL_PATTERN = Regex("打电话|打个电话|拨打|打给")

    // 人群词（收件人/找的人）：Claude 复审修法批加了老板/领导——“跟老板说一下”
    // 这类话没它进不了任务循环（isTaskText 只认明确命中的规则，没有兜底）。
    private const val PEOPLE_WORDS =
        "老婆|老公|女儿|儿子|妈妈|爸爸|老妈|老爸|朋友|同事|客户|老板|领导"

    // DeepSeek 信号：任一命中即 DeepSeek（顺序即优先级，只取第一条命中的原因）。
    // 多步骤规则不在表里（见下面的 isMultiStepTask：裸“然后/接着”不算任务）。
    private val DEEPSEEK_RULES = listOf(
        Regex("发消息|发微信|留言|发短信|发给") to "含发消息",
        Regex("转账|转钱|转.{0,6}给|付款|付钱|查账单|还款|账单") to "涉及钱/账单",
        Regex("导航|路线|怎么走|怎么去") to "含导航",
        // 找人否定预查（复审修法批）：零宽预查必须紧跟“找人”才生效，自然说法
        // 里夹个填充词就失效（“找人跟我聊天”）；改成 0–4 字间隙内不出现陪伴词
        // 才算找人，陪伴词也扩到聊聊/唠嗑/诉苦/吐槽/聊会。
        Regex("找人(?!.{0,4}(聊天|说话|倾诉|解闷|聊聊|唠嗑|诉苦|吐槽|聊会|聊会儿))|找联系人|通讯录里|在通讯录") to "需找人",
        Regex("($PEOPLE_WORDS).{0,4}(聊天|会话)") to "找人聊天",
        Regex("搜.{0,8}($PEOPLE_WORDS)") to "搜找人",
        Regex("给.{0,16}发(个|条|张)?(消息|微信|信息|短信|语音|图片|位置|红包|文件)|给.{0,16}留言|给.{0,16}问") to "给人发消息",
        Regex("($PEOPLE_WORDS).{0,4}(发|找|联系|留言)") to "找人发消息",
        Regex("(问|告诉|跟)($PEOPLE_WORDS)") to "问人/找人",
    )

    // “打开X搜/查/找/买/订”单独一档（复审修法批）：它不再是 DEEPSEEK_RULES
    // 里的一条，而是 route() 里的一个优先级位置——排在 GLM 设备规则之后、
    // GLM“只打开”规则之前。原因有二：它会把“打开设置查电量”这类设备查询
    // 也吞掉，而 GLM 的电量规则必须先赢；但 GLM 的“只打开”正则（1–8 字）
    // 又会把“打开小红书搜新乡美食”吞掉，所以“只打开”必须排在它后面。
    // matchesDeepSeekRule 里它照旧算 DeepSeek（进循环的门不变）。
    private val OPEN_RULE = Regex("打开.{0,10}?(搜|查|找|买|订)")

    // 多步骤（Claude 审出，复审修法批重写）：旧版只看“标记和动作同时出现”，
    // “我查了一下，然后你说的对”这种毫不相干的两半句也会被算成多步骤。
    // 新版要求动作跟在标记后面：“先…再”结构里动作可在句中任意处（先A再B
    // 本身就是计划）；“然后/接着/再去”后面 8 字内必须跟动作动词；“再打开”
    // 自带动作，只需提到应用名。动作表补了告诉/关闭/退出。
    private val MULTI_STEP_FIRST = Regex("先.+再")
    private val MULTI_STEP_THEN =
        Regex("(然后|接着|再去).{0,8}(打开|开启|启动|进入|发|打电话|拨打|查|搜|导航|转账|转钱|付款|付钱|告诉|关闭|退出)")
    private val MULTI_STEP_REOPEN = Regex("再打开")
    private val STEP_ACTION =
        Regex("打开|开启|启动|进入|发|打电话|拨打|查|搜|导航|转账|转钱|付款|付钱|告诉|关闭|退出")
    private fun isMultiStepTask(t: String): Boolean {
        if (MULTI_STEP_REOPEN.containsMatchIn(t)) return mentionedApps(t).isNotEmpty()
        if (MULTI_STEP_FIRST.containsMatchIn(t)) {
            return mentionedApps(t).isNotEmpty() || STEP_ACTION.containsMatchIn(t)
        }
        return MULTI_STEP_THEN.containsMatchIn(t)
    }

    /** 明确命中的 DeepSeek 规则原因；没命中返回 null（route() 末尾的“无法判断，
     * 默认 DeepSeek”不走这里）。route() 与 matchesDeepSeekRule() 共用这一处，
     * 两道门不再各管各的。 */
    private fun deepSeekReason(t: String): String? {
        if (CALL_PATTERN.containsMatchIn(t)) return null
        for ((pattern, reason) in DEEPSEEK_RULES) {
            if (pattern.containsMatchIn(t)) return reason
        }
        if (isMultiStepTask(t)) return "多步骤"
        val apps = mentionedApps(t)
        if (apps.size >= 2) return "跨应用（${apps.joinToString("、")}）"
        return null
    }

    // 跨应用：文本里出现两个以上已知应用名（长名优先排前面，避免“高德地图”被算成两个）。
    private val APP_CANONICAL = listOf(
        "高德地图" to "高德", "高德" to "高德",
        "百度地图" to "百度地图",
        "哔哩哔哩" to "哔哩哔哩", "B站" to "哔哩哔哩",
        "微信" to "微信", "支付宝" to "支付宝", "小红书" to "小红书",
        "抖音" to "抖音", "快手" to "快手", "淘宝" to "淘宝",
        "京东" to "京东", "微博" to "微博", "知乎" to "知乎",
        "闲鱼" to "闲鱼", "QQ" to "QQ", "拼多多" to "拼多多", "美团" to "美团",
    )

    // GLM 信号：单应用简单操作（设备查询/天气/调设置）。
    private val GLM_RULES = listOf(
        Regex("电量|电池|几点了|现在.{0,2}时间") to "查状态/时间",
        Regex("天气") to "查天气",
        Regex("(亮度|音量).{0,2}调|调.{0,2}(亮度|音量)|(设|订|定).{0,2}闹钟") to "调设备设置",
    )

    // “只打开一个应用”单独一条（复审修法批）：它必须排在 OPEN_RULE 后面判，
    // 否则“打开小红书搜新乡美食”会被它吞掉（“小红书搜新乡美食”正好 8 字）。
    private val OPEN_APP_PATTERN =
        Regex("^打开[\\u4e00-\\u9fa5a-zA-Z0-9]{1,8}(吧|一下|呀)?$")

    /** 只按文本路由，不看开关。优先级（复审修法批）：打电话 → DeepSeek 规则
     * → GLM 设备规则 → OPEN_RULE（打开搜/查/买/订）→ GLM“只打开”→ 默认 DeepSeek。
     * OPEN_RULE 与“只打开”夹在中间是刻意的：前者怕 GLM 设备规则被吞（“打开设置
     * 查电量”），后者怕它自己吞掉带动作的打开句（“打开小红书搜新乡美食”）。 */
    fun route(taskText: String): Route {
        val t = taskText.trim()
        // 打电话先判（用户 2026-11-13：以前 GLM 就能正常打）：含打电话/拨打/
        // 打给的任务一律 GLM，优先于下面所有 DeepSeek 规则。
        if (CALL_PATTERN.containsMatchIn(t)) return Route("glm", "打电话")
        deepSeekReason(t)?.let { return Route("deepseek", it) }
        for ((pattern, reason) in GLM_RULES) {
            if (pattern.containsMatchIn(t)) return Route("glm", reason)
        }
        if (OPEN_RULE.containsMatchIn(t)) return Route("deepseek", "打开搜/查/买/订")
        if (OPEN_APP_PATTERN.containsMatchIn(t)) return Route("glm", "只打开一个应用")
        return Route("deepseek", "无法判断，默认 DeepSeek")
    }

    /** 只认明确命中的 DeepSeek 规则（发消息/钱/账单/导航/多步骤/找人/跨应用
     * + OPEN_RULE 的打开搜/查/买/订），不认 route() 末尾的“无法判断，默认
     * DeepSeek”——普通聊天/问句不能被当成任务。供 TaskLoop.looksLikeTask 与
     * LocalCommands 用：进任务循环的门与循环里的自动选模型用同一套规则，两道
     * 门不再互相不认（2026-11-13 语音高德被聊天模型回绝的根子）。打电话先判
     * GLM（与 route() 一致），不在这里算 DeepSeek。 */
    fun matchesDeepSeekRule(text: String): Boolean {
        val t = text.trim()
        return deepSeekReason(t) != null || OPEN_RULE.containsMatchIn(t)
    }

    // ---- 意图层收敛（框架第 2 步，2026-11-13）----
    // “这是不是任务”只在这里判。原来散在四处的分类正则——TaskLoop 的四种
    // 发消息句式、LocalCommands 的 TASK_SHAPED、JarvisAgent 的 BARE_SEND——
    // 全部搬到这里，调用方只调函数，不再各自持有正则。
    // 分工（状态机不并进来）：PendingClarification / SkillResumeState /
    // TaskResumeState 管“有没有待续的事”（状态），TaskRouter 只管“这句话是
    // 什么意图”（分类）；TripLoop 管行程分类（领域内）。分发顺序见 JarvisAgent
    // .handleUtterance：澄清 → 断点续跑 → 本地指令 → 行程 → 任务 → 聊天。
    private val SEND_SHAPES = listOf(
        // 「在<应用>里/上给<人>发信息…」「给<人>发微信…」「打开/用<应用>…发/给…」。
        // M25：「发信息给老婆」——"发"在前、"给/向/跟+人名"在后的词序，SEND_TO 只认"给"在"发"前。
        // 保守优先：必须同时出现「应用或发送动作」与「收件/发送对象」两类信号才算任务；
        // 拿不准放行原流程（聊天/技能/单步指令）。
        Regex("在.{1,12}?(上|里|中).{0,10}?(给|向|跟).{1,16}?(发信息|发消息|发微信|发短信|发送|留言)"),
        Regex("(给|向|跟).{1,16}?(发微信|发信息|发消息|发短信|发送消息|发条消息)"),
        Regex("发(个|条|送)?(信息|消息|微信|短信).{0,8}?(给|向|跟).{1,16}?"),
        Regex("^(打开|开启|启动|进入|用).{1,14}?(给|向|发|帮我).{2,}"),
    )

    // 批九守卫（原 LocalCommands.TASK_SHAPED）：句中带「给<人>发信息/发消息/
    // 发微信」的多步任务句式不是单纯开应用，不能在本地指令里按应用名吞掉
    // （"打开微信给桑田发信息" 会被误当成开「微信给桑田发信息」），放行给
    // 任务路由。注意：这里只认这个窄句式，不认整套 isTaskText；调用点在
    // tryHandle 的 OPEN_APP 正前方（复审修法批移位）——提醒/日历/场景都已
    // 先试过，整套判进来会把它们抢走。
    private val SEND_SHAPE = Regex("给.{1,16}?(发信息|发消息|发微信|发短信|发送)")
    fun isSendShape(text: String): Boolean = SEND_SHAPE.containsMatchIn(text.trim())

    // 发信息缺收件人（原 JarvisAgent.BARE_SEND）：裸的“发消息/发个信息”且
    // 不带疑问词、收件人也不在动词后——先反问，不当闲聊回掉。问句不算（带吗/
    // ？/怎么/为什么等），避免“发信息要钱吗”这类求知句被误拦。
    private val BARE_SEND = Regex("^(帮我)?发(个|条)?(信息|消息|微信|短信)")
    private val BARE_SEND_QUESTION = Regex("(吗|？|\\?|怎么|为什么|为何|多少|是不是|能不能|会不会)")
    fun isBareSend(text: String): Boolean = BARE_SEND.containsMatchIn(text)
    fun isBareSendQuestion(text: String): Boolean = BARE_SEND_QUESTION.containsMatchIn(text)

    /** “这是不是任务”——唯一入口。纯聊天、单步打开应用、提问句都不算。
     * 原 TaskLoop.looksLikeTask 的整套逻辑，原样搬过来（长度门槛 3 字 +
     * 问号排除 + 四种发消息句式 + DeepSeek 规则）；TaskLoop 那边只留一个
     * 薄别名，调用方不用改。 */
    fun isTaskText(text: String): Boolean {
        val t = text.trim()
        if (t.length < 3) return false
        if (t.contains('？') || t.contains('?')) return false
        return SEND_SHAPES.any { it.containsMatchIn(t) } || matchesDeepSeekRule(t)
    }

    // ---- 以点带面（2026-12-02）：工具全搬进来之后，门不能只认发消息/
    // 跨应用几种句式——“查短信、看日程、开手电、记备忘、电量多少”全掉进
    // 纯聊天，聊天手里又没有工具，模型只能说查不到。门放宽一档：只要像
    // 是在要信息或要办事（数据词/动作词任一命中），就进任务大脑；大脑手
    // 里有全部 165 个工具，用不上的直接回答，不会硬调工具。纯闲聊（打招
    // 呼/道谢/讲笑话/问你是谁）一个词都不命中，照旧留给聊天。
    // 刻意不收的三处，留给各自定义的本地路：
    // - 天气：整句只问天气时不收，留给后面的天气块走真数据（批十），不进模型；
    // - 点一下X：不收，留给 TAP_INTENT 直接点；
    // - 裸发信息（没写给谁）：不收，留给后面的“发给谁？”反问。
    // isTaskText 不动：行程待答（notTask）与技能让行还认窄口径，别惊动它们。
    // 动作词只收多字实义形——单字“开/关/打/发/看”太散（开心、打招呼、看见
    // 全中），宁可漏网也不把闲聊都推进大脑。
    private val REQUEST_DOMAINS = listOf(
        // 设备状态（device.*）
        "电量", "电池", "内存", "存储", "空间", "信号", "网络", "流量",
        "WiFi", "wifi", "无线网", "蓝牙", "定位", "位置", "步数", "在哪", "多远",
        "手机状态", "设备状态", "体检", "耗电", "运行内存", "剩余空间",
        "几点了", "现在几点", "闹钟",
        // 短信/通话/通讯录（device.sms.* / device.call_log / device.contacts）
        "短信", "验证码", "通话记录", "来电", "未接来电", "通讯录", "联系人", "电话号码",
        // 邮件/日历（mail.* / calendar.*）
        "邮件", "收件箱", "发件箱", "日历", "日程", "会议", "待办",
        // 备忘/记忆（memo.* / memory.*）
        "备忘", "备忘录", "笔记", "便签",
        // 设备控制（device.wifi / bluetooth / volume / flashlight / dnd / settings）
        "手电", "闪光灯", "勿扰", "飞行模式", "热点", "音量", "亮度", "省电",
        // 位置/导航（device.location / map.*）
        "导航", "路线", "地图",
        // 拍照/截屏/相册（camera.* / screen.screenshot）
        "拍照", "截屏", "截图", "相册", "照片",
        // 应用（device.apps / device.launch / app.play_store_*）
        "已装应用", "安装应用", "卸载",
        // 定时/任务/技能/工作流/语音备忘（scheduled_task.* / task.* / skill.* / workflow.* / voice_memo.*）
        "定时任务", "定时", "技能", "工作流", "语音备忘",
        // 网页/比价（web.*）
        "比价",
        // 机票/航班（web.*，阶段 4：这类句子本来靠“查”动词进大脑，补词是为意图分类服务）
        "机票", "航班", "订票",
        // 系统信息（sysinfo.*）
        "系统信息",
    )
    private val REQUEST_VERBS = listOf(
        "查询", "查看", "查", "搜", "搜索", "找",
        "打开", "开启", "关闭", "调", "设置",
        "打电话", "拨打", "发信息", "发消息", "发微信", "发短信", "发送", "发给",
        "记住", "记下", "保存", "删除", "新建", "创建", "取消",
        "告诉我", "帮我", "给我",
        "订", "买", "拍", "分享", "转发", "清理", "重启", "锁屏", "静音", "提醒",
    )

    /** 像不像在要信息/要办事——进任务大脑的宽口径。只给 JarvisAgent 的大脑门用。 */
    fun looksLikeRequest(text: String): Boolean {
        val t = text.trim()
        if (t.length < 2) return false
        // 点一下X 留给 TAP_INTENT 直接点。
        if (t.startsWith("点") || t.startsWith("点击") || t.startsWith("帮我点")) return false
        val hasDomain = REQUEST_DOMAINS.any { t.contains(it) }
        val hasVerb = REQUEST_VERBS.any { t.contains(it) }
        if (!hasDomain && !hasVerb) return false
        // 整句只问天气：留给后面的天气块走真数据，不进大脑（批十）。
        if (t.contains("天气") && !hasDomain) return false
        // 裸发信息（没写给谁）：留给后面的“发给谁？”反问。
        if (isBareSend(t) && !isBareSendQuestion(t) &&
            !t.contains("给") && !t.contains("向") && !t.contains("跟")
        ) return false
        return true
    }

    /** 按开关 + 文本 + 断点定本次任务的模式：断点里有模式先沿用（续跑不换脑，
     * 中间改了开关也不影响）；手动档原样返回；"auto" 才走路由。 */
    fun resolve(ctx: Context, taskText: String, resumeMode: String? = null): Route {
        if (resumeMode == "glm" || resumeMode == "deepseek" || resumeMode == "custom") {
            return Route(resumeMode, "断点续跑沿用")
        }
        return when (val global = JarvisPrefs.getModelMode(ctx)) {
            "deepseek" -> Route("deepseek", "手动 DeepSeek")
            "custom" -> Route("custom", "手动自定义")
            "auto" -> route(taskText)
            else -> Route("glm", "手动 GLM")
        }
    }

    private fun mentionedApps(text: String): List<String> {
        val lower = text.lowercase()
        val found = linkedSetOf<String>()
        for ((name, canonical) in APP_CANONICAL) {
            if (lower.contains(name.lowercase())) found += canonical
        }
        return found.toList()
    }

    // ---- 阶段 1（2026-12-03）：单次意图判定 ----
    // handleUtterance 原先是七八个 if-return 的串联；现在每句话只判定一次意图，
    // 判定结果驱动现有各处理分支。分类器只组合现有各门函数，不发明新规则；
    // 各门判定的顺序与原 if-return 链完全一致，路由结果与现 HEAD 逐句一致
    // （验收见审查包 §4；分类结果写进审计日志，字段：原句、意图、依据）。
    // 本地指令是试探执行（tryHandle 命中即办，无独立“会不会处理”谓词），
    // 不进分类器：handleUtterance 先试 tryHandle，未命中再分类。
    enum class Intent {
        TRIP_TASK, TRIP_REVISION, TRIP_VIEW, TRIP_ANSWER, TASK, BARE_SEND, SKILL, TAP, SCREEN, WEATHER, CHAT
    }

    data class IntentResult(val intent: Intent, val evidence: String)

    // 点按与看屏的判定正则（阶段 1 从 JarvisAgent 移来，模式与语义原样不动）。
    val TAP_INTENT = Regex("^(帮我)?点(一下|击)?\\s*(.+)$")
    val SCREEN_QUESTION = Regex("(屏幕上|这上面|这是什么|这是啥|这个(按钮|图标|东西)|这上边)")

    fun classify(text: String, ctx: Context, hasSkill: Boolean): IntentResult {
        val notTask = !isTaskText(text)
        // 行程四门（顺序与原 || 链一致；阶段 3：第一门补上 notTask 守卫，与后三道对齐——
        // “帮我规划一下，再在微信上给张三发个消息”这类跨应用任务句不再被行程门截走，见审查包 §4 第 13 条 (a)）。
        if (TripLoop.looksLikeTripTask(text) && notTask) return IntentResult(Intent.TRIP_TASK, "命中行程规划句式")
        if (TripLoop.looksLikeTripRevision(text) && TripLoop.hasSavedTrip(ctx) && notTask)
            return IntentResult(Intent.TRIP_REVISION, "命中改行程句式且有已存行程")
        if (TripLoop.looksLikeTripView(text) && TripLoop.hasSavedTrip(ctx) && notTask)
            return IntentResult(Intent.TRIP_VIEW, "命中看行程句式且有已存行程")
        if (TripLoop.hasPendingQuestion(ctx) && notTask && TripLoop.looksLikeTripAnswer(text))
            return IntentResult(Intent.TRIP_ANSWER, "待问问题未答且像回答")
        if (isTaskText(text) || looksLikeRequest(text))
            return IntentResult(Intent.TASK, "命中任务句式/请求句式")
        if (isBareSend(text) && !isBareSendQuestion(text) &&
            !text.contains("给") && !text.contains("向") && !text.contains("跟")
        ) return IntentResult(Intent.BARE_SEND, "发信息缺收件人")
        if (hasSkill) return IntentResult(Intent.SKILL, "命中技能")
        val tapMatch = TAP_INTENT.find(text)
        if (tapMatch != null && tapMatch.groupValues[3].isNotBlank())
            return IntentResult(Intent.TAP, "命中点按意图：${tapMatch.groupValues[3].trim()}")
        if (SCREEN_QUESTION.containsMatchIn(text)) return IntentResult(Intent.SCREEN, "命中看屏问句")
        if (WeatherTool.looksLikeWeather(text)) return IntentResult(Intent.WEATHER, "命中天气问句")
        return IntentResult(Intent.CHAT, "无门命中，走聊天")
    }
}
