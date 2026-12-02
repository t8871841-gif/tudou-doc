package com.jarvis.app.command

import android.Manifest
import android.content.ClipData
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import androidx.core.content.ContextCompat
import com.jarvis.app.screen.ScreenController
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 第 115 批：FoneClaw 画面与 App、位置导航工具的执行器。
 *
 * 画面类四个（get_screen_info / tap_node / input_text /
 * screenshot_take）是 Andee 工具的 FoneClaw 名字，不在这里写执行器——
 * schema 里 method 直接指已有的 screen.*，分发器也不用新路由。
 * 这里只写真正新的：相机拍照/打开照片/打开截图、Play 商店查/装、
 * 地图应用清单、高德导航、附近地点搜索。
 *
 * 诚实线（目录原话 + 这台手机的现实）：
 * - 拍照一定是用户在系统相机里自己按快门，Jarvis 不能悄悄拍；拍完
 *   的图以 png_base64 附给模型看（与截图同款键，LocalBrain 的
 *   extractImages 只认这个键，MIME 默认 image/png，所以照片也压成
 *   PNG，长边 1024）。
 * - Play 商店：这台魅族/Flyme 手机很可能根本没装 com.android.vending，
 *   没装就如实说装不了；只打开了商店页绝不报“装好了”，要等包真出现
 *   才报装好。
 * - 导航优先高德（这台手机上装着）；没高德走系统 geo:；坐标解析不
 *   出来就在地图里搜名字，不编坐标。
 * - 附近地点：优先在高德里搜、读界面上的真实结果；高德没有或读不到
 *   时落到 Nominatim（OSM）地名搜索，按距离排；两个都没有就如实说。
 */
object AppCommands {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    // ---------- 相机 ----------

    /** 拍照后最多等这么久（工具本身 60 秒超时，留余量）。 */
    private const val PHOTO_WAIT_MS = 45_000L

    /**
     * 拍一张新照片：先在相册里占好位置（Pictures/Jarvis），再打开系统
     * 相机让用户按快门，然后等照片写进来。拍到的图压成 PNG 附在返回的
     * JSON 里（png_base64），模型能直接看到。
     *
     * lensFacing 只能尽力：系统相机 intent 没有强制切镜头的标准做法，
     * android.intent.extra.USE_FRONT_CAMERA 是 AOSP 相机认的 extra，
     * 魅族相机不一定听——听不成就在相机里手动翻一下，结果里会说。
     */
    fun takePhoto(ctx: Context, lensFacing: String, explicitLensSelection: Boolean): Any? {
        val probe = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        if (probe.resolveActivity(ctx.packageManager) == null) {
            return "这台手机没有能拍照的相机应用"
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "Jarvis_$stamp.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Jarvis")
            }
        }
        val uri = ctx.contentResolver.insert(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
        ) ?: return "拍不了：相册里建不出这张照片的保存位置"
        val cap = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
            clipData = ClipData.newUri(ctx.contentResolver, "photo", uri)
            if (explicitLensSelection) {
                putExtra("android.intent.extra.USE_FRONT_CAMERA", lensFacing == "front")
            }
        }
        runCatching { ctx.startActivity(cap) }.onFailure {
            return "相机没打开：${it.message ?: it.javaClass.simpleName}"
        }
        val deadline = System.currentTimeMillis() + PHOTO_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(1000)
            if (mediaSize(ctx, uri) > 0) {
                val b64 = photoBase64(ctx, uri)
                val lensNote =
                    if (explicitLensSelection && lensFacing != "auto") {
                        "（要的是${if (lensFacing == "front") "前置" else "后置"}镜头，" +
                            "系统相机不一定听，翻一下确认）"
                    } else {
                        ""
                    }
                return if (b64 != null) {
                    JSONObject()
                        .put("uri", uri.toString())
                        .put("png_base64", b64)
                        .put("note", "拍好了，照片存在相册 Pictures/Jarvis 里$lensNote")
                } else {
                    "照片已保存到相册（$uri），但读出来附给模型失败了，直接打开相册看"
                }
            }
        }
        return "相机还开着，45 秒内没等到照片保存下来（可能还在拍、或这台相机" +
            "没按指定位置保存）。拍完后可以叫我打开最新照片看"
    }

    private fun mediaSize(ctx: Context, uri: Uri): Long {
        return runCatching {
            ctx.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null,
            )?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
        }.getOrDefault(0L)
    }

    /** 读照片、长边压到 1024、转 PNG base64（与截图同款格式）。 */
    private fun photoBase64(ctx: Context, uri: Uri): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
        if (maxSide <= 0) return null
        var sample = 1
        while (maxSide / sample > 1024) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return null
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        bmp.recycle()
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    // ---------- 相册：打开照片 / 打开截图 ----------

    private fun hasGalleryPermission(ctx: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_IMAGES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    /** 按最新往前数第 n 张（1 开始），返回 uri + 名字 + 拍摄时间 + 总数。 */
    private data class GalleryHit(val uri: Uri, val name: String, val taken: Long, val total: Int)

    private fun latestImage(ctx: Context, n: Int, screenshotsOnly: Boolean): GalleryHit? {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
        )
        val sort =
            "${MediaStore.Images.Media.DATE_TAKEN} DESC, ${MediaStore.Images.Media.DATE_ADDED} DESC"
        val selection: String?
        val selectionArgs: Array<String>?
        if (screenshotsOnly) {
            selection =
                "${MediaStore.Images.Media.BUCKET_DISPLAY_NAME}=? OR " +
                    "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
            selectionArgs = arrayOf("Screenshots", "%Screenshots%")
        } else {
            selection = null
            selectionArgs = null
        }
        ctx.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection, selection, selectionArgs, sort,
        )?.use { c ->
            val total = c.count
            if (c.moveToPosition(n - 1)) {
                val id = c.getLong(0)
                return GalleryHit(
                    uri = ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id,
                    ),
                    name = c.getString(1).orEmpty(),
                    taken = c.getLong(2),
                    total = total,
                )
            }
            return null
        }
        return null
    }

    private fun openImage(ctx: Context, hit: GalleryHit, what: String, ordinal: Int): String {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(hit.uri, "image/jpeg")
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        if (intent.resolveActivity(ctx.packageManager) == null) {
            return "没有能打开图片的应用"
        }
        runCatching { ctx.startActivity(intent) }.onFailure {
            return "图片没打开：${it.message ?: it.javaClass.simpleName}"
        }
        val whenText = if (hit.taken > 0) {
            "（" + SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(hit.taken)) + "）"
        } else {
            ""
        }
        val name = hit.name.ifEmpty { "这张$what" }
        return "已打开第 $ordinal 张$what：$name$whenText"
    }

    /** 打开一张照片：indexFromLatest 从 1 开始按最新往前数。 */
    fun openPhoto(ctx: Context, indexFromLatest: Int): String {
        if (!hasGalleryPermission(ctx)) {
            return "打开照片要先给相册权限：去设置 → 功能自检页点「申请相册权限」"
        }
        val n = indexFromLatest.coerceAtLeast(1)
        val hit = latestImage(ctx, n, screenshotsOnly = false)
            ?: return "相册里没有第 $n 张照片（照片不够 $n 张）"
        return openImage(ctx, hit, "照片", n)
    }

    /** 打开一张已存的截图：index 从 1 开始，newest 时 1 是最新，oldest 时 1 是最旧。 */
    fun openScreenshot(ctx: Context, index: Int, sortOrder: String): String {
        if (!hasGalleryPermission(ctx)) {
            return "打开截图要先给相册权限：去设置 → 功能自检页点「申请相册权限」"
        }
        val n = index.coerceAtLeast(1)
        // 先按最新排取总数，oldest 时从尾巴往前数。
        val newest = latestImage(ctx, 1, screenshotsOnly = true)
            ?: return "相册里没有截图"
        val ordinal = if (sortOrder.trim().lowercase() == "oldest") newest.total - n + 1 else n
        if (ordinal < 1 || ordinal > newest.total) {
            return "相册里只有 ${newest.total} 张截图，没有第 $n 张（按 $sortOrder 数）"
        }
        val hit = latestImage(ctx, ordinal, screenshotsOnly = true)
            ?: return "相册里只有 ${newest.total} 张截图，没有第 $n 张（按 $sortOrder 数）"
        return openImage(ctx, hit, "截图", n)
    }

    // ---------- 地图应用清单 ----------

    private val KNOWN_MAP_APPS = listOf(
        "com.autonavi.minimap",
        "com.baidu.BaiduMap",
        "com.tencent.map",
    )

    fun isPackageInstalled(ctx: Context, pkg: String): Boolean =
        runCatching { ctx.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    /** 查装了哪些地图应用：能接 geo: 的 + 已知的三家地图。 */
    fun listMapApps(ctx: Context): String {
        val pm = ctx.packageManager
        val found = LinkedHashMap<String, String>() // pkg -> label
        val geoIntent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0"))
        runCatching { pm.queryIntentActivities(geoIntent, 0) }.getOrNull().orEmpty()
            .forEach { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@forEach
                val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault("")
                if (label.isNotEmpty()) found[pkg] = label
            }
        // 已知的地图应用（有的 ROM 上 geo: 不一定列出它们）。
        for (pkg in KNOWN_MAP_APPS) {
            if (found.containsKey(pkg)) continue
            val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: continue
            found[pkg] = runCatching { pm.getApplicationLabel(info).toString() }
                .getOrDefault(pkg)
        }
        if (found.isEmpty()) return "这台手机上没找到地图应用"
        return "已装地图应用 ${found.size} 个：\n" +
            found.entries.joinToString("\n") { "${it.value}|${it.key}" }
    }

    // ---------- Play 商店 ----------

    /** 查一个确切包名在 Google Play 上有没有上架（只读联网检查）。 */
    fun playStoreCheck(ctx: Context, packageName: String): String {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) {
            return "play_store_check_app 要包名（例如 com.example.app），不知道包名先问用户"
        }
        val url =
            "https://play.google.com/store/apps/details?id=" +
                URLEncoder.encode(pkg, "UTF-8") + "&hl=zh-CN"
        val req = Request.Builder().url(url).header("User-Agent", BROWSER_UA).build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                when {
                    resp.code == 404 -> "Play 上没有包名 $pkg 的应用"
                    !resp.isSuccessful -> "查 Play 失败：服务器返回 ${resp.code}"
                    body.contains("not found", ignoreCase = true) ||
                        body.contains("找不到", ignoreCase = true) -> "Play 上没有包名 $pkg 的应用"
                    else -> {
                        val title = Regex(
                            "<title>(.*?)</title>",
                            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
                        ).find(body)?.groupValues?.get(1).orEmpty()
                            .replace(Regex("<[^>]+>"), "").trim()
                            .removeSuffix(" - Google Play 上的应用")
                            .removeSuffix(" - Google Play")
                            .removeSuffix(" – Google Play")
                            .trim()
                        if (title.isEmpty()) "Play 上能找到包名 $pkg 的应用"
                        else "Play 上能找到：$title（$pkg）"
                    }
                }
            }
        } catch (e: Exception) {
            "查 Play 失败：${e.message ?: e.javaClass.simpleName}（可能没联网、或 Play 在国内打不开）"
        }
    }

    /**
     * 装一个应用：打开 Play 详情页 → 在树里找“安装”点下去 → 等包出现。
     * Play 没装时如实说装不了；只打开了商店页、没等到装完时也如实说，
     * 绝不报“装好了”。
     */
    fun playStoreInstall(ctx: Context, packageName: String, controller: ScreenController): String {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) {
            return "play_store_install 要确切的包名，不知道包名先问用户要，不要猜"
        }
        if (isPackageInstalled(ctx, pkg)) return "「$pkg」已经装好了，不用再装"
        val playInstalled = isPackageInstalled(ctx, "com.android.vending")
        val marketIntent = Intent(
            Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolves = runCatching {
            marketIntent.resolveActivity(ctx.packageManager) != null
        }.getOrDefault(false)
        if (!playInstalled && !resolves) {
            return "这台手机没装 Google Play 商店，装不了「$pkg」。国内的魅族手机" +
                "一般没有 Play 商店，去自带应用商店或官网找这个应用"
        }
        runCatching { ctx.startActivity(marketIntent) }.onFailure {
            return "商店页没打开：${it.message ?: it.javaClass.simpleName}"
        }
        Thread.sleep(2000)
        val tree = runCatching {
            controller.dumpUiTree(verbose = false, withShot = false)
        }.getOrNull()
        val elements = tree?.optString("elements").orEmpty()
        val eid = findButtonEid(elements, listOf("安装", "Install"))
            ?: return "商店页已打开，但没找到“安装”按钮（可能是付费应用、或页面" +
                "还没加载完），手动点一下安装"
        val res = runCatching { controller.tapByEid(eid) }.getOrNull()
        if (res?.optBoolean("completed", false) != true) {
            return "点了安装但没确认装上去了，商店页还开着，手动点一下安装"
        }
        val deadline = System.currentTimeMillis() + PHOTO_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (isPackageInstalled(ctx, pkg)) return "装好了：$pkg"
            Thread.sleep(2000)
        }
        return "点了安装，45 秒内还没装完（可能在下载），装好后在桌面找「$pkg」"
    }

    /** 从元素大纲里找可点的按钮：行首去缩进、带 *、文案含指定词。 */
    private fun findButtonEid(elements: String, labels: List<String>): String? {
        for (line in elements.lines()) {
            val parts = line.split("|")
            if (parts.size < 3) continue
            val head = parts[0].trim()
            if (!head.endsWith("*")) continue
            val label = parts[2]
            if (labels.any { label.contains(it) }) return head.trimEnd('*')
        }
        return null
    }

    // ---------- 导航 ----------

    /**
     * 在地图里打开去目的地的路线。优先高德（这台手机上装着）；没高德
     * 走系统 geo:。目的地给名字就行，工具用 Nominatim 解析坐标；解析
     * 不出来时在高德里搜名字，点结果再导航；不编坐标。
     * mode：driving/transit/walking/cycling（驾车/公交/步行/骑行）。
     */
    fun navigate(
        ctx: Context,
        destination: String,
        mode: String,
        latitude: Double?,
        longitude: Double?,
    ): String {
        val dest = destination.trim()
        val hasCoords = latitude != null && longitude != null
        if (dest.isEmpty() && !hasCoords) {
            return "map_navigate 要目的地（名字或经纬度）"
        }
        val modeCode = when (mode.trim().lowercase()) {
            "transit", "bus", "公交", "公共交通" -> 1
            "walking", "walk", "步行" -> 2
            "cycling", "bike", "骑行", "自行车" -> 3
            else -> 0 // driving / 驾车，默认
        }
        val modeName = when (modeCode) {
            1 -> "公交"
            2 -> "步行"
            3 -> "骑行"
            else -> "驾车"
        }
        var lat = latitude
        var lng = longitude
        var geocodedName: String? = null
        if (!hasCoords && dest.isNotEmpty()) {
            val g = geocode(dest)
            if (g != null) {
                lat = g.first
                lng = g.second
                geocodedName = g.third
            }
        }
        val gaodeInstalled = isPackageInstalled(ctx, "com.autonavi.minimap")
        val shownName = geocodedName ?: dest.ifEmpty { "目的地" }
        if (gaodeInstalled && lat != null && lng != null) {
            val uri = "amapuri://route/plan/?sourceApplication=Jarvis" +
                "&dlat=$lat&dlon=$lng&dname=${Uri.encode(shownName)}&dev=1&t=$modeCode"
            val ok = openUri(ctx, uri)
            return if (ok) {
                "已在高德里打开去「$shownName」的${modeName}路线（起点是当前位置）"
            } else {
                "高德打不开这条路线，手动打开高德搜「$dest」"
            }
        }
        if (gaodeInstalled && dest.isNotEmpty()) {
            // 没解析出坐标：直接在高德里搜名字，点结果就能导航。
            val uri = "amapuri://search/keyword/?keywords=${Uri.encode(dest)}" +
                "&sourceApplication=Jarvis"
            val ok = openUri(ctx, uri)
            return if (ok) {
                "「$dest」没解析出坐标，已在高德里打开搜索，在结果里点一个就能导航"
            } else {
                "高德打不开，手动打开高德搜「$dest」"
            }
        }
        // 没高德：走系统 geo:，让装着的地图应用接。
        val geo = if (lat != null && lng != null) {
            "geo:$lat,$lng?q=${Uri.encode(dest)}"
        } else {
            "geo:0,0?q=${Uri.encode(dest)}"
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(geo))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(ctx.packageManager) == null) {
            return "这台手机上没找到能导航的地图应用"
        }
        runCatching { ctx.startActivity(intent) }.onFailure {
            return "地图没打开：${it.message ?: it.javaClass.simpleName}"
        }
        return "这台手机没装高德，已用地图应用打开「$dest」（$modeName），在里面点开始导航"
    }

    private fun openUri(ctx: Context, uriString: String): Boolean = runCatching {
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(uriString))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    }.getOrDefault(false)

    /** Nominatim 地名解析（OSM，免费无需 Key）：名字 → 纬度/经度/显示名。 */
    private fun geocode(query: String): Triple<Double, Double, String>? {
        val url = "https://nominatim.openstreetmap.org/search?format=json&limit=1" +
            "&accept-language=zh-CN&q=${URLEncoder.encode(query, "UTF-8")}"
        val req = Request.Builder().url(url)
            .header("User-Agent", "Jarvis/1.0 (personal assistant app)").build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONArray(resp.body?.string().orEmpty())
                if (arr.length() == 0) return null
                val o = arr.optJSONObject(0) ?: return null
                val lat = o.optDouble("lat", Double.NaN)
                val lng = o.optDouble("lon", Double.NaN)
                if (lat.isNaN() || lng.isNaN()) {
                    null
                } else {
                    Triple(lat, lng, o.optString("display_name").substringBefore(",").trim())
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    // ---------- 附近地点搜索 ----------

    /**
     * 按当前位置搜附近地点。优先在高德里搜、读界面上的真实结果；高德
     * 没有或读不到时落到 Nominatim 地名搜索（有定位只取附近、按距离排；
     * 没定位按名字搜、距离未知）。不编地址和坐标。
     */
    fun searchNearbyPlace(
        ctx: Context,
        query: String,
        radiusMeters: Int,
        controller: ScreenController,
    ): String {
        val q = query.trim()
        if (q.isEmpty()) {
            return "location_search_nearby_place 要地点名（例如“肯德基”“加油站”）"
        }
        val loc = DeviceCommands.requestFreshLocation(ctx)
        val gaodeInstalled = isPackageInstalled(ctx, "com.autonavi.minimap")
        if (loc != null && gaodeInstalled) {
            val uri = "amapuri://search/around/?keywords=${Uri.encode(q)}" +
                "&location=${loc.longitude},${loc.latitude}&sourceApplication=Jarvis"
            if (openUri(ctx, uri)) {
                Thread.sleep(2500)
                val tree = runCatching {
                    controller.dumpUiTree(verbose = false, withShot = false)
                }.getOrNull()
                val elements = tree?.optString("elements").orEmpty()
                val names = parseTreeLabels(elements)
                if (names.isNotEmpty()) {
                    return "在高德里搜「$q」，附近找到这些：\n" +
                        names.take(12).mapIndexed { i, n -> "${i + 1}. $n" }
                            .joinToString("\n")
                }
                return "在高德里打开了「$q」的搜索，但没从界面上读到地点列表。" +
                    "界面原文（前 1200 字）：\n" + elements.take(1200)
            }
        }
        return searchNominatim(q, loc, radiusMeters)
    }

    /**
     * 从元素大纲里抠地点名：只要 TextView/Button 的文字，去掉纯数字、
     * 距离/价格/评分和一堆界面词。读出来的是界面上真实有的字，不是编的；
     * 模型再从里面挑真正的地点。
     */
    private fun parseTreeLabels(elements: String): List<String> {
        val chrome = setOf(
            "搜索", "取消", "我的位置", "地图", "返回", "定位", "附近", "筛选",
            "排序", "全部", "导航", "到这去", "详情", "路线", "出发", "收藏",
            "分享", "更多", "加载中", "正在加载", "没有更多了", "高德地图",
            "首页", "我的", "驾车", "公交", "步行", "骑行", "出发时间", "设置",
        )
        val out = ArrayList<String>()
        for (rawLine in elements.lines()) {
            val parts = rawLine.trimStart().split("|")
            if (parts.size < 3) continue
            val cls = parts[1]
            if (!cls.contains("TextView") && !cls.contains("Button")) continue
            val label = parts[2].trim()
            if (label.isEmpty() || label.startsWith("#")) continue
            if (label in chrome) continue
            if (label.length > 40) continue
            // 距离/价格/评分/纯数字不是地点名。
            if (label.matches(Regex("^\\d+(\\.\\d+)?(公里|米|km|m|分钟|元|分)?$"))) continue
            if (label.startsWith("¥")) continue
            if (label.length == 1) continue
            if (label !in out) out.add(label)
        }
        return out
    }

    /** Nominatim 地名搜索兜底：有定位时只取附近（viewbox）、按距离排。 */
    private fun searchNominatim(
        query: String,
        loc: android.location.Location?,
        radiusMeters: Int,
    ): String {
        val url = buildString {
            append("https://nominatim.openstreetmap.org/search?format=json&limit=8")
            append("&accept-language=zh-CN&q=").append(URLEncoder.encode(query, "UTF-8"))
            if (loc != null) {
                val dLat = radiusMeters / 111_000.0
                val dLng = radiusMeters / (111_000.0 * cos(Math.toRadians(loc.latitude)))
                append("&viewbox=${loc.longitude - dLng},${loc.latitude - dLat},")
                append("${loc.longitude + dLng},${loc.latitude + dLat}&bounded=1")
            }
        }
        val req = Request.Builder().url(url)
            .header("User-Agent", "Jarvis/1.0 (personal assistant app)").build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return "搜附近地点失败：地名服务返回 ${resp.code}"
                }
                val arr = JSONArray(resp.body?.string().orEmpty())
                if (arr.length() == 0) {
                    return "附近没搜到「$query」" +
                        if (loc != null) "（按当前位置附近 $radiusMeters 米查的）"
                        else "（没拿到定位，按名字搜的）"
                }
                val rows = ArrayList<Triple<String, String, Double?>>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val lat = o.optDouble("lat", Double.NaN)
                    val lng = o.optDouble("lon", Double.NaN)
                    val display = o.optString("display_name")
                    val name = display.substringBefore(",").trim().ifEmpty { display }
                    val dist =
                        if (loc != null && !lat.isNaN() && !lng.isNaN()) {
                            haversineMeters(loc.latitude, loc.longitude, lat, lng)
                        } else {
                            null
                        }
                    rows.add(Triple(name, display, dist))
                }
                rows.sortBy { it.third ?: Double.MAX_VALUE }
                val head =
                    if (loc != null) {
                        "按当前位置附近搜「$query」，找到 ${rows.size} 个："
                    } else {
                        "按名字搜「$query」，找到 ${rows.size} 个（没拿到定位，距离未知）："
                    }
                head + "\n" + rows.mapIndexed { i, (name, display, dist) ->
                    val d = dist?.let {
                        if (it < 1000) "约 ${it.toInt()} 米"
                        else "约 ${"%.1f".format(it / 1000)} 公里"
                    } ?: "距离未知"
                    "${i + 1}. $name（$d）— $display"
                }.joinToString("\n")
            }
        } catch (e: Exception) {
            "搜附近地点失败：${e.message ?: e.javaClass.simpleName}（可能没联网、或地名服务打不开）"
        }
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * asin(sqrt(a))
    }
}
