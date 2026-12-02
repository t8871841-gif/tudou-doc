package com.jarvis.app.command

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.view.Surface

/**
 * 第 114 批：FoneClaw 系统设置工具的执行器（system_settings_* 十四个，目录 1:1）。
 *
 * 写系统设置都要 WRITE_SETTINGS 特殊权限（Manifest 里已声明，用户须在
 * 设置 → 特殊应用权限里给 Jarvis 开一次）：没给时打开授权页、如实报，
 * 不装成功；给了就直接写，写完读回核对。
 * 例外是护眼模式（system_settings_set_eye_comfort）：各厂商的开关位置
 * 不一样，没有统一的公开 API——按目录写法，直接打开显示设置页，让用户
 * 自己点那一下，结果里如实说。热点设置页同理：没有公开的设置动作，
 * 能打开才报打开，打不开如实报失败、不另开别的页面（目录原话）。
 *
 * 调用方是 JarvisDispatcher（toolExec 后台线程）。
 */
object SystemSettingsCommands {

    /** 写系统设置的前提：没给就打开授权页，返回 false 让调用方如实报。 */
    private fun ensureWrite(ctx: Context): Boolean {
        if (Settings.System.canWrite(ctx)) return true
        runCatching {
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = Uri.parse("package:${ctx.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        }
        return false
    }

    private fun noWriteHint(): String =
        "还没给 Jarvis 写系统设置的权限：授权页已打开，开一下再试"

    /** 按包名或应用名找包：含点当包名，否则按启动器显示名找。 */
    private fun resolvePackage(ctx: Context, appNameOrPackage: String): String? {
        val q = appNameOrPackage.trim()
        if (q.isEmpty()) return null
        if (q.contains(".")) {
            return runCatching {
                ctx.packageManager.getPackageInfo(q, 0)
                q
            }.getOrNull()
        }
        val pm = ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        for (ri in pm.queryIntentActivities(launcher, 0)) {
            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault("")
            if (label.equals(q, ignoreCase = true)) return ri.activityInfo.packageName
        }
        return null
    }

    /** 打开指定应用的系统详情页（电池优化/位置按应用查时用）。 */
    private fun openAppDetails(ctx: Context, pkg: String): Boolean {
        return runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$pkg")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    // ---------- system_settings_status ----------

    /** 写系统设置权限状态 + 当前亮度、字体、息屏、旋转、触摸音、触感。只读。 */
    fun settingsStatus(ctx: Context): String {
        val cr = ctx.contentResolver
        val canWrite = Settings.System.canWrite(ctx)
        val mode = runCatching {
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE)
        }.getOrNull()
        val brightness = runCatching {
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, -1)
        }.getOrDefault(-1)
        val font = runCatching {
            Settings.System.getFloat(cr, Settings.System.FONT_SCALE, 1.0f)
        }.getOrDefault(1.0f)
        val timeout = runCatching {
            Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, -1)
        }.getOrDefault(-1)
        val autoRotate = runCatching {
            Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, -1) == 1
        }.getOrDefault(false)
        val userRotation = runCatching {
            Settings.System.getInt(cr, Settings.System.USER_ROTATION, -1)
        }.getOrDefault(-1)
        val touchSounds = runCatching {
            Settings.System.getInt(cr, Settings.System.SOUND_EFFECTS_ENABLED, -1) == 1
        }.getOrDefault(false)
        val haptic = runCatching {
            Settings.System.getInt(cr, Settings.System.HAPTIC_FEEDBACK_ENABLED, -1) == 1
        }.getOrDefault(false)
        val rotText = if (autoRotate) "自动旋转开" else when (userRotation) {
            0 -> "锁定竖屏"
            1 -> "锁定横屏"
            2 -> "锁定反向竖屏"
            3 -> "锁定反向横屏"
            else -> "旋转未知"
        }
        return "系统设置：写权限${if (canWrite) "已给" else "没给"}；" +
            "亮度 ${if (brightness < 0) "读不到" else "${brightness * 100 / 255}%（${if (mode == 1) "自动" else "手动"}）"}；" +
            "字体 ${"%.2f".format(font)} 倍；" +
            "息屏 ${if (timeout < 0) "读不到" else "${timeout / 1000} 秒"}；" +
            "$rotText；触摸音${if (touchSounds) "开" else "关"}；触感反馈${if (haptic) "开" else "关"}"
    }

    // ---------- system_settings_set_brightness ----------

    /**
     * 设亮度：manual 写百分比 1..100（先切手动模式再写，写完读回核对）；
     * auto 只开自动亮度、不看百分比（目录原话）。
     */
    fun setBrightness(ctx: Context, mode: String, percent: Int): String {
        if (!ensureWrite(ctx)) return noWriteHint()
        val cr = ctx.contentResolver
        return when (mode.trim().lowercase()) {
            "auto", "automatic", "自动" -> {
                runCatching {
                    Settings.System.putInt(
                        cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC,
                    )
                }
                val actual = runCatching {
                    Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, -1)
                }.getOrDefault(-1)
                if (actual == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) "已开自动亮度"
                else "自动亮度没开成，系统没吃下这个设置"
            }
            "manual", "手动", "" -> {
                if (percent !in 1..100) return "手动亮度百分比要在 1 到 100 之间"
                val v = (percent * 255 / 100).coerceIn(1, 255)
                runCatching {
                    Settings.System.putInt(
                        cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
                    )
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, v)
                }
                val actual = runCatching {
                    Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, -1)
                }.getOrDefault(-1)
                if (actual < 0) "亮度没调成，读不到当前亮度"
                else "亮度已设到 ${actual * 100 / 255}%"
            }
            else -> "system_settings_set_brightness 的 mode 只要 manual 或 auto"
        }
    }

    // ---------- system_settings_set_auto_rotate ----------

    /** 开/关自动旋转（写 ACCELEROMETER_ROTATION）。 */
    fun setAutoRotate(ctx: Context, enabled: Boolean): String {
        if (!ensureWrite(ctx)) return noWriteHint()
        runCatching {
            Settings.System.putInt(
                ctx.contentResolver, Settings.System.ACCELEROMETER_ROTATION,
                if (enabled) 1 else 0,
            )
        }
        val actual = runCatching {
            Settings.System.getInt(ctx.contentResolver, Settings.System.ACCELEROMETER_ROTATION, -1)
        }.getOrDefault(-1)
        return if (actual == if (enabled) 1 else 0) {
            if (enabled) "自动旋转已打开" else "自动旋转已关闭"
        } else {
            "自动旋转没改成，系统没吃下这个设置"
        }
    }

    // ---------- system_settings_set_user_rotation ----------

    /**
     * 锁定屏幕方向（先关自动旋转再写 USER_ROTATION）：
     * portrait / landscape / reverse_portrait / reverse_landscape。
     */
    fun setUserRotation(ctx: Context, rotation: String): String {
        if (!ensureWrite(ctx)) return noWriteHint()
        val v = when (rotation.trim().lowercase()) {
            "portrait", "竖屏" -> Surface.ROTATION_0
            "landscape", "横屏" -> Surface.ROTATION_90
            "reverse_portrait", "反向竖屏" -> Surface.ROTATION_180
            "reverse_landscape", "反向横屏" -> Surface.ROTATION_270
            else -> return "system_settings_set_user_rotation 的 rotation 只要 " +
                "portrait / landscape / reverse_portrait / reverse_landscape"
        }
        runCatching {
            val cr = ctx.contentResolver
            Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0)
            Settings.System.putInt(cr, Settings.System.USER_ROTATION, v)
        }
        val actual = runCatching {
            Settings.System.getInt(ctx.contentResolver, Settings.System.USER_ROTATION, -1)
        }.getOrDefault(-1)
        val label = when (v) {
            Surface.ROTATION_0 -> "竖屏"
            Surface.ROTATION_90 -> "横屏"
            Surface.ROTATION_180 -> "反向竖屏"
            else -> "反向横屏"
        }
        return if (actual == v) "屏幕方向已锁定$label" else "屏幕方向没锁成，系统没吃下这个设置"
    }

    // ---------- system_settings_set_font_scale ----------

    /** 设系统字体大小（倍数，典型 0.85 小、1.0 默认、1.15 大、1.3 更大，最大 1.6）。 */
    fun setFontScale(ctx: Context, scale: Float): String {
        if (!ensureWrite(ctx)) return noWriteHint()
        val s = scale.coerceIn(0.5f, 2.0f)
        runCatching {
            Settings.System.putFloat(ctx.contentResolver, Settings.System.FONT_SCALE, s)
        }
        val actual = runCatching {
            Settings.System.getFloat(ctx.contentResolver, Settings.System.FONT_SCALE, -1f)
        }.getOrDefault(-1f)
        return if (actual < 0) {
            "字体大小没改成，读不到当前字体倍数"
        } else {
            "系统字体已设为 ${"%.2f".format(actual)} 倍" +
                if (actual != s) "（要的是 ${"%.2f".format(s)} 倍，系统只吃下了这个值）" else ""
        }
    }

    // ---------- system_settings_set_screen_timeout ----------

    /** 设息屏时间（秒，目录要求夹在 15..1800 秒之间）。 */
    fun setScreenTimeout(ctx: Context, seconds: Int): String {
        if (!ensureWrite(ctx)) return noWriteHint()
        val s = seconds.coerceIn(15, 1800)
        runCatching {
            Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, s * 1000)
        }
        val actual = runCatching {
            Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, -1)
        }.getOrDefault(-1)
        return if (actual < 0) {
            "息屏时间没改成，读不到当前值"
        } else {
            "息屏时间已设为 ${actual / 1000} 秒" +
                if (actual / 1000 != s) "（要的是 $s 秒，系统只认这个值）" else ""
        }
    }

    // ---------- system_settings_set_haptic_feedback ----------

    /** 开/关触感反馈（写 HAPTIC_FEEDBACK_ENABLED）。 */
    fun setHapticFeedback(ctx: Context, enabled: Boolean): String {
        if (!ensureWrite(ctx)) return noWriteHint()
        runCatching {
            Settings.System.putInt(
                ctx.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED,
                if (enabled) 1 else 0,
            )
        }
        val actual = runCatching {
            Settings.System.getInt(ctx.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, -1)
        }.getOrDefault(-1)
        return if (actual == if (enabled) 1 else 0) {
            if (enabled) "触感反馈已打开" else "触感反馈已关闭"
        } else {
            "触感反馈没改成，系统没吃下这个设置"
        }
    }

    // ---------- system_settings_set_touch_sounds ----------

    /** 开/关触摸音（写 SOUND_EFFECTS_ENABLED）。 */
    fun setTouchSounds(ctx: Context, enabled: Boolean): String {
        if (!ensureWrite(ctx)) return noWriteHint()
        runCatching {
            Settings.System.putInt(
                ctx.contentResolver, Settings.System.SOUND_EFFECTS_ENABLED,
                if (enabled) 1 else 0,
            )
        }
        val actual = runCatching {
            Settings.System.getInt(ctx.contentResolver, Settings.System.SOUND_EFFECTS_ENABLED, -1)
        }.getOrDefault(-1)
        return if (actual == if (enabled) 1 else 0) {
            if (enabled) "触摸音已打开" else "触摸音已关闭"
        } else {
            "触摸音没改成，系统没吃下这个设置"
        }
    }

    // ---------- system_settings_set_eye_comfort ----------

    /**
     * 护眼模式/夜间模式：各厂商开关位置不一样，没有统一 API——按目录写法，
     * 打开显示设置页，让用户自己点那一下。
     */
    fun setEyeComfort(ctx: Context): String {
        val ok = runCatching {
            val intent = Intent(Settings.ACTION_DISPLAY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
        return if (ok) {
            "护眼模式的开关各家位置不一样，显示设置页已打开，在里面点一下护眼/夜间模式"
        } else {
            "显示设置页没打开成，护眼模式请手动去设置里开"
        }
    }

    // ---------- system_settings_open_battery_optimization_entry ----------

    /**
     * 打开电池优化设置：给了应用名/包名就打开那个应用的详情页（里面有电池
     * 一项），否则打开系统电池优化列表。打不开如实报，不另开别的页面。
     */
    fun openBatteryOptimization(ctx: Context, appNameOrPackage: String): String {
        val q = appNameOrPackage.trim()
        if (q.isNotEmpty()) {
            val pkg = resolvePackage(ctx, q)
                ?: return "没找到应用「$q」，电池优化页没打开（先用 list_installed_apps 查一下名字或包名）"
            return if (openAppDetails(ctx, pkg)) "「$q」的应用详情页已打开，里面有电池优化一项"
            else "「$q」的应用详情页没打开成"
        }
        val ok = runCatching {
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
        return if (ok) "电池优化设置页已打开" else "电池优化设置页没打开成"
    }

    // ---------- system_settings_open_battery_saver_settings ----------

    /**
     * 打开省电模式设置：普通 App 不能直接开关省电模式（目录原话），
     * 设置页打开后用户自己点一下。
     */
    fun openBatterySaver(ctx: Context): String {
        val ok = runCatching {
            val intent = Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
        return if (ok) "省电模式设置页已打开，普通 App 不能直接开关，自己点一下"
        else "省电模式设置页没打开成"
    }

    // ---------- system_settings_open_date_time_settings ----------

    /** 直接打开日期和时间设置页。 */
    fun openDateTime(ctx: Context): String {
        val ok = runCatching {
            val intent = Intent(Settings.ACTION_DATE_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
        return if (ok) "日期和时间设置页已打开" else "日期和时间设置页没打开成"
    }

    // ---------- system_settings_open_hotspot_entry ----------

    /**
     * 打开热点设置：没有公开的设置动作，用 AOSP 的 TETHER_SETTINGS 动作
     * 试，能解析才打开；打不开如实报失败，不另开别的页面（目录原话）。
     */
    fun openHotspot(ctx: Context): String {
        val intent = Intent("android.settings.TETHER_SETTINGS")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolves = runCatching {
            ctx.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null
        }.getOrDefault(false)
        if (!resolves) return "这台手机上打不开热点设置页（系统没提供这个入口），请手动去设置 → 网络里找热点"
        val ok = runCatching {
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
        return if (ok) "热点设置页已打开" else "热点设置页没打开成"
    }

    // ---------- system_settings_open_location_entry ----------

    /**
     * 打开位置设置：给了应用名/包名就打开那个应用的详情页（里面有位置权限
     * 一项），否则打开系统位置设置页。打不开如实报，不另开别的页面。
     */
    fun openLocation(ctx: Context, appNameOrPackage: String): String {
        val q = appNameOrPackage.trim()
        if (q.isNotEmpty()) {
            val pkg = resolvePackage(ctx, q)
                ?: return "没找到应用「$q」，位置设置页没打开（先用 list_installed_apps 查一下名字或包名）"
            return if (openAppDetails(ctx, pkg)) "「$q」的应用详情页已打开，里面有位置权限一项"
            else "「$q」的应用详情页没打开成"
        }
        val ok = runCatching {
            val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
        return if (ok) "位置设置页已打开" else "位置设置页没打开成"
    }
}
