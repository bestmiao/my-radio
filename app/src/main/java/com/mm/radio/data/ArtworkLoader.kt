package com.mm.radio.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import com.mm.radio.R
import com.mm.radio.model.Station
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 电台封面（logo）加载器。
 * 来源（按优先级）：
 * 1) APK 里打包的台标（assets/artwork/<uuid>.png，构建时从 favicon 下载转换而来，
 *    离线可用，不依赖手机网络——2026-12-07 用户反馈台标不显示，原因是手机网络
 *    够不到很多 favicon 域名，改为打包进安装包）；
 * 2) 磁盘缓存（cacheDir/artwork/<uuid>.png，API 新台下载后写入）；
 * 3) 联网下载 station.favicon。
 * 没有 logo 或下载失败时，列表行保留彩色首字色块（永不留空）；通知/插件用 APP 图标兜底。
 */
object ArtworkLoader {
    private const val TAG = "ArtworkLoader"
    private const val MAX_DIM = 512 // 通知/桌面插件用的封面最大边
    private const val CONNECT_TIMEOUT = 8_000
    private const val READ_TIMEOUT = 10_000
    private const val MAX_BYTES = 2 * 1024 * 1024

    private val mainHandler = Handler(Looper.getMainLooper())

    // 1.0.33 卡顿优化：台标内存缓存。以前列表每行绑定、播放条每次状态变化都同步
    // 解码磁盘/assets 图片，主线程被反复占住，滑动和切台都卡。解码一次进内存，
    // 之后直接拿；上限约 8MB（台标小图，75 个台也装得下）。
    private val memoryCache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** 只看内存缓存（不读磁盘、不解码）：列表绑定等主线程场景用这个，miss 再走 load 异步取。 */
    fun peekMemory(station: Station): Bitmap? = memoryCache.get(station.uuid)

    // 同一个台同时只下载一次：列表快速滑动时同一行反复绑定，以前会起一堆线程重复下载同一张图
    private val inFlight = HashSet<String>()

    private fun artworkDir(context: Context): File =
        File(context.cacheDir, "artwork").apply { if (!exists()) mkdirs() }

    private fun cacheFile(context: Context, station: Station): File {
        val safe = station.uuid.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(artworkDir(context), "$safe.png")
    }

    /** 同步读缓存（命中返回 Bitmap，未命中返回 null）。先读磁盘缓存，再读 APK 打包的台标。 */
    fun getCached(context: Context, station: Station): Bitmap? {
        memoryCache.get(station.uuid)?.let { return it }
        val f = cacheFile(context, station)
        if (f.exists()) {
            try {
                BitmapFactory.decodeFile(f.absolutePath)?.let { memoryCache.put(station.uuid, it); return it }
            } catch (e: Exception) {
                Log.w(TAG, "decode cached artwork failed: ${e.message}")
            }
        }
        return getBundled(context, station)?.also { memoryCache.put(station.uuid, it) }
    }

    /** APK 里打包的台标（assets/artwork/<uuid>.png）；没有返回 null。 */
    fun getBundled(context: Context, station: Station): Bitmap? {
        val safe = station.uuid.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return try {
            context.assets.open("artwork/$safe.png").use { BitmapFactory.decodeStream(it) }
        } catch (e: Exception) {
            null
        }
    }

    /** APP 图标（珊瑚红声波）做兜底封面。 */
    fun appIconBitmap(context: Context): Bitmap? {
        return try {
            BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher)
        } catch (e: Exception) {
            Log.w(TAG, "decode app icon failed: ${e.message}")
            null
        }
    }

    /**
     * 取封面 Bitmap（缓存优先，否则后台下载；失败则用 APP 图标）。
     * 回调在主线程。maxDim 控制最大边（通知用 512，桌面插件用 256 更省）。
     * fallbackToAppIcon=false 时下载失败返回 null（列表行用：失败就保留彩色字块）。
     */
    fun load(
        context: Context,
        station: Station,
        maxDim: Int = MAX_DIM,
        fallbackToAppIcon: Boolean = true,
        onReady: (Bitmap?) -> Unit,
    ) {
        peekMemory(station)?.let {
            onReady(it)
            return
        }
        synchronized(inFlight) {
            if (!inFlight.add(station.uuid)) {
                // 已有线程在取这个台的图：稍等后从内存缓存拿，拿不到就返回 null 由界面保留字块
                mainHandler.postDelayed({ onReady(peekMemory(station)) }, 600)
                return
            }
        }
        val appContext = context.applicationContext
        Thread {
            try {
            // 磁盘/assets 解码也放后台，不占主线程（1.0.33）
            var bmp: Bitmap? = getCached(appContext, station)
            val url = station.favicon.trim()
            if (bmp == null && url.isNotEmpty()) {
                bmp = downloadBitmap(url, maxDim)
                if (bmp != null) {
                    val bitmap = bmp
                    // 写缓存
                    try {
                        FileOutputStream(cacheFile(appContext, station)).use {
                            bitmap.compress(Bitmap.CompressFormat.PNG, 90, it)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "save artwork cache failed: ${e.message}")
                    }
                }
            }
            if (bmp == null && fallbackToAppIcon) {
                // 兜底：APP 图标
                bmp = appIconBitmap(appContext)?.let { scaleDown(it, maxDim) }
            }
            if (bmp != null) memoryCache.put(station.uuid, bmp)
            val result = bmp
            mainHandler.post { onReady(result) }
            } finally {
                synchronized(inFlight) { inFlight.remove(station.uuid) }
            }
        }.start()
    }

    private fun downloadBitmap(urlStr: String, maxDim: Int): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("User-Agent", "MusicRadio/1.0")
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = READ_TIMEOUT
                instanceFollowRedirects = true
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val contentType = conn.contentType.orEmpty().lowercase()
            // 只接受图片（有些 favicon 地址返回 html/404 页面）
            if (!contentType.startsWith("image/") && !contentType.contains("icon")) {
                Log.w(TAG, "favicon not an image: $urlStr ($contentType)")
                return null
            }
            val bytes = conn.inputStream.use { it.readBytes().take(MAX_BYTES).toByteArray() }
            if (bytes.isEmpty()) return null
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) sample *= 2
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        } catch (e: Exception) {
            Log.w(TAG, "download artwork failed ($urlStr): ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun scaleDown(bmp: Bitmap, maxDim: Int): Bitmap {
        if (bmp.width <= maxDim && bmp.height <= maxDim) return bmp
        val scale = maxDim.toFloat() / maxOf(bmp.width, bmp.height)
        val w = (bmp.width * scale).toInt().coerceAtLeast(1)
        val h = (bmp.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bmp, w, h, true)
    }
}
