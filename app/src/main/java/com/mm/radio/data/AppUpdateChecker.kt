package com.mm.radio.data

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 应用内自动更新（2026-12-07 用户要求）：
 * 启动时最多每天检查一次 GitHub bestmiao/my-radio 的最新 Release；
 * 有新版就弹更新对话框，点“更新”下载 APK 并调用系统安装。
 * 任何网络/API 失败都静默，不弹窗，下次启动再试。
 * 注意：首个带自动更新的 Release 就是 1.0.5 本身，无法对真实 Release 做端到端验证。
 */
object AppUpdateChecker {
    private const val TAG = "AppUpdateChecker"
    private const val API_URL = "https://api.github.com/repos/bestmiao/my-radio/releases/latest"
    private const val PREFS = "radio_prefs"
    private const val KEY_LAST_CHECK = "update_last_check_ms"
    private const val KEY_DISMISSED = "update_dismissed_version"
    private const val CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000
    private const val CONNECT_TIMEOUT = 10_000
    private const val READ_TIMEOUT = 15_000
    private const val FILE_PROVIDER_AUTHORITY = "com.mm.radio.fileprovider"

    private data class Release(val tag: String, val version: String, val apkUrl: String)

    /** 在 MainActivity 启动时调用；全部后台执行，失败静默。 */
    fun check(activity: Activity) {
        Thread {
            try {
                val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val lastCheck = prefs.getLong(KEY_LAST_CHECK, 0)
                if (System.currentTimeMillis() - lastCheck < CHECK_INTERVAL_MS) return@Thread
                val release = fetchLatestRelease() ?: return@Thread
                // 只有拿到 API 的明确答复才记时间，失败不记，下次启动再试
                prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
                val current = currentVersion(activity) ?: return@Thread
                val latest = release.version
                if (latest.isEmpty() || !isNewer(latest, current)) return@Thread
                if (prefs.getString(KEY_DISMISSED, null) == release.tag) return@Thread
                activity.runOnUiThread { showUpdateDialog(activity, prefs, release, current) }
            } catch (e: Exception) {
                Log.w(TAG, "update check failed: ${e.message}")
            }
        }.start()
    }

    /** 查 GitHub 最新 Release；tag 如 v1.0.5 或 1.0.5 都接受；取第一个 .apk 附件。 */
    private fun fetchLatestRelease(): Release? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(API_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("User-Agent", "MX")
                setRequestProperty("Accept", "application/vnd.github+json")
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = READ_TIMEOUT
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "GitHub API -> ${conn.responseCode}")
                return null
            }
            val json = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
                .use { it.readText() }
            val obj = JSONObject(json)
            val tag = obj.optString("tag_name").trim()
            if (tag.isEmpty()) return null
            // Release 标题写对了版本号时优先用标题：曾有 tag 误写成 10.30（标题 1.0.30），
            // 只认 tag 会把 1.0.30 误判成比 1.0.31 还新，天天弹更新。
            val version = parseVersion(obj.optString("name")) ?: parseVersion(tag) ?: return null
            val assets = obj.optJSONArray("assets") ?: return null
            var apkUrl: String? = null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk", ignoreCase = true)) {
                    apkUrl = a.optString("browser_download_url")
                    if (apkUrl.isNotEmpty()) break
                }
            }
            if (apkUrl.isNullOrEmpty()) return null
            Release(tag, version, apkUrl)
        } catch (e: Exception) {
            Log.w(TAG, "fetchLatestRelease failed: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun currentVersion(context: Context): String? {
        return try {
            val pm = context.packageManager
            val info = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            info.versionName
        } catch (e: Exception) {
            Log.w(TAG, "currentVersion failed: ${e.message}")
            null
        }
    }

    /** 从标题/tag 里提取三段版本号（如 1.0.31、v1.0.31）；提不到返回 null。 */
    fun parseVersion(raw: String?): String? {
        val m = Regex("""v?(\d+)\.(\d+)\.(\d+)""").find(raw?.trim().orEmpty()) ?: return null
        return "${m.groupValues[1]}.${m.groupValues[2]}.${m.groupValues[3]}"
    }

    /** 语义比较：1.0.6 > 1.0.5；数字相等时带 -beta 这类后缀的算更旧。 */
    fun isNewer(latest: String, current: String): Boolean {
        val l = latest.split(".", "-")
        val c = current.split(".", "-")
        val n = maxOf(l.size, c.size)
        for (i in 0 until n) {
            val lv = l.getOrNull(i)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
            val cv = c.getOrNull(i)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
            if (lv != cv) return lv > cv
        }
        val lHasSuffix = latest.contains("-")
        val cHasSuffix = current.contains("-")
        if (lHasSuffix != cHasSuffix) return cHasSuffix
        return false
    }

    private fun showUpdateDialog(
        activity: Activity,
        prefs: SharedPreferences,
        release: Release,
        current: String,
    ) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("发现新版本")
            .setMessage("MX ${release.version} 已发布，当前版本 $current，是否现在更新？")
            .setPositiveButton("更新") { _, _ -> downloadAndInstall(activity, release) }
            .setNegativeButton("以后说") { _, _ ->
                // 记住这个版本不再提示；有更新的版本再弹
                prefs.edit().putString(KEY_DISMISSED, release.tag).apply()
            }
            .setCancelable(true)
            .show()
    }

    private fun downloadAndInstall(activity: Activity, release: Release) {
        Toast.makeText(activity, "正在下载更新…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
                val file = File(dir, "mx-${release.tag}.apk")
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        setRequestProperty("User-Agent", "MX")
                        connectTimeout = CONNECT_TIMEOUT
                        readTimeout = 60_000
                        instanceFollowRedirects = true
                    }
                    if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                        throw Exception("HTTP ${conn.responseCode}")
                    }
                    conn.inputStream.use { input ->
                        FileOutputStream(file).use { out -> input.copyTo(out) }
                    }
                } finally {
                    conn?.disconnect()
                }
                activity.runOnUiThread { installApk(activity, file) }
            } catch (e: Exception) {
                Log.w(TAG, "download failed: ${e.message}")
                activity.runOnUiThread {
                    Toast.makeText(activity, "更新下载失败，请稍后再试", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun installApk(activity: Activity, file: File) {
        try {
            val uri: Uri = FileProvider.getUriForFile(activity, FILE_PROVIDER_AUTHORITY, file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            // 系统“允许安装未知应用”里用户拒绝 → 系统直接返回，不做任何事
        } catch (e: Exception) {
            Log.w(TAG, "install intent failed: ${e.message}")
        }
    }
}
