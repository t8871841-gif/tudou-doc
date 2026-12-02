package com.jarvis.app.command

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 第 114 批：FoneClaw Wi-Fi 工具的执行器（wifi_* 七个，目录 1:1）。
 *
 * 平台限制先说清楚（Android 10 / API 29 起，普通 App 的 Wi-Fi 开关、
 * 加网、忘网、断开都调不动了——WifiManager.setWifiEnabled /
 * addNetwork / removeNetwork / disconnect 这些老接口对 targetSdk 29+
 * 的应用直接返回 false，系统认为全局网络开关必须由用户亲手点）：
 * 凡是直接拨开关的动作，这里都按目录的写法——先试老接口、再读回真实
 * 状态核对、没成再打开系统 Wi-Fi 面板（Settings.Panel），结果里如实
 * 说是“面板已打开、请自己点一下”，绝不说“已经帮你打开了”。
 * 唯一能直接读的：当前连接（connectionInfo）、扫描结果（startScan
 * 仍可用，但要定位权限 + 定位服务开着）；已保存网络列表
 * getConfiguredNetworks 在 API 29+ 对第三方应用返回空列表，查不到，
 * 如实报，改报当前连接。
 *
 * 调用方是 JarvisDispatcher（toolExec 后台线程），网络/扫描等待直接
 * 阻塞在这条线程上；扫描最多等 10 秒，开关核对最多等 2 秒。
 */
object WifiCommands {

    private const val TAG = "WifiCommands"

    private fun wifiManager(ctx: Context): WifiManager =
        ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private fun hasLocationPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** 打开系统 Wi-Fi 面板（API 29+ 是快捷切换浮层，低版本是整页设置）。 */
    private fun openWifiPanel(ctx: Context): Boolean {
        return runCatching {
            val intent = if (Build.VERSION.SDK_INT >= 29) {
                Intent(Settings.Panel.ACTION_WIFI)
            } else {
                @Suppress("DEPRECATION") Intent(Settings.ACTION_WIFI_SETTINGS)
            }
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    /** 当前连接的 SSID：没连、或没定位权限时读出来是 "<unknown ssid>"，如实报。 */
    @Suppress("DEPRECATION")
    private fun currentSsid(wm: WifiManager): String {
        val raw = runCatching { wm.connectionInfo?.ssid }.getOrNull().orEmpty()
        return raw.removeSurrounding("\"").ifBlank { "" }
    }

    // ---------- wifi_status ----------

    /** Wi-Fi 开关 + 当前连接（SSID、信号、速率、IP）。只读，不改设置。 */
    @Suppress("DEPRECATION")
    fun wifiStatus(ctx: Context): String {
        val wm = wifiManager(ctx)
        val enabled = runCatching { wm.isWifiEnabled }.getOrDefault(false)
        if (!enabled) return "Wi-Fi 是关着的"
        val info = runCatching { wm.connectionInfo }.getOrNull()
        val ssid = currentSsid(wm)
        if (info == null || ssid.isEmpty() || ssid == "<unknown ssid>") {
            return "Wi-Fi 开着，但没连上任何网络" +
                if (!hasLocationPermission(ctx)) "（没给定位权限，读不到当前网络名）" else ""
        }
        val ip = info.ipAddress
        val ipText = "${ip and 0xFF}.${ip shr 8 and 0xFF}.${ip shr 16 and 0xFF}.${ip shr 24 and 0xFF}"
        return "Wi-Fi 开着，已连「$ssid」（信号 ${info.rssi} dBm，速率 ${info.linkSpeed} Mbps，IP $ipText）"
    }

    // ---------- wifi_set_enabled ----------

    /**
     * 开/关 Wi-Fi：先试 setWifiEnabled，1 秒后读回核对；系统不让 App 代拨
     * 时（Android 10+ 的常规情况）打开 Wi-Fi 面板，让用户自己点一下。
     */
    @Suppress("DEPRECATION")
    fun setWifiEnabled(ctx: Context, enabled: Boolean): String {
        val wm = wifiManager(ctx)
        if (wm.isWifiEnabled == enabled) {
            return if (enabled) "Wi-Fi 本来就是开着的" else "Wi-Fi 本来就是关着的"
        }
        runCatching { wm.setWifiEnabled(enabled) }
        Thread.sleep(1000)
        if (wm.isWifiEnabled == enabled) {
            return if (enabled) "Wi-Fi 已打开" else "Wi-Fi 已关闭"
        }
        val panel = openWifiPanel(ctx)
        return if (enabled) {
            "系统不让 App 直接开 Wi-Fi（Android 10 起的限制）" +
                if (panel) "，Wi-Fi 面板已打开，你自己点一下开关" else "，Wi-Fi 面板也没打开成，请手动去设置里开"
        } else {
            "系统不让 App 直接关 Wi-Fi（Android 10 起的限制）" +
                if (panel) "，Wi-Fi 面板已打开，你自己点一下开关" else "，Wi-Fi 面板也没打开成，请手动去设置里关"
        }
    }

    // ---------- wifi_scan_networks ----------

    /**
     * 扫附近 Wi-Fi：要定位权限 + 定位服务开着（Android 的规矩，扫描结果
     * 能定位）。Wi-Fi 关着时先试着直接开，开不动就打开面板让用户点。
     * 等最多 10 秒收结果，按信号从强到弱排，最多 30 条。
     */
    @Suppress("DEPRECATION")
    fun scanNetworks(ctx: Context): String {
        if (!hasLocationPermission(ctx)) {
            return "扫 Wi-Fi 要先给定位权限：去设置 → 功能自检页点「申请定位权限」，给了再扫"
        }
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val locOn = runCatching {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }.getOrDefault(false)
        if (!locOn) return "扫 Wi-Fi 要先开定位服务：手机定位现在是关着的，打开再扫"
        val wm = wifiManager(ctx)
        if (!wm.isWifiEnabled) {
            runCatching { wm.setWifiEnabled(true) }
            Thread.sleep(1000)
            if (!wm.isWifiEnabled) {
                openWifiPanel(ctx)
                return "Wi-Fi 是关着的，系统不让 App 直接开，Wi-Fi 面板已打开，你自己点开开关再扫"
            }
        }
        val latch = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                latch.countDown()
            }
        }
        val app = ctx.applicationContext
        runCatching {
            // API 34 起两参数版 registerReceiver 已废弃：33+ 必须显式传
            // RECEIVER_NOT_EXPORTED，否则可能抛 SecurityException。
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(
                    receiver,
                    IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
                    Context.RECEIVER_NOT_EXPORTED,
                )
            } else {
                app.registerReceiver(receiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION))
            }
        }
        try {
            runCatching { wm.startScan() }
            latch.await(10, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        } finally {
            runCatching { app.unregisterReceiver(receiver) }
        }
        val results = runCatching { wm.scanResults }.getOrNull().orEmpty()
        if (results.isEmpty()) return "附近没扫到 Wi-Fi（可能刚开 Wi-Fi、还没扫完，再扫一次）"
        val current = currentSsid(wm)
        val shown = results
            .filter { it.SSID.isNotBlank() }
            .distinctBy { it.SSID to it.BSSID }
            .sortedByDescending { it.level }
            .take(30)
        val sb = StringBuilder("附近 Wi-Fi ${shown.size} 个（信号从强到弱）：\n")
        for (r: ScanResult in shown) {
            val lock = if (r.capabilities.contains("WEP") || r.capabilities.contains("PSK") ||
                r.capabilities.contains("SAE") || r.capabilities.contains("EAP")
            ) "加密" else "开放"
            val here = if (r.SSID == current) "（当前连接）" else ""
            sb.append("「${r.SSID}」 ${r.level} dBm · $lock$here\n")
        }
        return sb.toString().trimEnd()
    }

    // ---------- wifi_configured_networks ----------

    /**
     * 已保存网络：Android 10 起 getConfiguredNetworks 对第三方应用返回
     * 空列表，查不到已保存的清单——如实报，改报当前连接（唯一能读到的）。
     */
    @Suppress("DEPRECATION")
    fun configuredNetworks(ctx: Context): String {
        val wm = wifiManager(ctx)
        val saved = runCatching { wm.configuredNetworks }.getOrNull().orEmpty()
        val current = currentSsid(wm)
        val head = "Android 10 起，已保存的 Wi-Fi 清单系统不让第三方 App 查，" +
            "只能看到当前连接"
        val cur = if (current.isEmpty() || current == "<unknown ssid>") "当前没连 Wi-Fi"
        else "当前连接：「$current」"
        if (saved.isEmpty()) return "$head。$cur"
        // 老系统上能读到时，把读到的也列出来（API 29+ 的手机上走不到这里）。
        return "$head（这台手机还读到了 ${saved.size} 条已保存的）：\n" +
            saved.joinToString("\n") { "「${it.SSID?.removeSurrounding("\"") ?: ""}」" } +
            "\n$cur"
    }

    // ---------- wifi_connect ----------

    /**
     * 连 Wi-Fi：先在已保存里找这个 SSID，找到了试 enableNetwork 并核对；
     * 没保存、或系统不让 App 代连时，打开 Wi-Fi 面板，让用户点那个网络、
     * 输密码（Android 10 起普通 App 没法悄悄把新网络加上去）。
     */
    @Suppress("DEPRECATION")
    fun connect(ctx: Context, ssid: String, password: String): String {
        val target = ssid.trim()
        if (target.isEmpty()) return "wifi_connect 需要 SSID（网络名）"
        val wm = wifiManager(ctx)
        if (!wm.isWifiEnabled) {
            val on = setWifiEnabled(ctx, true)
            if (!wm.isWifiEnabled) return on
        }
        if (currentSsid(wm) == target) return "已经连着「$target」了"
        // 已保存的找一下：API 29+ 的手机上这张表是空的，找不到就走面板。
        val saved = runCatching { wm.configuredNetworks }.getOrNull().orEmpty()
        val match = saved.firstOrNull { it.SSID?.removeSurrounding("\"") == target }
        if (match != null) {
            runCatching {
                wm.enableNetwork(match.networkId, true)
                wm.reconnect()
            }
            Thread.sleep(2000)
            if (currentSsid(wm) == target) return "已连上「$target」"
        }
        val panel = openWifiPanel(ctx)
        return "「$target」没直接连上：系统不让 App 代连 Wi-Fi（Android 10 起的限制）" +
            if (panel) "，Wi-Fi 面板已打开，点一下「$target」" +
                if (password.isNotBlank()) "、输密码就能连" else "就能连" else "，Wi-Fi 面板也没打开成，请手动去设置里连"
    }

    // ---------- wifi_disconnect ----------

    /** 断开当前 Wi-Fi：先试 disconnect，核对没断开时打开 Wi-Fi 面板让用户点。 */
    @Suppress("DEPRECATION")
    fun disconnect(ctx: Context): String {
        val wm = wifiManager(ctx)
        val before = currentSsid(wm)
        if (before.isEmpty() || before == "<unknown ssid>") return "现在没连 Wi-Fi，不用断"
        runCatching { wm.disconnect() }
        Thread.sleep(1000)
        val after = currentSsid(wm)
        if (after.isEmpty() || after == "<unknown ssid>") return "已断开「$before」的 Wi-Fi"
        val panel = openWifiPanel(ctx)
        return "系统不让 App 直接断开 Wi-Fi（Android 10 起的限制）" +
            if (panel) "，Wi-Fi 面板已打开，点一下「$after」旁边的断开" else "，Wi-Fi 面板也没打开成，请手动去设置里断开"
    }

    // ---------- wifi_forget ----------

    /**
     * 忘掉一个已保存的网络（删数据）：先试 removeNetwork，系统不让时打开
     * Wi-Fi 设置页，让用户点那个网络再选不保存。找不到那个网络时如实报。
     */
    @Suppress("DEPRECATION")
    fun forget(ctx: Context, ssid: String): String {
        val target = ssid.trim()
        if (target.isEmpty()) return "wifi_forget 需要 SSID（网络名）"
        val wm = wifiManager(ctx)
        val saved = runCatching { wm.configuredNetworks }.getOrNull().orEmpty()
        val match = saved.firstOrNull { it.SSID?.removeSurrounding("\"") == target }
        if (match == null) {
            // API 29+ 的手机上已保存清单读不到：如实说，别谎报“已经忘了”。
            openWifiPanel(ctx)
            return "「$target」在已保存清单里没找到（Android 10 起系统不让第三方 App " +
                "查已保存网络），Wi-Fi 设置页已打开，在里面点一下「$target」再选不保存"
        }
        val ok = runCatching { wm.removeNetwork(match.networkId) }.getOrDefault(false) &&
            runCatching { wm.saveConfiguration() }.getOrDefault(false)
        if (ok) return "已忘掉「$target」"
        openWifiPanel(ctx)
        return "系统不让 App 直接忘掉「$target」，Wi-Fi 设置页已打开，在里面点一下它再选不保存"
    }
}
