package com.mm.radio.data

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 应用内自动更新（2026-12-25 哥哥定版）：
 * 只看 GitHub bestmiao/my-radio 的最新 Release（/releases/latest），三段版本号判定，
 * 旧版/同版不更新；有新版后台静默下载 APK（不弹窗、不打扰播放），
 * 下载完成并校验包名/版本后才弹窗「新版本已下载，是否安装？」，
 * 按钮「以后 / 安装」等宽；点以后记住该版本不再弹，更新的版本再弹。
 * 任何网络/API/下载失败都静默，下次启动再试。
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

    /** 更新决策：只有最新版严格大于当前版、且没被点过「以后」才下载。 */
    enum class Decision { NO_UPDATE, DISMISSED, DOWNLOAD }

    fun decide(latest: String?, current: String?, dismissed: String?): Decision {
        if (latest.isNullOrEmpty() || current.isNullOrEmpty()) return Decision.NO_UPDATE
        if (!isNewer(latest, current)) return Decision.NO_UPDATE
        if (dismissed == latest) return Decision.DISMISSED
        return Decision.DOWNLOAD
    }

    /** 在 MainActivity 启动时调用；全部后台执行，失败静默，不打扰播放。 */
    fun check(activity: Activity) {
        Thread {
            try {
                val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val lastCheck = prefs.getLong(KEY_LAST_CHECK, 0)
                if (System.currentTimeMillis() - lastCheck < CHECK_INTERVAL_MS) return@Thread
                val release = fetchLatestRelease() ?: return@Thread
                val current = currentVersion(activity) ?: return@Thread
                when (decide(release.version, current, prefs.getString(KEY_DISMISSED, null))) {
                    Decision.NO_UPDATE, Decision.DISMISSED -> {
                        // 已确认无需更新，记时间，每天最多查一次
                        prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
                        return@Thread
                    }
                    Decision.DOWNLOAD -> Unit
                }
                // 静默下载：不弹窗、不 Toast，下载完校验通过才问装不装
                val file = downloadSilently(activity, release) ?: return@Thread
                if (!isValidApk(activity, file, release.version)) {
                    file.delete()
                    Log.w(TAG, "downloaded apk invalid, discarded")
                    return@Thread
                }
                prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        showInstallDialog(activity, prefs, release, file)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "update check failed: ${e.message}")
            }
        }.start()
    }

    /** 只查最新 Release；取第一个 .apk 附件。 */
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
            // 只认 tag 会把 1.0.30 误判成比 1.0.31 还新，天天弹更新（1.0.32 防误弹逻辑）。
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

    /** 静默下载到 cacheDir/updates；已下好且校验过的同版本直接复用，不重复下载。 */
    private fun downloadSilently(activity: Activity, release: Release): File? {
        val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
        val file = File(dir, "mx-${release.version}.apk")
        if (file.exists() && isValidApk(activity, file, release.version)) return file
        val part = File(dir, "mx-${release.version}.apk.part")
        var conn: HttpURLConnection? = null
        return try {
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
                FileOutputStream(part).use { out -> input.copyTo(out) }
            }
            if (file.exists()) file.delete()
            if (!part.renameTo(file)) throw Exception("rename failed")
            file
        } catch (e: Exception) {
            Log.w(TAG, "silent download failed: ${e.message}")
            part.delete()
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** 校验下载的确实是本应用的该版本 APK，防下到残包/错包还弹窗。 */
    private fun isValidApk(context: Context, file: File, version: String): Boolean {
        if (!file.exists() || file.length() <= 0) return false
        return try {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            info != null && info.packageName == context.packageName && info.versionName == version
        } catch (e: Exception) {
            false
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

    /** 语义比较：1.0.6 > 1.0.5；数字相等时带 -beta 这类后缀的算更旧；同版不算新。 */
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

    /** 下载完成弹窗（效果图定版）：「以后 / 安装」等宽，点以后该版本不再弹。 */
    private fun showInstallDialog(
        activity: Activity,
        prefs: SharedPreferences,
        release: Release,
        file: File,
    ) {
        fun dp(v: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics
        ).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(20))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#12263F"))
                setStroke(dp(1), Color.parseColor("#2E5F8A"))
            }
        }
        root.addView(TextView(activity).apply {
            text = "新版本已下载\n是否安装？"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(activity).apply {
            text = "MX ${release.version} · 后台静默下载完成"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#9FC3E8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(10), 0, dp(18))
        })

        val dialog = AlertDialog.Builder(activity).setView(root).setCancelable(false).create()

        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        fun button(label: String, filled: Boolean, onClick: () -> Unit): Button =
            Button(activity).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                isAllCaps = false
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    if (filled) setColor(Color.parseColor("#1E90FF"))
                    else {
                        setColor(Color.parseColor("#1B3A5C"))
                        setStroke(dp(1), Color.parseColor("#4A7CA5"))
                    }
                }
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    if (filled) marginStart = dp(6) else marginEnd = dp(6)
                }
                setOnClickListener { onClick() }
            }
        row.addView(button("以后", filled = false) {
            // 记住这个版本不再弹；有更新的版本再弹
            prefs.edit().putString(KEY_DISMISSED, release.version).apply()
            dialog.dismiss()
        })
        row.addView(button("安装", filled = true) {
            dialog.dismiss()
            installApk(activity, file)
        })
        root.addView(row)
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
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
