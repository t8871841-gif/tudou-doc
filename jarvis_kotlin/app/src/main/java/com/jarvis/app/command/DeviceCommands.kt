package com.jarvis.app.command

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.jarvis.app.AuditLog
import com.jarvis.app.JarvisAccessibilityService
import java.util.Locale
import org.json.JSONObject

/**
 * 批十三新增：系统功能指令层——手电筒、截屏、锁屏这类是手机的系统功能，不是带图标的
 * 应用。用户真机反馈「打开手机手电筒」打不开：旧链路把它当应用名去翻已装应用列表，
 * 找不到就死胡同。本层在 LocalCommands 的"打开应用"之前拦截这类指令，直接调系统
 * API/无障碍全局动作办掉，语音与打字双路共用（LocalCommands.tryHandle 里调用）。
 *
 * 匹配纪律：全部用归一化后的整句精确匹配（去标点/语气词），不做模糊包含，
 * 避免吞正常聊天句。办不成如实回报原因，不装成功。
 */
object DeviceCommands {

    private val TORCH_ON = setOf(
        "打开手电筒", "开手电筒", "开启手电筒", "手电筒打开", "手电筒开启",
        "打开闪光灯", "开闪光灯", "把手电筒打开", "把手电筒开一下"
    )
    private val TORCH_OFF = setOf(
        "关手电筒", "关闭手电筒", "关掉手电筒", "手电筒关闭", "手电筒关掉",
        "关闭闪光灯", "关掉闪光灯", "把手电筒关了", "把手电筒关掉", "把手电筒关闭"
    )
    private val TORCH_TOGGLE = setOf("手电筒", "闪光灯")

    private val SCREENSHOT = setOf("截屏", "截图", "截个屏", "截一下屏", "截张屏")
    private val LOCK = setOf("锁屏", "关屏", "锁一下屏")
    private val NOTIFICATIONS = setOf("打开通知栏", "看通知", "打开通知", "显示通知")
    private val QUICK_SETTINGS = setOf("打开快捷设置", "打开控制中心", "打开设置面板")
    private val HOME = setOf("回主页", "回到桌面", "回桌面", "返回桌面")
    private val RECENTS = setOf("打开最近任务", "看最近任务", "多任务", "打开多任务")
    private val VOL_UP = setOf("音量调大", "声音大一点", "音量大一点", "调大音量", "声音调大")
    private val VOL_DOWN = setOf("音量调小", "声音小一点", "音量小一点", "调小音量", "声音调小")
    // M30：音量数值设定（Andee volume(level) 同款）：「音量调到50%」「音量50%」。
    private val VOL_SET = Regex("音量.*?(\\d+)\\s*%|音量调到\\s*(\\d+)|声音调到\\s*(\\d+)")

    // 第二梯队批五新增：WiFi/蓝牙/飞行模式/系统勿扰。
    private val WIFI_PANEL = setOf("打开wifi", "打开WiFi", "打开无线网", "开wifi", "开WiFi", "wifi设置", "WiFi设置")
    private val BT_PANEL = setOf("打开蓝牙", "开蓝牙", "蓝牙设置")
    private val AIRPLANE_PANEL = setOf("打开飞行模式", "开飞行模式", "飞行模式", "关闭飞行模式", "关飞行模式")
    private val SYS_DND_ON = setOf("打开勿扰模式", "开勿扰模式", "开启勿扰", "打开免打扰")
    private val SYS_DND_OFF = setOf("关闭勿扰模式", "关勿扰模式", "关闭免打扰", "取消勿扰")

    // 状态查询（只读数、不改系统）：电量、网络、位置、存储。
    private val BATTERY = setOf("还剩多少电", "电量多少", "电池还剩多少", "电量还剩多少", "现在多少电", "电池电量", "电量还剩多少")
    private val NETWORK = setOf("现在连的什么网", "网络状态", "连的是WiFi还是流量", "当前网络", "网络怎么样", "联网了吗", "有没有网")
    private val LOCATION = setOf("我在哪", "当前位置", "我现在在哪", "我的位置", "现在在哪")
    private val STORAGE = setOf("还剩多少存储", "存储空间还剩多少", "存储还剩多少", "存储空间", "还剩多少空间")

    // 开关：亮度（WRITE_SETTINGS 特殊权限）、静音（响铃模式）。
    private val BRIGHT_UP = setOf("亮度调亮", "屏幕亮一点", "屏幕调亮", "亮度调高", "亮度大一点", "屏幕亮一些")
    private val BRIGHT_DOWN = setOf("亮度调暗", "屏幕暗一点", "屏幕调暗", "亮度调低", "亮度小一点", "屏幕暗一些")
    private val BRIGHT_SET = Regex("亮度.*?(\\d+)\\s*%|亮度调到\\s*(\\d+)|屏幕亮度\\s*(\\d+)\\s*%")
    private val MUTE_ON = setOf("静音", "手机静音", "静音模式", "把手机静音", "开静音", "开启静音")
    private val MUTE_OFF = setOf("取消静音", "解除静音", "静音取消", "关静音", "退出静音", "关闭静音")

    fun tryHandle(ctx: Context, raw: String, speak: (String) -> Unit): Boolean {
        val t = raw.trim().trimEnd('。', '！', '!', '？', '?', ' ', '吧', '啊', '啦', '呀', '呢', '嘛')
            .removePrefix("帮我").removePrefix("请").trim()
        val bare = t.removePrefix("手机").removePrefix("打开手机").trim()
        // 「亮度调到50%」「亮度50%」这类带数字的：三个捕获组只有一个会命中，取非空的那个。
        // 必须用 matchEntire（整句匹配）不用 find：find 是子串搜索，聊天句里夹一句
        // 「亮度调到50%会不会太亮」也会误触发改亮度；整句匹配只认纯指令。
        val brightPct = (BRIGHT_SET.matchEntire(t) ?: BRIGHT_SET.matchEntire(bare))
            ?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toIntOrNull()
        // M30：音量数值同款处理。
        val volPct = (VOL_SET.matchEntire(t) ?: VOL_SET.matchEntire(bare))
            ?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toIntOrNull()

        when {
            t in TORCH_ON || bare in TORCH_ON -> { setTorch(ctx, true, speak); return true }
            t in TORCH_OFF || bare in TORCH_OFF -> { setTorch(ctx, false, speak); return true }
            t in TORCH_TOGGLE || bare in TORCH_TOGGLE -> { setTorch(ctx, !torchOn, speak); return true }
            t in SCREENSHOT -> { global(ctx, android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT, "截屏", "截好了，在相册里", speak); return true }
            t in LOCK -> { global(ctx, android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, "锁屏", "锁好了", speak); return true }
            t in NOTIFICATIONS -> { global(ctx, android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "通知栏", "通知栏打开了", speak); return true }
            t in QUICK_SETTINGS -> { global(ctx, android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS, "快捷设置", "快捷设置打开了", speak); return true }
            t in HOME -> { global(ctx, android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME, "回主页", "回主页了", speak); return true }
            t in RECENTS -> { global(ctx, android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS, "最近任务", "最近任务打开了", speak); return true }
            t in VOL_UP -> { adjustVolume(ctx, AudioManager.ADJUST_RAISE, speak); return true }
            t in VOL_DOWN -> { adjustVolume(ctx, AudioManager.ADJUST_LOWER, speak); return true }
            volPct != null -> { setVolumePct(ctx, volPct, speak); return true }
            t in WIFI_PANEL -> { openWifiPanel(ctx, speak); return true }
            t in BT_PANEL -> { openBluetoothPanel(ctx, speak); return true }
            t in AIRPLANE_PANEL -> { openAirplaneModeSettings(ctx, speak); return true }
            t in SYS_DND_ON -> { setSystemDnd(ctx, true, speak); return true }
            t in SYS_DND_OFF -> { setSystemDnd(ctx, false, speak); return true }
            // 状态查询（只读数）
            t in BATTERY || bare in BATTERY -> { reportBattery(ctx, speak); return true }
            t in NETWORK || bare in NETWORK -> { reportNetwork(ctx, speak); return true }
            t in LOCATION || bare in LOCATION -> { reportLocation(ctx, speak); return true }
            t in STORAGE || bare in STORAGE -> { reportStorage(ctx, speak); return true }
            // 开关：亮度、静音
            t in BRIGHT_UP || bare in BRIGHT_UP -> { adjustBrightness(ctx, +30, speak); return true }
            t in BRIGHT_DOWN || bare in BRIGHT_DOWN -> { adjustBrightness(ctx, -30, speak); return true }
            brightPct != null -> { setBrightnessPct(ctx, brightPct, speak); return true }
            t in MUTE_ON || bare in MUTE_ON -> { setMute(ctx, true, speak); return true }
            t in MUTE_OFF || bare in MUTE_OFF -> { setMute(ctx, false, speak); return true }
        }
        return false
    }

    // ---------- WiFi / 蓝牙：Android 10（API 29）起，普通 App 不再能直接调用
    // WifiManager.setWifiEnabled()/BluetoothAdapter.enable() 悄悄把开关拨了——系统认为
    // 这类全局网络开关必须由用户亲手点，第三方 App 最多只能把"那个面板"带到用户眼前。
    // 这里用 Settings.Panel（系统提供的快捷切换浮层，不需要额外权限），比带用户
    // 深挖"设置 > 网络和互联网"要快得多，但最后一下"点开/关"仍然需要用户自己点——
    // 如实告知，不说"已经帮你打开了"。----------

    private fun openWifiPanel(ctx: Context, speak: (String) -> Unit) {
        try {
            // Settings.Panel（快捷切换浮层）要 API 29+；minSdk 是 24，低版本退回传统设置页
            // （不是浮层，是整页，但好歹到得了开关跟前）。
            val intent = if (Build.VERSION.SDK_INT >= 29) {
                Intent(Settings.Panel.ACTION_WIFI)
            } else {
                @Suppress("DEPRECATION") Intent(Settings.ACTION_WIFI_SETTINGS)
            }
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            AuditLog.append(ctx, "系统功能", "WiFi", "已跳转系统设置（需用户自己点一下）")
            speak("WiFi 设置打开了，Android 10 起这个开关系统不让 App 代点，你自己点一下")
        } catch (e: Exception) {
            AuditLog.append(ctx, "系统功能", "WiFi", "跳转失败：${e.message}")
            speak("WiFi 设置没打开成：${e.message}")
        }
    }

    private fun openBluetoothPanel(ctx: Context, speak: (String) -> Unit) {
        try {
            // Settings.Panel 没有蓝牙项（只有 WIFI/NFC/INTERNET/VOLUME），别按 WiFi 对称硬编——
            // jk-v38 即因此行编译失败。蓝牙直接走整页设置，所有版本通用。
            val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            AuditLog.append(ctx, "系统功能", "蓝牙", "已跳转系统设置（需用户自己点一下）")
            speak("蓝牙设置打开了，同样这个开关系统不让 App 代点，你自己点一下")
        } catch (e: Exception) {
            AuditLog.append(ctx, "系统功能", "蓝牙", "跳转失败：${e.message}")
            speak("蓝牙设置没打开成：${e.message}")
        }
    }

    // ---------- 飞行模式：比 WiFi/蓝牙限制更死——普通 App 完全没有切换它的 API，
    // 连"面板"级别的半自动都没有（没有 Settings.Panel.ACTION_AIRPLANE_MODE 这种东西），
    // 唯一能做的只有带用户跳到系统设置里飞行模式那一页，让用户自己点，如实说明限制
    // 而不是假装能办。----------

    private fun openAirplaneModeSettings(ctx: Context, speak: (String) -> Unit) {
        try {
            val intent = Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            AuditLog.append(ctx, "系统功能", "飞行模式", "已跳转设置页（系统限制，无法代为切换）")
            speak("飞行模式这个开关，普通 App 没有权限直接切，系统设置页帮你打开了，自己点一下那个开关")
        } catch (e: Exception) {
            AuditLog.append(ctx, "系统功能", "飞行模式", "跳转失败：${e.message}")
            speak("设置页没打开成：${e.message}")
        }
    }

    // ---------- 系统级勿扰模式：和 JarvisPrefs 里 Announcer 自用的"时间段播报开关"是两回事——
    // 这里是真正的 Android 系统 DND（NotificationManager.setInterruptionFilter），切了之后
    // 全系统的通知声音/振动都会按 DND 规则走，不只是 Jarvis 自己安静。需要用户单独授予
    // "勿扰权限访问权"（ACCESS_NOTIFICATION_POLICY 是普通权限但这个具体操作需要特殊访问，
    // 和 NotificationListenerService 的监听权限是两个不同的开关，即使两个都在同一个
    // 设置入口附近，也必须分别申请）。----------

    private fun setSystemDnd(ctx: Context, on: Boolean, speak: (String) -> Unit) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            try {
                val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
            } catch (_: Exception) {
            }
            AuditLog.append(ctx, "系统功能", "系统勿扰", "未授权，已跳转授权页")
            speak("系统勿扰模式还没给 Jarvis 授权，设置页帮你打开了，找到 Jarvis 把权限开一下，再说一遍就行")
            return
        }
        try {
            val want = if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else NotificationManager.INTERRUPTION_FILTER_ALL
            nm.setInterruptionFilter(want)
            // H12：设完读回 currentInterruptionFilter 再报，系统没吃下就别谎报。
            val actual = nm.currentInterruptionFilter
            if (actual != want) {
                AuditLog.append(ctx, "系统功能", "系统勿扰", "设置未生效（读回 $actual）")
                speak("勿扰模式没切成，系统没吃下这个设置")
            } else {
                AuditLog.append(ctx, "系统功能", "系统勿扰", if (on) "已开启" else "已关闭")
                speak(if (on) "系统勿扰模式开了，只有重要通知会提醒" else "系统勿扰模式关了")
            }
        } catch (e: Exception) {
            AuditLog.append(ctx, "系统功能", "系统勿扰", "失败：${e.message}")
            speak("勿扰模式没切成：${e.message}")
        }
    }

    // ---------- 手电筒：CameraManager.setTorchMode，不用打开相机、不需要相机权限 ----------

    @Volatile private var torchOn = false
    @Volatile private var torchCamId: String? = null
    @Volatile private var callbackRegistered = false

    private fun setTorch(ctx: Context, on: Boolean, speak: (String) -> Unit) {
        val app = ctx.applicationContext
        val cm = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        registerCallback(app, cm)
        val id = torchCamId ?: findTorchCamera(cm)
        if (id == null) {
            speak("这台手机没找到可用的手电筒")
            AuditLog.append(ctx, "系统功能", "手电筒", "无可用闪光灯")
            return
        }
        try {
            cm.setTorchMode(id, on)
            torchOn = on
            AuditLog.append(ctx, "系统功能", "手电筒", if (on) "已打开" else "已关闭")
            speak(if (on) "手电筒开了" else "手电筒关了")
        } catch (e: Exception) {
            // 相机被其他应用占用时系统会拒绝开灯，如实说原因
            AuditLog.append(ctx, "系统功能", "手电筒", "失败：${e.message}")
            speak("手电筒没打开，可能相机正被别的应用占用")
        }
    }

    private fun findTorchCamera(cm: CameraManager): String? {
        try {
            for (id in cm.cameraIdList) {
                val has = cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                if (has) {
                    torchCamId = id
                    return id
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    /** 跟踪手电筒真实状态（含用户在快捷设置里手动开关的情况），让"切换"说法不失灵。 */
    private fun registerCallback(ctx: Context, cm: CameraManager) {
        if (callbackRegistered) return
        callbackRegistered = true
        try {
            cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    if (cameraId == torchCamId) torchOn = enabled
                }
            }, Handler(Looper.getMainLooper()))
        } catch (_: Exception) {
            // 注册失败不致命：切换退化为按内部记录的状态走
        }
    }

    // 第二梯队批六新增：场景联动——技能的 sys 步骤（见 skill/SkillRunner.kt）直接调这个，
    // 不走上面那套语音触发词匹配。[action] 用固定英文关键字（写技能脚本用），不是中文触发词，
    // 两边刻意分开：触发词要照顾"人话怎么说"，技能脚本里的 action 要照顾"好不好手写不出错"。
    private val SCENE_ACTIONS = setOf(
        "dnd_on", "dnd_off", "torch_on", "torch_off",
        "volume_up", "volume_down", "wifi_panel", "bt_panel", "airplane_settings",
        "brightness_up", "brightness_down", "mute_on", "mute_off",
        "battery", "network", "location", "storage"
    )

    /** 返回 true 表示 [action] 是认识的场景动作、已经执行过了（成功与否、详情都经 [speak] 报告）。 */
    fun runSceneAction(ctx: Context, action: String, speak: (String) -> Unit): Boolean {
        when (action) {
            "dnd_on" -> setSystemDnd(ctx, true, speak)
            "dnd_off" -> setSystemDnd(ctx, false, speak)
            "torch_on" -> setTorch(ctx, true, speak)
            "torch_off" -> setTorch(ctx, false, speak)
            "volume_up" -> adjustVolume(ctx, AudioManager.ADJUST_RAISE, speak)
            "volume_down" -> adjustVolume(ctx, AudioManager.ADJUST_LOWER, speak)
            "wifi_panel" -> openWifiPanel(ctx, speak)
            "bt_panel" -> openBluetoothPanel(ctx, speak)
            "airplane_settings" -> openAirplaneModeSettings(ctx, speak)
            "brightness_up" -> adjustBrightness(ctx, +30, speak)
            "brightness_down" -> adjustBrightness(ctx, -30, speak)
            "mute_on" -> setMute(ctx, true, speak)
            "mute_off" -> setMute(ctx, false, speak)
            "battery" -> reportBattery(ctx, speak)
            "network" -> reportNetwork(ctx, speak)
            "location" -> reportLocation(ctx, speak)
            "storage" -> reportStorage(ctx, speak)
            else -> return false
        }
        return true
    }

    /** 场景动作的合法关键字列表，给设置页"新建技能"做提示用。 */
    fun sceneActionHints(): String = SCENE_ACTIONS.joinToString("/")

    // ---------- 无障碍全局动作 ----------

    private fun global(ctx: Context, action: Int, label: String, okText: String, speak: (String) -> Unit) {
        val svc = JarvisAccessibilityService.instance
        if (svc == null) {
            speak("${label}要用无障碍服务：去设置里把 Jarvis 的无障碍打开")
            AuditLog.append(ctx, "系统功能", label, "无障碍服务未连接")
            return
        }
        val ok = try {
            svc.performGlobalAction(action)
        } catch (_: Exception) {
            false
        }
        AuditLog.append(ctx, "系统功能", label, if (ok) "已执行" else "系统拒绝")
        speak(if (ok) okText else "${label}没成，系统拒绝了这个动作")
    }

    private fun adjustVolume(ctx: Context, dir: Int, speak: (String) -> Unit) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val before = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
            // H12：调完读回实际音量再报——已经到顶/到底时音量不会变，别谎报"调大了"。
            val after = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (after == before) {
                val edge = if (dir == AudioManager.ADJUST_RAISE) "已经是最大了" else "已经是最小了"
                AuditLog.append(ctx, "系统功能", "音量", "未变（$edge，$after/$max）")
                speak("音量没变，$edge")
            } else {
                AuditLog.append(ctx, "系统功能", "音量", "调到 $after/$max")
                speak("音量调到 $after 了")
            }
        } catch (e: Exception) {
            speak("音量没调成：${e.message}")
        }
    }

    /** M30：音量数值设定（Andee volume(level) 同款）：按百分比设，写完读回再报。 */
    private fun setVolumePct(ctx: Context, pct: Int, speak: (String) -> Unit) {
        if (pct !in 0..100) {
            speak("音量要在 0 到 100 之间")
            return
        }
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val v = (pct * max / 100).coerceIn(0, max)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, v, AudioManager.FLAG_SHOW_UI)
            val actual = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (actual != v) {
                AuditLog.append(ctx, "系统功能", "音量", "数值设定未生效（读回 $actual/$max）")
                speak("音量没设成，系统没吃下这个值")
            } else {
                AuditLog.append(ctx, "系统功能", "音量", "设到 $pct%")
                speak("音量调到 $pct% 了")
            }
        } catch (e: Exception) {
            speak("音量没设成：${e.message}")
        }
    }

    // ---------- 状态查询：只读数，不改系统 ----------
    // 读数逻辑拆成返回数据的公开函数（batteryInfo / networkType / storageInfo），
    // 语音回报（report*）和原生面板「设备实时状态」区共用同一份，不各写一套。

    /** 电量：（百分比，是否在充电）。读不出来返回 null。 */
    fun batteryInfo(ctx: Context): Pair<Int, Boolean>? {
        return try {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            if (level < 0 || scale <= 0) return null
            val pct = level * 100 / scale
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            pct to charging
        } catch (_: Exception) {
            null
        }
    }

    /** 网络：当前活动网络的传输类型。返回 "WiFi" / "移动数据" / "有线网络" / "未联网"。 */
    fun networkType(ctx: Context): String {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            when {
                caps == null -> "未联网"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线网络"
                else -> "已联网"
            }
        } catch (_: Exception) {
            "未知"
        }
    }

    /** 存储：（可用 GB，总共 GB）。读不出来返回 null。 */
    fun storageInfo(ctx: Context): Pair<Double, Double>? {
        return try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val avail = stat.availableBytes.toDouble() / 1024 / 1024 / 1024
            val total = stat.totalBytes.toDouble() / 1024 / 1024 / 1024
            avail to total
        } catch (_: Exception) {
            null
        }
    }

    // ---------- 第 110 批：FoneClaw 设备状态工具 ----------
    // device_facts 里已有 RAM/存储数值、batteryInfo 有电量、networkType 有
    // 网络——这五个工具是把现成数值拆成独立工具 + 补缺的字段（省电模式、
    // 插电方式、lowMemory、validated/metered），不各写一套读数逻辑。

    private fun gb1(bytes: Long): Double = (bytes / 1073741824.0 * 10).let { Math.round(it) / 10.0 }

    /** 电量快照：百分比 / 是否充电 / 插电方式（none/usb/ac/wireless）/ 省电模式。 */
    fun batteryStatus(ctx: Context): JSONObject {
        val out = JSONObject()
        val info = batteryInfo(ctx)
        if (info == null) return out.put("error", "电量读不到")
        val (pct, charging) = info
        val plugged = try {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            when (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) {
                BatteryManager.BATTERY_PLUGGED_USB -> "usb"
                BatteryManager.BATTERY_PLUGGED_AC -> "ac"
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                else -> "none"
            }
        } catch (_: Exception) {
            "none"
        }
        val powerSave = try {
            (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode
        } catch (_: Exception) {
            false
        }
        return out
            .put("percent", pct)
            .put("charging", charging)
            .put("plugged", plugged)
            .put("power_save", powerSave)
    }

    /** 网络快照：在线与否 / 传输类型 / 是否通过连通性验证 / 是否按流量计费。 */
    fun networkStatus(ctx: Context): JSONObject {
        val out = JSONObject()
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            if (caps == null) {
                out.put("online", false).put("type", "none").put("validated", false).put("metered", false)
            } else {
                val type = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    else -> "other"
                }
                out.put("online", true)
                    .put("type", type)
                    .put("validated", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                    .put("metered", cm.isActiveNetworkMetered)
            }
        } catch (_: Exception) {
            out.put("online", false).put("type", "unknown").put("validated", false).put("metered", false)
        }
    }

    /** 内存快照：总量 / 可用 / 低内存阈值 / 是否已低内存（ActivityManager.MemoryInfo）。 */
    fun memoryStatus(ctx: Context): JSONObject {
        val out = JSONObject()
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            out.put("total_gb", gb1(mem.totalMem))
                .put("avail_gb", gb1(mem.availMem))
                .put("threshold_gb", gb1(mem.threshold))
                .put("low_memory", mem.lowMemory)
        } catch (_: Exception) {
            out.put("error", "内存读不到")
        }
    }

    /** 存储快照：总量 / 可用（StatFs，不扫描文件、不删文件）。 */
    fun storageStatus(ctx: Context): JSONObject {
        val out = JSONObject()
        return try {
            val stat = StatFs(Environment.getDataDirectory().path)
            out.put("total_gb", gb1(stat.totalBytes))
                .put("avail_gb", gb1(stat.availableBytes))
        } catch (_: Exception) {
            out.put("error", "存储读不到")
        }
    }

    /** 设备健康快照：{memory, storage, battery, network} 四块拼成一张表。 */
    fun healthCheck(ctx: Context): JSONObject =
        JSONObject()
            .put("memory", memoryStatus(ctx))
            .put("storage", storageStatus(ctx))
            .put("battery", batteryStatus(ctx))
            .put("network", networkStatus(ctx))

    /** 电量：粘性广播 ACTION_BATTERY_CHANGED，不用注册接收器、不用权限。 */
    private fun reportBattery(ctx: Context, speak: (String) -> Unit) {
        val info = batteryInfo(ctx)
        if (info == null) {
            speak("电量没读出来，系统没给数")
            return
        }
        val (pct, charging) = info
        val text = "电量 $pct%" + if (charging) "，正在充电" else "，没在充电"
        AuditLog.append(ctx, "系统功能", "电量", text)
        speak(text)
    }

    /** M30：网络连通性验证——光连上不等于能上网（欠费、 captive portal 都可能没网）。 */
    private fun networkValidated(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        } catch (_: Exception) {
            false
        }
    }

    /** 网络：看当前活动网络的传输类型（WiFi / 移动数据 / 都没有）。 */
    private fun reportNetwork(ctx: Context, speak: (String) -> Unit) {
        val t = networkType(ctx)
        if (t == "未联网") {
            AuditLog.append(ctx, "系统功能", "网络", "没联网，WiFi 和移动数据都没连上")
            speak("没联网，WiFi 和移动数据都没连上")
            return
        }
        val base = when (t) {
            "WiFi" -> "连着 WiFi"
            "移动数据" -> "用的是移动数据，没连 WiFi"
            "有线网络" -> "连着有线网络"
            else -> "联网了，但不是 WiFi 也不是移动数据"
        }
        // M30：连上但没通过连通性验证时如实说，别谎报"能上网"。
        val text = if (!networkValidated(ctx)) "$base，但上不了网" else base
        AuditLog.append(ctx, "系统功能", "网络", text)
        speak(text)
    }

    /** M30：位置时效——缓存超过 5 分钟就等最多 8 秒取新定位（Andee STALE_LOC_MS 同款）；回报带精度与定位时间。 */
    private const val STALE_LOC_MS = 5 * 60_000L

    internal fun requestFreshLocation(ctx: Context): Location? {
        return try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val latch = java.util.concurrent.CountDownLatch(1)
            var result: Location? = null
            val listener = object : android.location.LocationListener {
                override fun onLocationChanged(loc: Location) {
                    result = loc
                    latch.countDown()
                }
            }
            val looper = Looper.getMainLooper()
            var requested = false
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                try {
                    if (lm.isProviderEnabled(provider)) {
                        lm.requestLocationUpdates(provider, 0L, 0f, listener, looper)
                        requested = true
                    }
                } catch (_: Exception) {
                }
            }
            if (!requested) return null
            latch.await(8, java.util.concurrent.TimeUnit.SECONDS)
            try { lm.removeUpdates(listener) } catch (_: Exception) { }
            result
        } catch (_: Exception) {
            null
        }
    }

    /** 位置：取最后一次定位（不主动开 GPS 等新定位，秒回但可能是旧位置，如实说明）。
     *  没定位权限或系统里一条定位都没有时，如实回报，不编一个。 */
    private fun reportLocation(ctx: Context, speak: (String) -> Unit) {
        if (ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            speak("定位权限还没给：去设置里给 Jarvis 定位权限，再问我")
            return
        }
        try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val gps = try { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) } catch (_: Exception) { null }
            val net = try { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { null }
            val cached = listOfNotNull(gps, net).maxByOrNull { it.time }
            if (cached == null) {
                speak("定位还没拿到：系统里一条旧定位都没有，先打开地图定位一下")
                return
            }
            // 显式非空类型：下面分支里会重赋值，靠智能转型在 Kotlin 1.9 下不可靠。
            var loc: Location = cached
            // M30：缓存超过 5 分钟就等最多 8 秒取新定位；主线程不阻塞等，直接报旧定位+时间。
            var ageMs = System.currentTimeMillis() - loc.time
            if (ageMs > STALE_LOC_MS && Looper.myLooper() != Looper.getMainLooper()) {
                val fresh = requestFreshLocation(ctx)
                if (fresh != null) {
                    loc = fresh
                    ageMs = System.currentTimeMillis() - loc.time
                }
            }
            val lat = String.format(Locale.US, "%.4f", loc.latitude)
            val lng = String.format(Locale.US, "%.4f", loc.longitude)
            val place = try {
                Geocoder(ctx, Locale.getDefault()).getFromLocation(loc.latitude, loc.longitude, 1)
                    ?.firstOrNull()?.getAddressLine(0)
            } catch (_: Exception) { null }
            val ageText = when {
                ageMs < 60_000L -> "刚定位的"
                ageMs < 3_600_000L -> "${ageMs / 60_000L} 分钟前的定位"
                else -> "${ageMs / 3_600_000L} 小时前的定位"
            }
            val accText = if (loc.hasAccuracy()) "，精度约 ${loc.accuracy.toInt()} 米" else ""
            val text = if (!place.isNullOrBlank()) "你在$place 附近（$ageText$accText）"
                else "最后定位在北纬 $lat，东经 $lng（$ageText$accText）"
            AuditLog.append(ctx, "系统功能", "位置", text)
            speak(text)
        } catch (e: Exception) {
            speak("位置没读出来：${e.message}")
        }
    }

    /** 存储：内部存储可用/总量（StatFs，不用权限）。 */
    private fun reportStorage(ctx: Context, speak: (String) -> Unit) {
        val info = storageInfo(ctx)
        if (info == null) {
            speak("存储空间没读出来")
            return
        }
        val (avail, total) = info
        val text = "内部存储还剩 ${String.format(Locale.US, "%.1f", avail)} GB，总共 ${String.format(Locale.US, "%.1f", total)} GB"
        AuditLog.append(ctx, "系统功能", "存储", text)
        speak(text)
    }

    // ---------- 开关：亮度、静音 ----------

    /** 亮度：先切到手动模式再改值。WRITE_SETTINGS 是特殊权限，没给就带用户去授权页，
     *  不装成功。步进 30（0-255 刻度，约 12%），下限留 5，免得一暗到底黑屏。 */
    private fun adjustBrightness(ctx: Context, delta: Int, speak: (String) -> Unit) {
        if (!Settings.System.canWrite(ctx)) {
            openWriteSettings(ctx)
            speak("调亮度要先给 Jarvis 写系统设置的权限，设置页帮你打开了，开一下再说一遍")
            return
        }
        try {
            val cr = ctx.contentResolver
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val cur = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128)
            val next = (cur + delta).coerceIn(5, 255)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, next)
            // H12：写完读回再报——系统没吃下这个值时别谎报。
            val actual = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, next)
            val pct = actual * 100 / 255
            if (actual == cur && next != cur) {
                AuditLog.append(ctx, "系统功能", "亮度", "写回未生效（仍是 $pct%）")
                speak("亮度没调成，系统没吃下这个值")
            } else {
                AuditLog.append(ctx, "系统功能", "亮度", "调到 $pct%")
                speak("亮度调到 $pct% 了")
            }
        } catch (e: Exception) {
            speak("亮度没调成：${e.message}")
        }
    }

    private fun setBrightnessPct(ctx: Context, pct: Int, speak: (String) -> Unit) {
        if (pct !in 0..100) {
            speak("亮度百分比要在 0 到 100 之间")
            return
        }
        if (!Settings.System.canWrite(ctx)) {
            openWriteSettings(ctx)
            speak("调亮度要先给 Jarvis 写系统设置的权限，设置页帮你打开了，开一下再说一遍")
            return
        }
        try {
            val cr = ctx.contentResolver
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val v = (pct * 255 / 100).coerceIn(5, 255)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, v)
            // H12：写完读回再报——系统没吃下这个值时别谎报。
            val actual = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, v)
            val actualPct = actual * 100 / 255
            if (actual != v) {
                AuditLog.append(ctx, "系统功能", "亮度", "写回未生效（读回 $actualPct%）")
                speak("亮度没调成，系统没吃下这个值")
            } else {
                AuditLog.append(ctx, "系统功能", "亮度", "调到 $pct%")
                speak("亮度调到 $pct% 了")
            }
        } catch (e: Exception) {
            speak("亮度没调成：${e.message}")
        }
    }

    private fun openWriteSettings(ctx: Context) {
        try {
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = android.net.Uri.parse("package:${ctx.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        } catch (_: Exception) {
        }
        AuditLog.append(ctx, "系统功能", "亮度", "未授权，已跳转授权页")
    }

    /** 静音：改响铃模式（RINGER_MODE_SILENT），来电和通知都不响；和系统勿扰是两回事
     *  （勿扰是按规则放行重要通知，静音是全都不响）。 */
    private fun setMute(ctx: Context, on: Boolean, speak: (String) -> Unit) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.ringerMode = if (on) AudioManager.RINGER_MODE_SILENT else AudioManager.RINGER_MODE_NORMAL
            // H12：设完读回 ringerMode 再报——勿扰/系统策略可能把响铃模式顶回去。
            val want = if (on) AudioManager.RINGER_MODE_SILENT else AudioManager.RINGER_MODE_NORMAL
            if (am.ringerMode != want) {
                AuditLog.append(ctx, "系统功能", "静音", "设置未生效（读回 ${am.ringerMode}）")
                speak("静音没切成，系统把响铃模式顶回去了")
            } else {
                AuditLog.append(ctx, "系统功能", "静音", if (on) "已静音" else "已取消静音")
                speak(if (on) "静音了，来电和通知都不响了" else "静音取消了")
            }
        } catch (e: Exception) {
            speak("静音没切成：${e.message}")
        }
    }

    // ---------- 第 114 批：FoneClaw 手电筒 / 勿扰 / 闹钟工具 ----------
    // 语音版（上面）用 speak 回调回报；工具层把同一份实现包一层，收成
    // 返回字符串，不另写一套开关逻辑（手电筒的开关状态只有 torchOn 一份）。

    /** 手电筒开/关（工具版）：复用上面的 setTorch（含相机占用判断）。 */
    fun torchSetTool(ctx: Context, on: Boolean): String {
        var result = ""
        setTorch(ctx, on) { result = it }
        return result
    }

    /** 手电筒状态：有没有闪光灯 + 上次已知的开关状态。只读。 */
    fun torchStatusTool(ctx: Context): String {
        val app = ctx.applicationContext
        val cm = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        registerCallback(app, cm)
        val id = torchCamId ?: findTorchCamera(cm)
        if (id == null) return "这台手机没有手电筒"
        return "手电筒可用，当前是${if (torchOn) "开着" else "关着"}的"
    }

    /** 手电筒切换：状态未知时默认开（目录原话）。 */
    fun torchToggleTool(ctx: Context): String {
        var result = ""
        setTorch(ctx, !torchOn) { result = it }
        return result
    }

    /** 勿扰状态：有没有授权 + 当前的打扰过滤模式。只读。 */
    fun dndStatusTool(ctx: Context): String {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val granted = nm.isNotificationPolicyAccessGranted
        val filter = when (nm.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "全部放行（勿扰关）"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "仅优先打扰"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "仅闹钟"
            NotificationManager.INTERRUPTION_FILTER_NONE -> "完全静默"
            else -> "未知"
        }
        return "勿扰权限：${if (granted) "已给" else "没给"}；当前模式：$filter"
    }

    /** 打开勿扰授权设置页（目录的 dnd_open_policy_access_settings）。 */
    fun dndOpenPolicyTool(ctx: Context): String {
        val ok = runCatching {
            val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
        return if (ok) "勿扰授权设置页已打开，找到 Jarvis 把权限开一下"
        else "勿扰授权设置页没打开成"
    }

    /**
     * 设勿扰模式：off / priority / alarms / none。没授权时按目录打开
     * 授权页、如实报；设完读回核对，系统没吃下就别谎报。
     */
    fun dndSetModeTool(ctx: Context, mode: String): String {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            dndOpenPolicyTool(ctx)
            return "系统勿扰还没给 Jarvis 授权，授权页已打开，开一下再试"
        }
        val want = when (mode.trim().lowercase()) {
            "off", "all", "关闭", "关" -> NotificationManager.INTERRUPTION_FILTER_ALL
            "priority", "仅优先", "优先" -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
            "alarms", "alarms_only", "仅闹钟", "闹钟" -> NotificationManager.INTERRUPTION_FILTER_ALARMS
            "none", "完全静默", "静默" -> NotificationManager.INTERRUPTION_FILTER_NONE
            else -> return "dnd_set_mode 的 mode 只要 off / priority / alarms / none"
        }
        return try {
            nm.setInterruptionFilter(want)
            val actual = nm.currentInterruptionFilter
            if (actual != want) {
                "勿扰模式没切成，系统没吃下这个设置"
            } else {
                when (want) {
                    NotificationManager.INTERRUPTION_FILTER_ALL -> "勿扰已关（全部放行）"
                    NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "勿扰已开（仅优先打扰）"
                    NotificationManager.INTERRUPTION_FILTER_ALARMS -> "勿扰已开（仅闹钟）"
                    else -> "勿扰已开（完全静默）"
                }
            }
        } catch (e: Exception) {
            "勿扰模式没切成：${e.message}"
        }
    }

    /**
     * 打开系统时钟的闹钟列表页：Android 没有改已有闹钟的公开 API，
     * 目录原话——只导航过去让用户自己改。
     */
    fun alarmModifyTool(ctx: Context): String {
        val ok = runCatching {
            val intent = Intent(AlarmClock.ACTION_SHOW_ALARMS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
        return if (ok) "闹钟列表已打开，改哪个自己点一下（Android 没有改已有闹钟的公开 API）"
        else "闹钟列表没打开成"
    }
}
