package com.jarvis.app.command

import android.Manifest
import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 第 114 批：FoneClaw 审计类工具的执行器（device_app_* 四个 +
 * device_time_status + 设备自身权限状态，目录 1:1）。
 *
 * 审计都是只读、启发式的：权限审计按“已授予的敏感权限组”打分排，
 * 隐藏应用检查按“没启动器入口或组件被禁用”找（正经的无界面服务
 * 应用也会被列出来，结果里会说清楚）；用量统计要用户在设置里给
 * Jarvis 开“使用情况访问”才读得到，没给就打开授权页、如实报。
 * device_permission_status 是目录里 foneclaw_permission_status 在
 * Jarvis 的等价物（名字里的 FoneClaw 换成 Jarvis 自己的）：查 Jarvis
 * 自身的权限与特殊访问能力。
 */
object DeviceAuditCommands {

    // ---------- device_app_activity_snapshot ----------

    /**
     * 最近应用活动快照（UsageStats，过去 24 小时，按前台用时排，最多 15 条）。
     * 没给使用情况访问权限时打开授权页、如实报。
     */
    fun appActivitySnapshot(ctx: Context): String {
        val am = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val allowed = runCatching {
            am.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), ctx.packageName,
            ) == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
        if (!allowed) {
            runCatching {
                val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
            }
            return "查最近应用活动要先给 Jarvis 使用情况访问权限：授权页已打开，在里面找到 Jarvis 开一下"
        }
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()
        val stats = runCatching {
            usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 24 * 3600_000L, now)
        }.getOrNull().orEmpty()
        if (stats.isEmpty()) return "过去 24 小时没有应用活动记录"
        val pm = ctx.packageManager
        val rows = stats
            .filter { it.totalTimeInForeground > 0 }
            .sortedByDescending { it.totalTimeInForeground }
            .take(15)
        if (rows.isEmpty()) return "过去 24 小时没有应用活动记录"
        val sb = StringBuilder("过去 24 小时用过的应用（按前台用时排）：\n")
        for (s in rows) {
            val label = runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(s.packageName, 0)).toString()
            }.getOrDefault(s.packageName)
            val mins = s.totalTimeInForeground / 60_000L
            val last = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                .format(Date(s.lastTimeUsed))
            sb.append("「$label」用了 ${mins} 分钟（最后用 $last）\n")
        }
        return sb.toString().trimEnd()
    }

    // ---------- device_app_permission_audit ----------

    /**
     * 已装应用的权限风险审计：按已授予的敏感权限组打分（组数越多越靠前），
     * 只列前 12 个 + 总数。启发式，不等于“有问题”。
     */
    @Suppress("DEPRECATION")
    fun appPermissionAudit(ctx: Context): String {
        val pm = ctx.packageManager
        val groups = mapOf(
            "定位" to setOf(
                "android.permission.ACCESS_FINE_LOCATION",
                "android.permission.ACCESS_COARSE_LOCATION",
            ),
            "相机" to setOf("android.permission.CAMERA"),
            "麦克风" to setOf("android.permission.RECORD_AUDIO"),
            "通讯录" to setOf(
                "android.permission.READ_CONTACTS",
                "android.permission.WRITE_CONTACTS",
            ),
            "短信" to setOf(
                "android.permission.READ_SMS",
                "android.permission.SEND_SMS",
                "android.permission.RECEIVE_SMS",
            ),
            "通话记录" to setOf(
                "android.permission.READ_CALL_LOG",
                "android.permission.WRITE_CALL_LOG",
            ),
            "电话" to setOf(
                "android.permission.READ_PHONE_STATE",
                "android.permission.CALL_PHONE",
            ),
            "日历" to setOf(
                "android.permission.READ_CALENDAR",
                "android.permission.WRITE_CALENDAR",
            ),
            "存储/媒体" to setOf(
                "android.permission.READ_EXTERNAL_STORAGE",
                "android.permission.WRITE_EXTERNAL_STORAGE",
                "android.permission.READ_MEDIA_IMAGES",
                "android.permission.READ_MEDIA_VIDEO",
                "android.permission.READ_MEDIA_AUDIO",
            ),
            "身体传感器" to setOf("android.permission.BODY_SENSORS"),
            "通知" to setOf("android.permission.POST_NOTIFICATIONS"),
            "蓝牙" to setOf(
                "android.permission.BLUETOOTH_CONNECT",
                "android.permission.BLUETOOTH_SCAN",
            ),
        )
        val pkgs = runCatching {
            pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
        }.getOrNull().orEmpty()
        data class Row(val label: String, val pkg: String, val grantedGroups: List<String>)
        val rows = ArrayList<Row>()
        for (info: PackageInfo in pkgs) {
            val perms = info.requestedPermissions ?: continue
            val flags = info.requestedPermissionsFlags
            val granted = HashSet<String>()
            for (i in perms.indices) {
                if (flags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED == 0) continue
                for ((group, names) in groups) {
                    if (perms[i] in names) granted.add(group)
                }
            }
            if (granted.isEmpty()) continue
            val label = runCatching {
                pm.getApplicationLabel(info.applicationInfo).toString()
            }.getOrDefault(info.packageName)
            rows.add(Row(label, info.packageName, granted.sorted()))
        }
        if (rows.isEmpty()) return "没发现已授予敏感权限的应用"
        rows.sortByDescending { it.grantedGroups.size }
        val sb = StringBuilder(
            "权限审计：${pkgs.size} 个已装应用里，${rows.size} 个拿到了敏感权限（按组数排，前 12 个）：\n",
        )
        for (r in rows.take(12)) {
            sb.append("「${r.label}」拿了 ${r.grantedGroups.size} 组：${r.grantedGroups.joinToString("、")}\n")
        }
        sb.append("这只是启发式打分：拿得多不等于有问题，看一眼有没有不认识的应用就行。")
        return sb.toString().trimEnd()
    }

    // ---------- device_app_sensitive_audit ----------

    /**
     * 敏感应用状态：无障碍服务、通知监听、设备管理员、悬浮窗、电池优化
     * 豁免，以及 Jarvis 自身已授予的敏感权限组。只读。
     */
    fun appSensitiveAudit(ctx: Context): String {
        val cr = ctx.contentResolver
        val sb = StringBuilder("敏感应用状态：\n")
        val a11y = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty().split(":").filter { it.isNotBlank() }
        sb.append("无障碍服务：")
            .append(if (a11y.isEmpty()) "一个没开" else a11y.joinToString("、") { it.substringAfterLast("/") })
            .append("\n")
        // ENABLED_NOTIFICATION_LISTENERS 是 @hide 常量，公开 SDK 里没有，只能用字面值读同一项。
        val listeners = Settings.Secure.getString(cr, "enabled_notification_listeners")
            .orEmpty().split(":").filter { it.isNotBlank() }
        sb.append("通知监听：")
            .append(if (listeners.isEmpty()) "一个没开" else listeners.joinToString("、") { it.substringAfterLast("/") })
            .append("\n")
        val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admins = runCatching { dpm.activeAdmins }.getOrNull().orEmpty()
        sb.append("设备管理员：")
            .append(if (admins.isEmpty()) "没有" else admins.joinToString("、") { it.packageName })
            .append("\n")
        val overlay = Settings.canDrawOverlays(ctx)
        sb.append("Jarvis 悬浮窗：${if (overlay) "已给" else "没给"}\n")
        val power = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val exempt = runCatching { power.isIgnoringBatteryOptimizations(ctx.packageName) }
            .getOrDefault(false)
        sb.append("Jarvis 电池优化豁免：${if (exempt) "已豁免" else "没豁免"}\n")
        val ownSensitive = listOf(
            "定位" to Manifest.permission.ACCESS_FINE_LOCATION,
            "通讯录" to Manifest.permission.READ_CONTACTS,
            "短信" to Manifest.permission.READ_SMS,
            "通话记录" to Manifest.permission.READ_CALL_LOG,
            "日历" to Manifest.permission.READ_CALENDAR,
            "录音" to Manifest.permission.RECORD_AUDIO,
            "蓝牙" to Manifest.permission.BLUETOOTH_CONNECT,
        ).filter { (_, p) ->
            ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
        }.map { it.first }
        sb.append("Jarvis 已拿到的敏感权限：")
            .append(if (ownSensitive.isEmpty()) "没有" else ownSensitive.joinToString("、"))
        return sb.toString()
    }

    // ---------- device_hidden_app_check ----------

    /**
     * 隐藏应用检查：用户应用里没有启动器入口、或组件被禁用的（启发式）。
     * 正经的无界面服务应用也会被列出来，看一眼、不等于有问题。
     */
    @Suppress("DEPRECATION")
    fun hiddenAppCheck(ctx: Context): String {
        val pm = ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val launcherPkgs = runCatching { pm.queryIntentActivities(launcher, 0) }
            .getOrNull().orEmpty()
            .mapNotNull { it.activityInfo?.packageName }.toHashSet()
        val apps = runCatching { pm.getInstalledApplications(0) }.getOrNull().orEmpty()
        val found = ArrayList<String>()
        for (app: ApplicationInfo in apps) {
            val isSystem = app.flags and ApplicationInfo.FLAG_SYSTEM != 0
            val hasLauncher = app.packageName in launcherPkgs
            val disabled = !app.enabled
            if (hasLauncher && !disabled) continue
            if (isSystem) continue // 只看用户应用：系统应用没启动器入口是常事。
            val label = runCatching { pm.getApplicationLabel(app).toString() }
                .getOrDefault(app.packageName)
            val reason = when {
                !hasLauncher && disabled -> "没启动器入口、组件被禁用"
                !hasLauncher -> "没启动器入口"
                else -> "组件被禁用"
            }
            found.add("「$label」（${app.packageName}，$reason）")
            if (found.size >= 20) break
        }
        if (found.isEmpty()) return "没发现可疑的隐藏应用：用户应用都有启动器入口、组件也没被禁用"
        return "隐藏应用检查：${found.size} 个用户应用没有启动器入口或组件被禁用" +
            "（正经的无界面服务应用也会这样，看一眼就行）：\n" + found.joinToString("\n")
    }

    // ---------- device_time_status ----------

    /**
     * 系统时区 + 当前本地时间。verifyWithNtp=true 时再去 ntp1.aliyun.com
     * 对一次表（只读不改系统时钟），报 NTP 时间与系统时间的差。
     */
    fun timeStatus(ctx: Context, verifyWithNtp: Boolean): String {
        val tz = TimeZone.getDefault()
        val now = System.currentTimeMillis()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val base = "系统时区：${tz.id}（${tz.displayName}）；本地时间：${fmt.format(Date(now))}"
        if (!verifyWithNtp) return base
        val ntp = ntpTime("ntp1.aliyun.com", 5000)
            ?: return "$base；NTP 对表失败（ntp1.aliyun.com 连不上或超时），系统时间没法核对"
        val diffSec = (now - ntp) / 1000
        return "$base；NTP 时间：${fmt.format(Date(ntp))}，系统比 NTP ${if (diffSec >= 0) "快" else "慢"} ${kotlin.math.abs(diffSec)} 秒"
    }

    /** 最小 SNTP 客户端：48 字节请求，读回传时间戳（秒级精度就够了）。 */
    private fun ntpTime(host: String, timeoutMs: Int): Long? {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket()
            socket.soTimeout = timeoutMs
            val address = InetAddress.getByName(host)
            val buffer = ByteArray(48)
            buffer[0] = 0x1B // LI=0, VN=3, Mode=3（客户端请求）
            socket.send(DatagramPacket(buffer, buffer.size, address, 123))
            val response = DatagramPacket(buffer, buffer.size)
            socket.receive(response)
            var seconds = 0L
            for (i in 40..43) seconds = (seconds shl 8) or (buffer[i].toLong() and 0xFF)
            (seconds - 2208988800L) * 1000L // NTP 纪元（1900）→ Unix 纪元（1970）
        } catch (_: Exception) {
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    // ---------- device_permission_status ----------

    /**
     * Jarvis 自身的权限与特殊访问能力总览（目录 foneclaw_permission_status
     * 的 Jarvis 等价物）：运行时权限 + 写设置 / 勿扰 / 用量访问 / 悬浮窗 /
     * 电池豁免 / 无障碍 / 通知监听。只读。
     */
    fun permissionStatus(ctx: Context): String {
        val runtime = listOf(
            "通讯录" to Manifest.permission.READ_CONTACTS,
            "短信读" to Manifest.permission.READ_SMS,
            "短信发" to Manifest.permission.SEND_SMS,
            "通话记录" to Manifest.permission.READ_CALL_LOG,
            "写通讯录" to Manifest.permission.WRITE_CONTACTS,
            "打电话" to Manifest.permission.CALL_PHONE,
            "定位" to Manifest.permission.ACCESS_FINE_LOCATION,
            "日历读" to Manifest.permission.READ_CALENDAR,
            "日历写" to Manifest.permission.WRITE_CALENDAR,
            "录音" to Manifest.permission.RECORD_AUDIO,
            "蓝牙连接" to Manifest.permission.BLUETOOTH_CONNECT,
            "蓝牙扫描" to Manifest.permission.BLUETOOTH_SCAN,
            "通知" to Manifest.permission.POST_NOTIFICATIONS,
        )
        val sb = StringBuilder("Jarvis 权限总览：\n运行时权限：")
        val missing = ArrayList<String>()
        val granted = ArrayList<String>()
        for ((label, perm) in runtime) {
            val ok = ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED
            if (ok) granted.add(label) else missing.add(label)
        }
        sb.append(if (granted.isEmpty()) "一个没给" else granted.joinToString("、"))
        sb.append("\n没给的：").append(if (missing.isEmpty()) "没有" else missing.joinToString("、"))
        val cr = ctx.contentResolver
        val special = listOf(
            "写系统设置" to Settings.System.canWrite(ctx),
            "勿扰权限" to runCatching {
                (ctx.getSystemService(Context.NOTIFICATION_SERVICE)
                    as android.app.NotificationManager).isNotificationPolicyAccessGranted
            }.getOrDefault(false),
            "使用情况访问" to runCatching {
                (ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager)
                    .checkOpNoThrow(
                        AppOpsManager.OPSTR_GET_USAGE_STATS,
                        android.os.Process.myUid(), ctx.packageName,
                    ) == AppOpsManager.MODE_ALLOWED
            }.getOrDefault(false),
            "悬浮窗" to Settings.canDrawOverlays(ctx),
            "电池优化豁免" to runCatching {
                (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .isIgnoringBatteryOptimizations(ctx.packageName)
            }.getOrDefault(false),
            "无障碍服务" to runCatching {
                Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                    .orEmpty().contains(ctx.packageName)
            }.getOrDefault(false),
            "通知监听" to runCatching {
                Settings.Secure.getString(cr, "enabled_notification_listeners")
                    .orEmpty().contains(ctx.packageName)
            }.getOrDefault(false),
        )
        sb.append("\n特殊访问：")
        sb.append(special.joinToString("、") { (label, ok) -> "$label${if (ok) "✓" else "✗"}" })
        return sb.toString()
    }
}
