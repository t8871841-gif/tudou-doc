package com.jarvis.app

import android.content.Context
import android.content.SharedPreferences

/**
 * 二期新增：统一的设置读写（模型开关、唤醒词开关与灵敏度、打断说话开关）。
 * Key 只存本机 SharedPreferences，不写死在代码里，不上传。
 */
object JarvisPrefs {
    private const val FILE = "jarvis_settings"
    // 模型开关：GLM（默认，内置智谱）/ 自定义（用户自己填的三项）/ DeepSeek（内置 deepseek-flash）。聊天、任务、看屏都跟着走。
    private const val KEY_MODEL_MODE = "model_mode"
    // Orilo 主界面第 1 批：主界面风格 classic（默认）/ orilo，设置「主界面」里切换，两种都保留。
    private const val KEY_MAIN_STYLE = "main_ui_style"
    private const val KEY_TASK_BRAIN = "task_brain" // 旧键，仅用于迁移
    private const val KEY_CUSTOM_BASE_URL = "custom_base_url"
    private const val KEY_CUSTOM_MODEL = "custom_model"
    private const val KEY_CUSTOM_API_KEY = "custom_api_key"
    private const val KEY_DEEPSEEK_API_KEY = "deepseek_api_key"
    private const val KEY_WAKE_ENABLED = "wake_enabled"
    private const val KEY_BARGE_IN_ENABLED = "barge_in_enabled"

    // GLM 内置配置（智谱）：聊天、任务、视觉各用对应的模型，地址统一。
    const val GLM_BASE_URL = "https://open.bigmodel.cn/api/paas/v4"
    const val GLM_CHAT_MODEL = "glm-4.7-flash"
    // 2026-11-14：GLM-4V-Plus 虽然会看图，但不支持 OpenAI function calling（智谱官方
    // 模型列表里只有 GLM-4.6V 标注"原生支持工具调用"），所以永远不发 tool_calls。
    // 2026-11-14：glm-4.6v 与 glm-4v-plus 同时报 429（疑似账号额度/限流），任务与视觉
    // 一起改用免费的 glm-4.6v-flash；Flash 是否支持工具调用待真机验证，不行改回 glm-4.6v。
    const val GLM_TASK_MODEL = "glm-4.6v-flash"
    const val GLM_VISION_MODEL = "glm-4.6v-flash" // 免费；与任务模型同款，视觉不用调工具

    // DeepSeek 内置配置（Andee 默认同款）：聊天、任务、视觉都走 deepseek-flash（V4.1 Flash，带视觉）。
    const val DEEPSEEK_BASE_URL = "https://api.deepseek.com"
    const val DEEPSEEK_MODEL = "deepseek-flash"
    const val DEEPSEEK_REASONING_EFFORT = "high"

    private fun p(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 模型开关：返回 "glm"、"custom"、"deepseek" 或 "auto"，默认 "glm"。旧的 task_brain 值自动迁移。
     * "auto" 是自动选模型：聊天固定走 GLM，任务按文本路由（见 TaskRouter）。 */
    fun getModelMode(ctx: Context): String {
        val saved = p(ctx).getString(KEY_MODEL_MODE, null)
        if (saved == "glm" || saved == "custom" || saved == "deepseek" || saved == "auto") return saved
        // 旧版迁移：task_brain 里 autoglm/agnes 都算 GLM，custom 保持自定义。
        val old = p(ctx).getString(KEY_TASK_BRAIN, "autoglm") ?: "autoglm"
        val mode = if (old == "custom") "custom" else "glm"
        p(ctx).edit().putString(KEY_MODEL_MODE, mode).apply()
        return mode
    }
    fun setModelMode(ctx: Context, v: String) {
        val mode = if (v == "custom") "custom" else if (v == "deepseek") "deepseek" else if (v == "auto") "auto" else "glm"
        p(ctx).edit().putString(KEY_MODEL_MODE, mode).apply()
    }

    // ---------- Orilo 主界面风格（2026-11-15 第 1 批） ----------

    const val MAIN_STYLE_CLASSIC = "classic"
    const val MAIN_STYLE_ORILO = "orilo"

    fun getMainStyle(ctx: Context): String {
        val v = p(ctx).getString(KEY_MAIN_STYLE, MAIN_STYLE_CLASSIC) ?: MAIN_STYLE_CLASSIC
        return if (v == MAIN_STYLE_ORILO) MAIN_STYLE_ORILO else MAIN_STYLE_CLASSIC
    }
    fun setMainStyle(ctx: Context, v: String) {
        p(ctx).edit().putString(KEY_MAIN_STYLE, if (v == MAIN_STYLE_ORILO) MAIN_STYLE_ORILO else MAIN_STYLE_CLASSIC).apply()
    }
    fun isOriloStyle(ctx: Context): Boolean = getMainStyle(ctx) == MAIN_STYLE_ORILO

    // ---------- 自定义大模型（OpenAI 兼容接口，仅自定义模式使用） ----------

    fun getCustomBaseUrl(ctx: Context): String =
        p(ctx).getString(KEY_CUSTOM_BASE_URL, "") ?: ""
    fun setCustomBaseUrl(ctx: Context, v: String) {
        p(ctx).edit().putString(KEY_CUSTOM_BASE_URL, v.trim()).apply()
    }

    fun getCustomModel(ctx: Context): String =
        p(ctx).getString(KEY_CUSTOM_MODEL, "") ?: ""
    fun setCustomModel(ctx: Context, v: String) {
        p(ctx).edit().putString(KEY_CUSTOM_MODEL, v.trim()).apply()
    }

    /** API Key：GLM 与自定义共用（GLM 模式下填智谱 Key）。 */
    fun getCustomKey(ctx: Context): String = p(ctx).getString(KEY_CUSTOM_API_KEY, "") ?: ""
    fun setCustomKey(ctx: Context, key: String) {
        p(ctx).edit().putString(KEY_CUSTOM_API_KEY, key.trim()).apply()
    }

    /** DeepSeek 的 Key：单独栏位，不顶掉 GLM/自定义共用的 Key。 */
    fun getDeepSeekKey(ctx: Context): String = p(ctx).getString(KEY_DEEPSEEK_API_KEY, "") ?: ""
    fun setDeepSeekKey(ctx: Context, key: String) {
        p(ctx).edit().putString(KEY_DEEPSEEK_API_KEY, key.trim()).apply()
    }

    // ---------- 按模型开关解析出的实际配置（聊天 / 任务 / 视觉共用这套） ----------

    /** 对话用的接口地址：GLM 模式走智谱内置地址，自定义模式走用户填的地址，DeepSeek 模式走 DeepSeek 内置地址。 */
    fun getChatBaseUrl(ctx: Context): String = when (getModelMode(ctx)) {
        "custom" -> getCustomBaseUrl(ctx)
        "deepseek" -> DEEPSEEK_BASE_URL
        else -> GLM_BASE_URL
    }

    /** 对话用的模型名：GLM 模式用 glm-4.7-flash，自定义模式用用户填的模型，DeepSeek 模式用 deepseek-flash。 */
    fun getChatModel(ctx: Context): String = when (getModelMode(ctx)) {
        "custom" -> getCustomModel(ctx)
        "deepseek" -> DEEPSEEK_MODEL
        else -> GLM_CHAT_MODEL
    }

    /** 对话用的 Key：DeepSeek 模式用 DeepSeek 单独的 Key 栏位，其余两种模式共用同一个 Key 栏位。 */
    fun getChatKey(ctx: Context): String =
        if (getModelMode(ctx) == "deepseek") getDeepSeekKey(ctx) else getCustomKey(ctx)

    /** 任务用的模型名：GLM 模式用 glm-4v-plus，自定义模式用用户填的模型，DeepSeek 模式用 deepseek-flash。 */
    fun getTaskModel(ctx: Context): String = when (getModelMode(ctx)) {
        "custom" -> getCustomModel(ctx)
        "deepseek" -> DEEPSEEK_MODEL
        else -> GLM_TASK_MODEL
    }

    /** 任务用的接口地址：GLM 模式走智谱内置地址，自定义模式走用户填的地址，DeepSeek 模式走 DeepSeek 内置地址。 */
    fun getTaskBaseUrl(ctx: Context): String = when (getModelMode(ctx)) {
        "custom" -> getCustomBaseUrl(ctx)
        "deepseek" -> DEEPSEEK_BASE_URL
        else -> GLM_BASE_URL
    }

    /** 任务用的 Key：DeepSeek 模式用 DeepSeek 单独的 Key 栏位，其余两种模式共用同一个 Key 栏位。 */
    fun getTaskKey(ctx: Context): String =
        if (getModelMode(ctx) == "deepseek") getDeepSeekKey(ctx) else getCustomKey(ctx)

    fun isWakeEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_WAKE_ENABLED, false)
    fun setWakeEnabled(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_WAKE_ENABLED, on).apply()
    }

    // 2026-10-24 用户令「麦克风不要一直启动，点击再启用」：打断监听默认关——它会在每次播报时
    // 开麦，且 jk-v14 真机出现过播报被自己回声误判掐断（只见气泡没声）。要打断功能自己在设置里开。
    fun isBargeInEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_BARGE_IN_ENABLED, false)
    fun setBargeInEnabled(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_BARGE_IN_ENABLED, on).apply()
    }

    // ---------- 批九：GroundingLog（移植自 Andee）开关，默认关，设置页暂无入口 ----------

    private const val KEY_GROUNDING_ENABLED = "grounding_enabled"

    fun isGroundingEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_GROUNDING_ENABLED, false)

    // ---------- 批三：长期记忆总开关（记忆本体存独立 Room 库，与 Key 解耦） ----------

    private const val KEY_MEMORY_ENABLED = "memory_enabled"

    fun isMemoryEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_MEMORY_ENABLED, true)
    fun setMemoryEnabled(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_MEMORY_ENABLED, on).apply()
    }

    // ---------- 第二梯队批八：悬浮球贴边自动收起 ----------
    // 默认开——配合"自由摆放"一起做：摆在屏幕中间的球不受这个开关影响（只有贴边才谈得上
    // 收起），只有确实停在左右边缘时才会在空闲一段时间后收起大半，关掉就一直完整显示。
    private const val KEY_ORB_EDGE_AUTO_HIDE = "orb_edge_auto_hide"
    fun isOrbEdgeAutoHideEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_ORB_EDGE_AUTO_HIDE, true)
    fun setOrbEdgeAutoHideEnabled(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_ORB_EDGE_AUTO_HIDE, on).apply()
    }

    // ---------- 第一梯队批一：记忆语义化——自然语言隐式提取总开关 ----------
    // 独立于 KEY_MEMORY_ENABLED（总开关关了这个也不会跑）：隐式提取每轮多打一次模型请求，
    // 有费用/延迟成本，允许用户单独关掉只用显式「记住：」那条路。默认开。
    private const val KEY_MEMORY_AUTO_EXTRACT = "memory_auto_extract"

    fun isMemoryAutoExtractEnabled(ctx: Context): Boolean =
        p(ctx).getBoolean(KEY_MEMORY_AUTO_EXTRACT, true)
    fun setMemoryAutoExtractEnabled(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_MEMORY_AUTO_EXTRACT, on).apply()
    }

    // ---------- 批四：技能固化总开关（技能本体存独立 Room 库 jarvis_skills.db） ----------

    private const val KEY_SKILL_ENABLED = "skill_enabled"

    fun isSkillEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_SKILL_ENABLED, true)
    fun setSkillEnabled(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_SKILL_ENABLED, on).apply()
    }

    // ---------- 批五：端侧小模型（开关/模型路径/maxTokens/优先本地） ----------

    private const val KEY_LOCAL_ENABLED = "local_llm_enabled"
    private const val KEY_LOCAL_PATH = "local_llm_path"
    private const val KEY_LOCAL_MAX_TOKENS = "local_llm_max_tokens"
    private const val KEY_LOCAL_PREFER = "local_llm_prefer"

    fun isLocalLlmEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_LOCAL_ENABLED, false)
    fun setLocalLlmEnabled(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_LOCAL_ENABLED, on).apply()
    }

    fun getLocalLlmPath(ctx: Context): String = p(ctx).getString(KEY_LOCAL_PATH, "") ?: ""
    fun setLocalLlmPath(ctx: Context, v: String) {
        p(ctx).edit().putString(KEY_LOCAL_PATH, v.trim()).apply()
    }

    /** 上限 4096：Gemma 3n 的 .task 上下文是 4096；旧 gemma3-tudou.task 上限 1024，超了加载失败（旧桥踩过），默认仍 1024。 */
    fun getLocalMaxTokens(ctx: Context): Int = p(ctx).getInt(KEY_LOCAL_MAX_TOKENS, 1024)
    fun setLocalMaxTokens(ctx: Context, v: Int) {
        p(ctx).edit().putInt(KEY_LOCAL_MAX_TOKENS, v.coerceIn(256, 4096)).apply()
    }

    fun isLocalLlmPrefer(ctx: Context): Boolean = p(ctx).getBoolean(KEY_LOCAL_PREFER, false)
    fun setLocalLlmPrefer(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_LOCAL_PREFER, on).apply()
    }

    // ---------- 批六：主动性（播报开关/勿扰/出发提醒；晨报时间在 ReminderScheduler 自己的存储里） ----------

    private const val KEY_ANNOUNCE_ENABLED = "announce_enabled"
    private const val KEY_ANNOUNCE_CALLS = "announce_calls"
    private const val KEY_ANNOUNCE_SMS = "announce_sms"
    private const val KEY_ANNOUNCE_APPS = "announce_apps_raw"
    private const val KEY_DND_ENABLED = "dnd_enabled"
    private const val KEY_DND_START = "dnd_start_min"
    private const val KEY_DND_END = "dnd_end_min"
    private const val KEY_DEPARTURE_ENABLED = "departure_enabled"
    private const val KEY_DEPARTURE_LEAD = "departure_lead_min"

    fun isAnnounceEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_ANNOUNCE_ENABLED, false)
    fun setAnnounceEnabled(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_ANNOUNCE_ENABLED, on).apply()
    }

    fun isAnnounceCalls(ctx: Context): Boolean = p(ctx).getBoolean(KEY_ANNOUNCE_CALLS, true)
    fun setAnnounceCalls(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_ANNOUNCE_CALLS, on).apply()
    }

    fun isAnnounceSms(ctx: Context): Boolean = p(ctx).getBoolean(KEY_ANNOUNCE_SMS, true)
    fun setAnnounceSms(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_ANNOUNCE_SMS, on).apply()
    }

    fun getAnnounceAppsRaw(ctx: Context): String = p(ctx).getString(KEY_ANNOUNCE_APPS, "") ?: ""
    fun setAnnounceAppsRaw(ctx: Context, v: String) {
        p(ctx).edit().putString(KEY_ANNOUNCE_APPS, v).apply()
    }
    fun announceAppsSet(ctx: Context): Set<String> =
        getAnnounceAppsRaw(ctx).lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    fun isDndEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_DND_ENABLED, true)
    fun setDndEnabled(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_DND_ENABLED, on).apply()
    }

    fun getDndStartMin(ctx: Context): Int = p(ctx).getInt(KEY_DND_START, 22 * 60)
    fun setDndStartMin(ctx: Context, v: Int) {
        p(ctx).edit().putInt(KEY_DND_START, v.coerceIn(0, 1439)).apply()
    }

    fun getDndEndMin(ctx: Context): Int = p(ctx).getInt(KEY_DND_END, 8 * 60)
    fun setDndEndMin(ctx: Context, v: Int) {
        p(ctx).edit().putInt(KEY_DND_END, v.coerceIn(0, 1439)).apply()
    }

    /** 当前是否处于勿扰时段（支持跨夜，如 22:00–08:00）。 */
    fun isDndActive(ctx: Context): Boolean {
        if (!isDndEnabled(ctx)) return false
        val s = getDndStartMin(ctx)
        val e = getDndEndMin(ctx)
        if (s == e) return false
        val cal = java.util.Calendar.getInstance()
        val now = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        return if (s < e) now in s until e else now >= s || now < e
    }

    fun isDepartureEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_DEPARTURE_ENABLED, false)
    fun setDepartureEnabled(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_DEPARTURE_ENABLED, on).apply()
    }

    fun getDepartureLeadMin(ctx: Context): Int = p(ctx).getInt(KEY_DEPARTURE_LEAD, 30)

    // 第二梯队批六修正：这里原本打算加一份新的"晨报天气城市"设置项，后来发现下面
    // （批十那段）已经有同名的 getWeatherCity/setWeatherCity 了——两份同名函数会直接
    // 编译报错（Kotlin 不允许同一个 object 里重复声明）。晨报改接既有这份，这里不再
    // 重复定义，晨报和平时问天气现在共用同一个"默认城市"设置，不是各管各的两份。
    fun setDepartureLeadMin(ctx: Context, v: Int) {
        p(ctx).edit().putInt(KEY_DEPARTURE_LEAD, v.coerceIn(1, 720)).apply()
    }

    private const val KEY_MUTED = "tts_muted"

    // 批八：语音引擎三档——auto（云扬优先，失败重试一次再落系统）/ edge（只云扬）/ system（只系统）。
    // jk-v12 真机反馈两个声来回跳，先给用户一个能锁死的档位。
    private const val KEY_TTS_ENGINE = "tts_engine"
    fun getTtsEngine(ctx: Context): String = p(ctx).getString(KEY_TTS_ENGINE, "auto") ?: "auto"
    fun setTtsEngine(ctx: Context, v: String) {
        p(ctx).edit().putString(KEY_TTS_ENGINE, v).apply()
    }
    fun ttsEngineLabel(v: String): String = when (v) {
        "edge" -> "只用云扬"
        "system" -> "只用系统"
        else -> "自动"
    }

    // 批十：天气默认城市（问天气不带城市名时用；用户当前在新乡）
    private const val KEY_WEATHER_CITY = "weather_city"
    fun getWeatherCity(ctx: Context): String = p(ctx).getString(KEY_WEATHER_CITY, "新乡") ?: "新乡"
    fun setWeatherCity(ctx: Context, v: String) {
        p(ctx).edit().putString(KEY_WEATHER_CITY, v.ifBlank { "新乡" }).apply()
    }

    /** 批一新增：HUD 主页的静音按钮——开了就只显示文字回复，不过 EdgeTts。 */
    fun isMuted(ctx: Context): Boolean = p(ctx).getBoolean(KEY_MUTED, false)
    fun setMuted(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_MUTED, on).apply()
    }

    // ---------- 批二：语音音色/语速音调 ----------

    private const val KEY_VOICE = "tts_voice"
    private const val KEY_RATE = "tts_rate_pct" // -50..100
    private const val KEY_PITCH = "tts_pitch_hz" // -50..50，Edge 语音接受的大致区间

    fun getVoice(ctx: Context): String = p(ctx).getString(KEY_VOICE, "") ?: ""
    fun setVoice(ctx: Context, voiceId: String) {
        p(ctx).edit().putString(KEY_VOICE, voiceId).apply()
    }

    fun getRatePct(ctx: Context): Int = p(ctx).getInt(KEY_RATE, -2)
    fun setRatePct(ctx: Context, v: Int) {
        p(ctx).edit().putInt(KEY_RATE, v.coerceIn(-50, 100)).apply()
    }

    fun getPitchHz(ctx: Context): Int = p(ctx).getInt(KEY_PITCH, 0)
    fun setPitchHz(ctx: Context, v: Int) {
        p(ctx).edit().putInt(KEY_PITCH, v.coerceIn(-50, 50)).apply()
    }

    // ---------- 批二：唤醒严格度（替代原来的 0..100 滑杆） ----------

    private const val KEY_WAKE_STRICTNESS = "wake_strictness" // 0=严格 1=标准 2=宽松

    /** 0=严格（"贾维斯"须在句首且整句短）/ 1=标准（默认，句首附近）/ 2=宽松（句中任意位置）。 */
    fun getWakeStrictness(ctx: Context): Int = p(ctx).getInt(KEY_WAKE_STRICTNESS, 1)
    fun setWakeStrictness(ctx: Context, v: Int) {
        p(ctx).edit().putInt(KEY_WAKE_STRICTNESS, v.coerceIn(0, 2)).apply()
    }

    // ---------- 批二：视觉看屏配置 ----------

    private const val KEY_VISION_ENABLED = "vision_enabled"
    private const val KEY_VISION_MODEL = "vision_model" // 仅自定义模式使用（GLM 模式用内置 glm-4v-plus）
    private const val KEY_VISION_BASE = "vision_base_url" // 仅自定义模式使用（GLM 模式用内置智谱地址）
    private const val KEY_VISION_KEY = "vision_api_key" // 留空 = 复用 API Key 栏位
    private const val KEY_VISION_WHITELIST = "vision_whitelist" // 每行一个包名

    fun isVisionEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_VISION_ENABLED, true)
    fun setVisionEnabled(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_VISION_ENABLED, on).apply()
    }

    fun getVisionModel(ctx: Context): String {
        val mode = getModelMode(ctx)
        if (mode == "deepseek") return DEEPSEEK_MODEL // deepseek-flash 自带视觉
        if (mode != "custom") return GLM_VISION_MODEL
        val v = p(ctx).getString(KEY_VISION_MODEL, "") ?: ""
        return v.ifBlank { getCustomModel(ctx) }.ifBlank { GLM_VISION_MODEL }
    }
    fun setVisionModel(ctx: Context, v: String) { p(ctx).edit().putString(KEY_VISION_MODEL, v.trim()).apply() }

    fun getVisionBaseUrl(ctx: Context): String {
        val mode = getModelMode(ctx)
        if (mode == "deepseek") return DEEPSEEK_BASE_URL
        if (mode != "custom") return GLM_BASE_URL
        val v = p(ctx).getString(KEY_VISION_BASE, "") ?: ""
        return v.ifBlank { getCustomBaseUrl(ctx) }.ifBlank { GLM_BASE_URL }
    }
    fun setVisionBaseUrl(ctx: Context, v: String) { p(ctx).edit().putString(KEY_VISION_BASE, v.trim()).apply() }

    fun getVisionApiKey(ctx: Context): String {
        val v = p(ctx).getString(KEY_VISION_KEY, "") ?: ""
        // 回落到按模式开关取的 Key：DeepSeek 模式是 DeepSeek 的 Key，其余是共用 Key（行为与改前一致）。
        return v.ifBlank { getTaskKey(ctx) }
    }
    fun setVisionApiKey(ctx: Context, v: String) { p(ctx).edit().putString(KEY_VISION_KEY, v.trim()).apply() }

    fun getVisionWhitelistRaw(ctx: Context): String = p(ctx).getString(KEY_VISION_WHITELIST, "") ?: ""
    fun setVisionWhitelistRaw(ctx: Context, v: String) { p(ctx).edit().putString(KEY_VISION_WHITELIST, v).apply() }
    fun visionWhitelistSet(ctx: Context): Set<String> =
        getVisionWhitelistRaw(ctx).lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    // ---------- 批二：常驻与入口 ----------

    private const val KEY_KEEP_ALIVE = "keep_alive_enabled"
    private const val KEY_CONTINUOUS_CHAT = "continuous_chat"

    /** 开了就记住"要保持后台常驻"，下次打开 App 会自动尝试启动前台服务（不代表现在就在跑）。 */
    fun isKeepAliveEnabled(ctx: Context): Boolean = p(ctx).getBoolean(KEY_KEEP_ALIVE, false)
    fun setKeepAliveEnabled(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_KEEP_ALIVE, on).apply()
    }

    fun isContinuousChat(ctx: Context): Boolean = p(ctx).getBoolean(KEY_CONTINUOUS_CHAT, false)
    fun setContinuousChat(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean(KEY_CONTINUOUS_CHAT, on).apply()
    }

    // ---------- 第 117 批：系统信息缓存最后同步时间与缺路记录 ----------
    private const val KEY_SYSINFO_LAST_HARVEST = "sysinfo_last_harvest_ms"
    private const val KEY_SYSINFO_LAST_HARVEST_NOTE = "sysinfo_last_harvest_note"

    fun getSysinfoLastHarvest(ctx: Context): Long = p(ctx).getLong(KEY_SYSINFO_LAST_HARVEST, 0L)
    fun setSysinfoLastHarvest(ctx: Context, ms: Long) {
        p(ctx).edit().putLong(KEY_SYSINFO_LAST_HARVEST, ms).apply()
    }

    /** 上次采集时缺了哪路（空字符串 = 全采到了），查询结果头里明说。 */
    fun getSysinfoLastHarvestNote(ctx: Context): String = p(ctx).getString(KEY_SYSINFO_LAST_HARVEST_NOTE, null).orEmpty()
    fun setSysinfoLastHarvestNote(ctx: Context, note: String) {
        p(ctx).edit().putString(KEY_SYSINFO_LAST_HARVEST_NOTE, note).apply()
    }

    // ---------- 统一背景批：贾维斯档主界面背景图（图库自选） ----------
    // 存图库 URI 字符串；空 = 用内置默认静帧。URI 拿的是持久授权
    // （takePersistableUriPermission），重启后还在；授权丢了就回默认图
    // （MainActivity.refreshHomeBackground 里兜底）。
    private const val KEY_PORTRAIT_BG_URI = "portrait_bg_uri"

    fun getPortraitBgUri(ctx: Context): String = p(ctx).getString(KEY_PORTRAIT_BG_URI, "") ?: ""
    fun setPortraitBgUri(ctx: Context, v: String) {
        p(ctx).edit().putString(KEY_PORTRAIT_BG_URI, v).apply()
    }

    // ---------- 统一背景批：旧对话区背景图（只作统一背景的兜底图源） ----------
    // 统一背景后对话区不再单独设图；这个 key 不再有入口，只留作迁移：
    // 以前设过对话区图、舞台图没设时，统一背景接着用这张（MainActivity.unifiedBgUri），
    // 不用重选；恢复默认图时两个 key 一起清。授权丢了或解不出来就回默认静帧
    // （MainActivity.refreshHomeBackground 里兜底）。
    private const val KEY_DIALOGUE_BG_URI = "dialogue_bg_uri"

    fun getDialogueBgUri(ctx: Context): String = p(ctx).getString(KEY_DIALOGUE_BG_URI, "") ?: ""
    fun setDialogueBgUri(ctx: Context, v: String) {
        p(ctx).edit().putString(KEY_DIALOGUE_BG_URI, v).apply()
    }

    // ---------- 统一背景批：主界面背景动画/静态 ----------
    // 贾维斯档主界面背景用动画还是静态图；默认 false=动画。静态时一张图全屏铺满、
    // 不压黑，WebView 藏起暂停以省电；动画时 HUD WebView 全屏；横屏不受影响，永远是 WebView 全屏。
    private const val KEY_PORTRAIT_USE_STATIC = "portrait_use_static"

    fun isPortraitUseStatic(ctx: Context): Boolean = p(ctx).getBoolean(KEY_PORTRAIT_USE_STATIC, false)
    fun setPortraitUseStatic(ctx: Context, v: Boolean) {
        p(ctx).edit().putBoolean(KEY_PORTRAIT_USE_STATIC, v).apply()
    }

    // ---------- 第 90 批：动态水滴背景（默认动态 / 自定义静态图） ----------
    // 动态水滴档下的背景选择：默认 = 程序化紫色流动背景；自定义 = 图库选一张图
    // 做静态背景（背景不动，水滴还在、折射这张图）。自定义没选图时先用默认动态顶着。
    private const val KEY_ORILO_BG_MODE = "orilo_bg_mode"
    const val ORILO_BG_DEFAULT = "default"
    const val ORILO_BG_CUSTOM = "custom"

    fun getOriloBgMode(ctx: Context): String = p(ctx).getString(KEY_ORILO_BG_MODE, ORILO_BG_DEFAULT) ?: ORILO_BG_DEFAULT
    fun setOriloBgMode(ctx: Context, v: String) {
        p(ctx).edit().putString(KEY_ORILO_BG_MODE, if (v == ORILO_BG_CUSTOM) ORILO_BG_CUSTOM else ORILO_BG_DEFAULT).apply()
    }
    fun isOriloBgCustom(ctx: Context): Boolean = getOriloBgMode(ctx) == ORILO_BG_CUSTOM

    private const val KEY_ORILO_CUSTOM_BG_URI = "orilo_custom_bg_uri"

    fun getOriloCustomBgUri(ctx: Context): String = p(ctx).getString(KEY_ORILO_CUSTOM_BG_URI, "") ?: ""
    fun setOriloCustomBgUri(ctx: Context, v: String) {
        p(ctx).edit().putString(KEY_ORILO_CUSTOM_BG_URI, v).apply()
    }

    // ---------- 第 99 批：设置页背景（默认 / 自定义静态图） ----------
    // 设置页自己的背景，跟主界面/动态水滴的背景彻底分开：独立的存储 key、
    // 独立的入口、独立的读取逻辑，互不同步、互不影响。不要复用水滴背景的 key，
    // 不要在设置页里读水滴背景——“不要重复设置”指的是逻辑上只设一份、各管各的。
    private const val KEY_SETTINGS_BG_MODE = "settings_bg_mode"
    const val SETTINGS_BG_DEFAULT = "default"
    const val SETTINGS_BG_CUSTOM = "custom"

    fun getSettingsBgMode(ctx: Context): String = p(ctx).getString(KEY_SETTINGS_BG_MODE, SETTINGS_BG_DEFAULT) ?: SETTINGS_BG_DEFAULT
    fun setSettingsBgMode(ctx: Context, v: String) {
        p(ctx).edit().putString(KEY_SETTINGS_BG_MODE, if (v == SETTINGS_BG_CUSTOM) SETTINGS_BG_CUSTOM else SETTINGS_BG_DEFAULT).apply()
    }
    fun isSettingsBgCustom(ctx: Context): Boolean = getSettingsBgMode(ctx) == SETTINGS_BG_CUSTOM

    private const val KEY_SETTINGS_CUSTOM_BG_URI = "settings_custom_bg_uri"

    fun getSettingsCustomBgUri(ctx: Context): String = p(ctx).getString(KEY_SETTINGS_CUSTOM_BG_URI, "") ?: ""
    fun setSettingsCustomBgUri(ctx: Context, v: String) {
        p(ctx).edit().putString(KEY_SETTINGS_CUSTOM_BG_URI, v).apply()
    }

    // ---------- 第 111 批：工具审批（FoneClaw 审批模型） ----------
    // 每工具一个 key：approval_<method>，值 "auto"/"ask"/"deny"；没存 =
    // 按风险默认（ToolApproval.defaultMode）。清掉全部就是恢复默认。
    private const val KEY_APPROVAL_PREFIX = "approval_"

    fun getToolApprovalModeRaw(ctx: Context, method: String): String =
        p(ctx).getString(KEY_APPROVAL_PREFIX + method, "") ?: ""
    fun setToolApprovalMode(ctx: Context, method: String, mode: String) {
        p(ctx).edit().putString(KEY_APPROVAL_PREFIX + method, mode).apply()
    }
    fun clearToolApprovalModes(ctx: Context) {
        val keys = p(ctx).all.keys.filter { it.startsWith(KEY_APPROVAL_PREFIX) }
        if (keys.isEmpty()) return
        p(ctx).edit().apply { keys.forEach { remove(it) } }.apply()
    }
}
