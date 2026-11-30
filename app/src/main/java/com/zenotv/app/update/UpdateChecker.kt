package com.zenotv.app.update

import com.zenotv.app.DnsConfig
import com.zenotv.app.Prefs
import com.zenotv.app.VlcUserAgent
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.zenotv.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * In-app updater (plan §20, mirrored from Zeno Play): checks the
 * GitHub releases of this repo, downloads the new APK and installs it
 * — no uninstall, no manual download, same signing key every time
 * (so the install goes over the old version).
 *
 * The check reads GitHub ONLY — it sends no user data anywhere.
 *
 * Two entry points:
 *  - manual, from Settings («Vérifier les mises à jour») — [check];
 *  - automatic, periodic: [maybeCheckAutomatically] runs at app
 *    start, at most once every [AUTO_CHECK_INTERVAL_MS], and posts a
 *    notification when an update is available.
 *
 * Asset choice: the `-universal` APK is preferred (one file with
 * arm64-v8a + armeabi-v7a — Zeno Play v1.0.17 lesson: per-ABI files
 * are a fallback, never the first pick).
 *
 * Dialog-width lesson (Zeno Play v1.0.15): the update dialogs must
 * be given an explicit width (90% of the screen) — a bare Dialog
 * measures ~0 wide on a 720px phone. That sizing lives in the
 * Settings UI that shows the dialogs.
 */
object UpdateChecker {

    private const val REPO = "mokni3009-prog/ZenoTV"
    private const val API_URL = "https://api.github.com/repos/$REPO/releases/latest"

    /** Automatic check at most once a day (checked at app start). */
    const val AUTO_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

    private const val UPDATE_PREFS = "zeno_tv_update"
    private const val KEY_LAST_AUTO_CHECK_MS = "last_auto_check_ms"
    private const val KEY_LAST_NOTIFIED_VERSION = "last_notified_version"

    private const val NOTIF_CHANNEL_ID = "zeno_tv_updates"
    private const val NOTIF_ID = 1002

    private val http = OkHttpClient.Builder()
        .addInterceptor(VlcUserAgent.userAgentInterceptor())
        .dns(DnsConfig.currentDns)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** Set by [cancelDownload]: the in-flight download stops at the
     *  next buffer and the partial file is deleted silently. */
    @Volatile
    var downloadCancelled: Boolean = false
        private set

    fun cancelDownload() {
        downloadCancelled = true
    }

    data class UpdateInfo(
        val versionName: String,
        val apkUrl: String,
        val size: Long,
        /** T-122: SHA-256 of the APK from the release's checksum
         *  asset, when the release publishes one; null otherwise
         *  (then the size check in [download] is the verification). */
        val sha256: String? = null
    )

    /** Returns an update if the latest release is newer than [currentVersion]. */
    suspend fun check(currentVersion: String): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(API_URL)
                .header("Accept", "application/vnd.github+json")
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val json = JSONObject(resp.body?.string().orEmpty())
                val tag = json.optString("tag_name").removePrefix("v")
                if (tag.isBlank() || tag == currentVersion) return@withContext null
                if (compareVersions(tag, currentVersion) <= 0) return@withContext null
                val assets = json.optJSONArray("assets") ?: return@withContext null
                var fallback: UpdateInfo? = null
                var checksumAssetUrl: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name")
                    // T-122: remember the checksum asset (if the
                    // release publishes one) — it is fetched after
                    // the APK asset is chosen, below.
                    val lower = name.lowercase()
                    if (lower.endsWith(".sha256") || lower.endsWith(".sha256.txt") ||
                        "checksum" in lower
                    ) {
                        if (checksumAssetUrl == null) {
                            checksumAssetUrl = a.optString("browser_download_url")
                        }
                        continue
                    }
                    if (!name.endsWith(".apk")) continue
                    val info = UpdateInfo(
                        versionName = tag,
                        apkUrl = a.optString("browser_download_url"),
                        size = a.optLong("size")
                    )
                    // The universal APK (both ABIs) is the first pick.
                    if ("-universal" in name) {
                        return@withContext withChecksum(info, checksumAssetUrl)
                    }
                    if (fallback == null) fallback = info
                }
                fallback?.let { withChecksum(it, checksumAssetUrl) }
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * T-122 (quiblo pattern): when the release publishes a checksum
     * file, download it and attach the SHA-256 of the chosen APK.
     * The file is small text (`<sha256>  <filename>` per line);
     * a missing or unreadable checksum file is not an error — the
     * size check in [download] stays the verification then.
     */
    private fun withChecksum(info: UpdateInfo, checksumAssetUrl: String?): UpdateInfo {
        val url = checksumAssetUrl?.takeIf { it.isNotBlank() } ?: return info
        return try {
            val req = Request.Builder().url(url).build()
            val text = http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return info
                resp.body?.string().orEmpty()
            }
            val apkName = info.apkUrl.substringAfterLast('/').substringBefore('?')
            for (rawLine in text.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                val parts = line.split(Regex("\\s+"))
                if (parts.size < 2) continue
                val hash = parts[0].lowercase()
                val name = parts.last().trimStart('*')
                if (hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' } &&
                    (name == apkName || name.endsWith(apkName))
                ) {
                    return info.copy(sha256 = hash)
                }
            }
            info
        } catch (_: Exception) {
            info
        }
    }

    /** SHA-256 of a file, lowercase hex (T-122). */
    fun sha256Of(file: File): String? = try {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    } catch (_: Exception) {
        null
    }

    /**
     * Automatic periodic check (call from the Application's onCreate).
     * At most once per [AUTO_CHECK_INTERVAL_MS]; when an update is
     * found that was not already notified, posts a notification.
     * Never throws, never blocks startup.
     */
    fun maybeCheckAutomatically(context: Context) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // The automatic check honours the setting (v1.0.4):
                // updateCheckAuto defaults to ON, so behaviour is
                // unchanged unless the user ever turns it off.
                if (!Prefs.updateCheckAuto) return@launch
                val prefs = context.applicationContext.getSharedPreferences(
                    UPDATE_PREFS, Context.MODE_PRIVATE
                )
                val lastCheck = prefs.getLong(KEY_LAST_AUTO_CHECK_MS, 0L)
                val now = System.currentTimeMillis()
                if (now - lastCheck < AUTO_CHECK_INTERVAL_MS) return@launch
                prefs.edit().putLong(KEY_LAST_AUTO_CHECK_MS, now).apply()
                val current = currentVersion(context)
                val info = check(current) ?: return@launch
                val lastNotified = prefs.getString(KEY_LAST_NOTIFIED_VERSION, null)
                if (lastNotified == info.versionName) return@launch
                prefs.edit().putString(KEY_LAST_NOTIFIED_VERSION, info.versionName).apply()
                notifyUpdateAvailable(context, info)
            } catch (_: Exception) {
            }
        }
    }

    /** Notification: an update is available (tap opens Settings). */
    fun notifyUpdateAvailable(context: Context, info: UpdateInfo) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return // No notification permission — the manual check still works.
            }
            val appContext = context.applicationContext
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    NOTIF_CHANNEL_ID,
                    updateString(appContext, "update_channel", "Mises à jour"),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = updateString(
                        appContext, "update_channel_desc",
                        "Notifications de mise à jour de Zeno TV"
                    )
                }
                nm.createNotificationChannel(channel)
            }
            val openIntent = Intent(
                appContext, com.zenotv.app.ui.SettingsActivity::class.java
            ).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP }
            val pending = PendingIntent.getActivity(
                appContext, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(appContext, NOTIF_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_download)
                .setContentTitle(
                    appContext.getString(R.string.update_available, info.versionName)
                )
                .setContentText(
                    updateString(
                        appContext, "update_tap_to_install",
                        "Appuyez pour ouvrir les réglages et installer"
                    )
                )
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, notif)
        } catch (_: Exception) {
        }
    }

    /**
     * String lookup by name with a French fallback: the three update
     * strings live in strings.xml when the UI owner adds them; until
     * then the literal fallback keeps the notification working.
     */
    private fun updateString(context: Context, name: String, fallback: String): String {
        val id = context.resources.getIdentifier(name, "string", context.packageName)
        return if (id != 0) {
            try {
                context.getString(id)
            } catch (_: Exception) {
                fallback
            }
        } else {
            fallback
        }
    }

    /**
     * Download the APK. [expectedSize] is the asset size from the
     * release (UpdateInfo.size): a truncated download is rejected
     * instead of being installed as if complete (v1.0.4).
     * [expectedSha256] is the release's checksum for the APK
     * (UpdateInfo.sha256, T-122): when present, a download whose
     * SHA-256 differs is rejected the same way — a corrupted or
     * substituted file is never installed.
     */
    suspend fun download(
        context: Context, url: String, onProgress: (Int) -> Unit,
        expectedSize: Long = -1L, expectedSha256: String? = null
    ): File? =
        withContext(Dispatchers.IO) {
            downloadCancelled = false
            val file = File(context.cacheDir, "zeno-tv-update.apk")
            var ok = false
            try {
                val req = Request.Builder().url(url).build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val total = resp.body?.contentLength() ?: -1L
                    resp.body?.byteStream()?.use { input ->
                        file.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var read: Int
                            var done = 0L
                            while (input.read(buffer).also { read = it } != -1) {
                                if (downloadCancelled) {
                                    return@withContext null // partial file deleted below
                                }
                                output.write(buffer, 0, read)
                                done += read.toLong()
                                if (total > 0) onProgress(((done * 100) / total).toInt())
                            }
                        }
                    }
                    // Size check: a short file is a broken download.
                    if (expectedSize > 0 && file.length() != expectedSize) {
                        return@withContext null
                    }
                    // T-122: checksum check (only when the release
                    // published one — otherwise the size check above
                    // is the verification).
                    if (!expectedSha256.isNullOrBlank() &&
                        sha256Of(file) != expectedSha256.lowercase()
                    ) {
                        return@withContext null
                    }
                    ok = true
                    file
                }
            } catch (_: Exception) {
                null
            } finally {
                // Cancelled, failed or truncated: never leave a
                // partial APK behind (v1.0.4: the old code deleted it
                // only on cancel, not on a network failure).
                if (!ok) {
                    try {
                        file.delete()
                    } catch (_: Exception) {
                    }
                }
            }
        }

    fun install(context: Context, apk: File) {
        val uri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            androidx.core.content.FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", apk
            )
        } else {
            Uri.fromFile(apk)
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }

    fun compareVersions(a: String, b: String): Int {
        val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    fun currentVersion(context: Context): String {
        return try {
            context.packageManager
                .getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        } catch (_: PackageManager.NameNotFoundException) {
            "1.0.0"
        }
    }
}

/** Receives the install-completed broadcast after an update. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // The app was updated — nothing to do; the new version runs.
        }
    }
}
