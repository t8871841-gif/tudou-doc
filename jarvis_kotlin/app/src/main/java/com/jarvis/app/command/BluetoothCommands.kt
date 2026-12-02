package com.jarvis.app.command

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 第 114 批：FoneClaw 蓝牙工具的执行器（bluetooth_* 七个，目录 1:1）。
 *
 * 平台限制（Android 12/13 起）：蓝牙开关的 enable()/disable() 对
 * targetSdk 33+ 的普通 App 已废弃、调了也常常不生效——按目录的写法，
 * 先试老接口、读回状态核对，不成再走系统确认框（开蓝牙）或蓝牙设置页
 * （关蓝牙），结果里如实说。配对（createBond）仍可用，会弹系统确认框
 * 或要输 PIN。扫描要 BLUETOOTH_SCAN 权限 + 定位权限，没给如实报。
 *
 * 调用方是 JarvisDispatcher（toolExec 后台线程），扫描等待直接阻塞在
 * 这条线程上；附近设备扫描最多等 10 秒。
 */
object BluetoothCommands {

    private fun adapter(ctx: Context): BluetoothAdapter? =
        runCatching {
            (ctx.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        }.getOrNull()

    private fun hasConnect(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasScan(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasLocation(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun noAdapter(): String = "这台设备没有蓝牙"

    private fun stateText(state: Int): String = when (state) {
        BluetoothAdapter.STATE_ON -> "on"
        BluetoothAdapter.STATE_OFF -> "off"
        BluetoothAdapter.STATE_TURNING_ON -> "turning_on"
        BluetoothAdapter.STATE_TURNING_OFF -> "turning_off"
        else -> "unknown"
    }

    private fun deviceLine(d: BluetoothDevice): String {
        val name = runCatching { d.name }.getOrNull().orEmpty()
        val type = when (runCatching { d.type }.getOrNull()) {
            BluetoothDevice.DEVICE_TYPE_CLASSIC -> "经典蓝牙"
            BluetoothDevice.DEVICE_TYPE_LE -> "低功耗"
            BluetoothDevice.DEVICE_TYPE_DUAL -> "双模"
            else -> "未知类型"
        }
        return "「${name.ifBlank { "（无名）" }}」 ${d.address}（$type）"
    }

    // ---------- bluetooth_state ----------

    /** 蓝牙开关状态：on / off / turning_on / turning_off / unknown。只读。 */
    fun bluetoothState(ctx: Context): String {
        val a = adapter(ctx) ?: return noAdapter()
        return "蓝牙状态：${stateText(a.state)}"
    }

    // ---------- open_bluetooth ----------

    /**
     * 开蓝牙：先试 enable()，2 秒后读回核对；系统不让 App 代开时弹出系统
     * 确认框（点“允许”就开了），结果里如实说。
     */
    @Suppress("DEPRECATION")
    fun openBluetooth(ctx: Context): String {
        val a = adapter(ctx) ?: return noAdapter()
        if (a.isEnabled) return "蓝牙已经是开着的"
        runCatching { a.enable() }
        Thread.sleep(2000)
        if (a.isEnabled) return "蓝牙已打开"
        val ok = runCatching {
            val intent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
        return if (ok) "系统不让 App 直接开蓝牙，确认框已弹出来了，点“允许”就开了"
        else "蓝牙没打开：系统不让 App 直接开，确认框也没弹出来，请手动去设置里开"
    }

    // ---------- close_bluetooth ----------

    /**
     * 关蓝牙：先试 disable()，2 秒后读回核对；系统不让 App 代关时（目录
     * 原话：如实报普通 App 关不了），打开蓝牙设置页让用户自己点一下。
     */
    @Suppress("DEPRECATION")
    fun closeBluetooth(ctx: Context): String {
        val a = adapter(ctx) ?: return noAdapter()
        if (!a.isEnabled) return "蓝牙已经是关着的"
        runCatching { a.disable() }
        Thread.sleep(2000)
        if (!a.isEnabled) return "蓝牙已关闭"
        val ok = runCatching {
            val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
        return "普通 App 在这台手机上关不了蓝牙（Android 13 起的限制）" +
            if (ok) "，蓝牙设置页已打开，你自己点一下开关" else "，蓝牙设置页也没打开成，请手动去设置里关"
    }

    // ---------- bluetooth_paired_devices ----------

    /** 已配对的蓝牙设备（名 + MAC + 类型）。要 BLUETOOTH_CONNECT 权限。 */
    fun pairedDevices(ctx: Context): String {
        val a = adapter(ctx) ?: return noAdapter()
        if (!hasConnect(ctx)) {
            return "查已配对设备要先给蓝牙权限：去设置 → 功能自检页点「申请蓝牙权限」"
        }
        val bonded = runCatching { a.bondedDevices }.getOrNull().orEmpty()
        if (bonded.isEmpty()) return "没有已配对的蓝牙设备"
        return "已配对的蓝牙设备 ${bonded.size} 个：\n" +
            bonded.sortedBy { runCatching { it.name }.getOrNull().orEmpty() }
                .joinToString("\n") { deviceLine(it) }
    }

    // ---------- bluetooth_connected_devices ----------

    /**
     * 当前已连接的蓝牙设备（走 A2DP / 通话耳机两个公开 profile 读）。
     * 要 BLUETOOTH_CONNECT 权限。
     */
    fun connectedDevices(ctx: Context): String {
        val a = adapter(ctx) ?: return noAdapter()
        if (!hasConnect(ctx)) {
            return "查已连接设备要先给蓝牙权限：去设置 → 功能自检页点「申请蓝牙权限」"
        }
        val found = LinkedHashMap<String, String>() // MAC -> "名（profile）"
        for (profile in listOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET)) {
            val latch = CountDownLatch(1)
            var proxy: BluetoothProfile? = null
            val listener = object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(p: Int, p2: BluetoothProfile) {
                    proxy = p2
                    latch.countDown()
                }

                override fun onServiceDisconnected(p: Int) {}
            }
            runCatching { a.getProfileProxy(ctx.applicationContext, listener, profile) }
            runCatching { latch.await(3, TimeUnit.SECONDS) }
            val p = proxy
            if (p != null) {
                runCatching {
                    val profileName = if (profile == BluetoothProfile.A2DP) "音频" else "通话"
                    for (d in p.connectedDevices) {
                        val name = runCatching { d.name }.getOrNull().orEmpty().ifBlank { "（无名）" }
                        found[d.address] = "「$name」 ${d.address}（$profileName）"
                    }
                }
                runCatching { a.closeProfileProxy(profile, p) }
            }
        }
        if (found.isEmpty()) return "现在没有已连接的蓝牙设备"
        return "已连接的蓝牙设备 ${found.size} 个：\n" + found.values.joinToString("\n")
    }

    // ---------- bluetooth_nearby_devices ----------

    /**
     * 扫附近蓝牙设备：经典发现 + BLE 扫描一起跑，最多等 10 秒，按信号
     * 从强到弱排。没名字的默认不列（目录原话；includeNameless=true 才列）。
     * 要 BLUETOOTH_SCAN + 定位权限，缺了如实报。
     */
    fun nearbyDevices(ctx: Context, includeNameless: Boolean): String {
        val a = adapter(ctx) ?: return noAdapter()
        if (!hasScan(ctx)) {
            return "扫附近蓝牙设备要先给蓝牙权限：去设置 → 功能自检页点「申请蓝牙权限」"
        }
        if (!hasLocation(ctx)) {
            return "扫附近蓝牙设备要先给定位权限：去设置 → 功能自检页点「申请定位权限」"
        }
        if (!a.isEnabled) return "蓝牙是关着的，先开蓝牙再扫"
        val found = LinkedHashMap<String, Int>() // MAC -> 信号强度
        val names = HashMap<String, String>()
        val app = ctx.applicationContext
        // 经典发现：广播收 ACTION_FOUND。
        val latch = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action == BluetoothDevice.ACTION_FOUND) {
                    val d = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                        ?: return
                    val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                    found[d.address] = rssi
                    names[d.address] = runCatching { d.name }.getOrNull().orEmpty()
                } else if (intent.action == BluetoothAdapter.ACTION_DISCOVERY_FINISHED) {
                    latch.countDown()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                app.registerReceiver(receiver, filter)
            }
        }
        // BLE 扫描：回调收结果。
        val bleCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device ?: return
                found[d.address] = result.rssi
                names[d.address] = runCatching { d.name }.getOrNull().orEmpty()
            }
        }
        val scanner = runCatching { a.bluetoothLeScanner }.getOrNull()
        try {
            runCatching { a.startDiscovery() }
            runCatching { scanner?.startScan(bleCallback) }
            latch.await(10, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        } finally {
            runCatching { a.cancelDiscovery() }
            runCatching { scanner?.stopScan(bleCallback) }
            runCatching { app.unregisterReceiver(receiver) }
        }
        val rows = found.entries
            .filter { includeNameless || !names[it.key].isNullOrBlank() }
            .sortedByDescending { it.value }
            .take(30)
        if (rows.isEmpty()) {
            return if (found.isEmpty()) "附近没扫到蓝牙设备" else "附近只扫到没名字的设备（includeNameless=true 可以列出来）"
        }
        return "附近蓝牙设备 ${rows.size} 个（信号从强到弱）：\n" + rows.joinToString("\n") { (mac, rssi) ->
            val name = names[mac].orEmpty().ifBlank { "（无名）" }
            "「$name」 $mac（$rssi dBm）"
        }
    }

    // ---------- bluetooth_pair_device ----------

    /**
     * 与一台设备配对（按 MAC 地址）：调 createBond 发起配对，系统会弹
     * 确认框或要输 PIN，点一下才算配上。这里只报“已发起”，不谎报已配对。
     * 要 BLUETOOTH_CONNECT 权限。
     */
    fun pairDevice(ctx: Context, mac: String): String {
        val a = adapter(ctx) ?: return noAdapter()
        if (!hasConnect(ctx)) {
            return "配对要先给蓝牙权限：去设置 → 功能自检页点「申请蓝牙权限」"
        }
        val target = mac.trim().uppercase()
        if (!target.matches(Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}"))) {
            return "配对要 MAC 地址，格式像 AA:BB:CC:DD:EE:FF，你给的是「$mac」"
        }
        val device = runCatching { a.getRemoteDevice(target) }.getOrNull()
            ?: return "找不到 MAC 是 $target 的设备"
        if (runCatching { device.bondState }.getOrNull() == BluetoothDevice.BOND_BONDED) {
            return "「${runCatching { device.name }.getOrNull().orEmpty()}」（$target）已经配对过了"
        }
        val ok = runCatching { device.createBond() }.getOrDefault(false)
        if (!ok) return "配对没发起成：系统拒绝了这次配对请求"
        return "配对已发起：${runCatching { device.name }.getOrNull().orEmpty().ifBlank { target }}（$target），" +
            "系统可能会弹确认框或要输 PIN，点一下才算配上"
    }
}
