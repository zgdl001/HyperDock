package com.hyperdock.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/** Stable release numbers only. Reject prereleases, malformed or overflowing components. */
internal object UpdateVersion {
    fun parse(value: String): List<Int>? {
        val match = Regex("^v?([0-9]{1,9})\\.([0-9]{1,9})\\.([0-9]{1,9})$").matchEntire(value) ?: return null
        return match.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
    }

    fun compare(a: String, b: String): Int? {
        val lhs = parse(a) ?: return null
        val rhs = parse(b) ?: return null
        for (i in 0..2) {
            val c = lhs[i].compareTo(rhs[i])
            if (c != 0) return c
        }
        return 0
    }
}

/** Opt-in, read-only fixed GitHub endpoint. No device IDs, authentication, analytics,
 * downloaded executable or silent installations; all network I/O stays off Dock's queues. */
object UpdateChecker {
    private const val API = "https://api.github.com/repos/zgdl001/HyperDock/releases/latest"
    const val RELEASE_PAGE = "https://github.com/zgdl001/HyperDock/releases/latest"
    private const val PREFS = "hyperdock_updates"
    private const val ENABLED = "auto_check"
    private const val ATTEMPT = "last_attempt"
    private const val SUCCESS = "last_success"
    private const val NOTIFIED = "last_notified"
    private const val CHANNEL = "hyperdock_updates"
    private const val NOTICE_ID = 4722
    private const val DAY = 86_400_000L
    private const val RETRY = 7_200_000L
    private const val MAX_RESPONSE = 524_288
    private val running = AtomicBoolean(false)
    private val ui = Handler(Looper.getMainLooper())

    data class Result(val current: String, val latest: String? = null, val newer: Boolean = false,
                      val error: String? = null)
    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun enabled(c: Context) = prefs(c).getBoolean(ENABLED, false)
    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(ENABLED, on).apply()
        if (!on) c.getSystemService(NotificationManager::class.java)?.cancel(NOTICE_ID)
        else maybeCheck(c)
    }

    fun currentVersion(c: Context): String = runCatching {
        @Suppress("DEPRECATION")
        c.packageManager.getPackageInfo(c.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    fun maybeCheck(c: Context) {
        if (enabled(c)) start(c, false, null)
    }

    /** False means another query is already in progress. Manual check works when auto is off. */
    fun checkNow(c: Context, callback: (Result) -> Unit): Boolean = start(c, true, callback)

    private fun start(c: Context, manual: Boolean, callback: ((Result) -> Unit)?): Boolean {
        val app = c.applicationContext
        val p = prefs(app)
        val now = System.currentTimeMillis()
        if (!manual) {
            val last = p.getLong(ATTEMPT, 0)
            val elapsed = now - last
            val interval = if (p.getBoolean(SUCCESS, false)) DAY else RETRY
            if (last != 0L && elapsed in 0 until interval) return false
        }
        if (!running.compareAndSet(false, true)) return false
        p.edit().putLong(ATTEMPT, now).putBoolean(SUCCESS, false).apply()
        Thread({
            val current = currentVersion(app)
            val result = try {
                val latest = fetchLatest()
                val comparison = UpdateVersion.compare(latest, current) ?: error("invalid version")
                Result(current, latest, comparison > 0)
            } catch (_: Exception) {
                Result(current, error = "无法连接 GitHub 或读取发行版，请稍后重试。")
            }
            p.edit().putBoolean(SUCCESS, result.error == null).apply()
            running.set(false)
            ui.post {
                if (!manual && enabled(app) && result.newer && result.latest != null) {
                    notifyAvailable(app, result.latest)
                }
                callback?.invoke(result)
            }
        }, "hd-update-check").apply { isDaemon = true; start() }
        return true
    }

    private fun fetchLatest(): String {
        val connection = URL(API).openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 6000
            connection.readTimeout = 6000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "HyperDock-UpdateCheck")
            if (connection.responseCode != 200) error("HTTP error")
            val bytes = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > MAX_RESPONSE) error("response too large")
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            val data = JSONObject(String(bytes, Charsets.UTF_8))
            if (data.optBoolean("draft", true) || data.optBoolean("prerelease", true)) error("not stable")
            val version = data.getString("tag_name").removePrefix("v")
            if (UpdateVersion.parse(version) == null) error("invalid version")
            val assets = data.getJSONArray("assets")
            val apkName = "HyperDock-v" + version + ".apk"
            val hasApk = (0 until assets.length()).any { i ->
                val asset = assets.optJSONObject(i)
                asset?.optString("name") == apkName && asset.optString("state") == "uploaded"
            }
            if (!hasApk) error("no APK")
            return version
        } finally {
            connection.disconnect()
        }
    }

    private fun notifyAvailable(c: Context, latest: String) {
        // Only notify once per available version. If permission/channel is off, don't mark delivered.
        val p = prefs(c)
        if (p.getString(NOTIFIED, "") == latest) return
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (!nm.areNotificationsEnabled()) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "HyperDock 版本更新", NotificationManager.IMPORTANCE_DEFAULT))
        if (nm.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val open = PendingIntent.getActivity(c, NOTICE_ID,
            Intent(Intent.ACTION_VIEW, Uri.parse(RELEASE_PAGE)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            nm.notify(NOTICE_ID, Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_dock)
                .setContentTitle("HyperDock 有新版本")
                .setContentText("v" + latest + " 已发布，点击查看。")
                .setAutoCancel(true)
                .setContentIntent(open)
                .build())
            p.edit().putString(NOTIFIED, latest).apply()
        } catch (_: SecurityException) {
            // Notifications may be switched off while the request is in flight.
        }
    }
}
