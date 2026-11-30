package com.zenotv.app.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.zenotv.app.Prefs
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * On-device storage (plan rule 12-د, user decision 2026-11-29).
 *
 * 1. ALL app data lives on the device — the local Room database
 *    holds everything worth saving (library, playlists, favorites,
 *    settings, watch history / resume, self-test results).
 *    Nothing is stored in the cloud, nothing leaves the device.
 *    (Error reports are the only exception, and only when the user
 *    (Error reports are the only exception: crash reports are
 *    sent automatically — on by default, opt-out in Settings —
 *    so a crash can be fixed. No listening/watching data is
 *    ever sent.)
 * 2. Once the user grants file access, the app creates a dedicated
 *    folder "Zeno TV" in shared storage
 *    (/storage/emulated/0/Zeno TV/) with subfolders Playlists,
 *    Covers, Backups, Logs — and saves the app's data files
 *    there, plus regular backups/exports of the database. Crash
 *    logs also land in Logs/ (local file first, always — even
 *    when crash reporting is turned off in Settings).
 * 3. The LIVE Room database itself stays in internal storage
 *    (standard, fast, safe); the folder holds the data files and
 *    the database backups/exports.
 *
 * TECHNICAL REALITY (Android 11+): creating a folder at the shared
 * storage root needs MANAGE_EXTERNAL_STORAGE (All files access),
 * granted in the system Settings page
 * (Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION) — the app
 * explains first, then opens that page. If the user denies it, the
 * app falls back to its app-specific external directory (no
 * permission needed) and keeps working — never blocked, never losing
 * data because of a denial. The user can grant it later from
 * Settings ("Stockage").
 */
object DeviceStorage {

    private const val TAG = "DeviceStorage"

    const val FOLDER_NAME = "Zeno TV"

    val SUBFOLDERS = listOf("Playlists", "Covers", "Backups", "Logs")

    private const val DB_NAME = "zeno-tv.db"

    /** At most one automatic backup a day. */
    private const val BACKUP_INTERVAL_MS = 24L * 60 * 60 * 1000

    /** All-files access granted? On Android 10 (API 29) scoped storage
     *  blocks the shared root, so the answer is always false there. */
    fun hasAllFilesAccess(context: Context): Boolean {
        return when {
            Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
            Build.VERSION.SDK_INT <= 28 -> ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            else -> false
        }
    }

    /**
     * The active root: the shared "Zeno TV" folder when all-files
     * access is granted, else the app-specific external directory
     * (Android/data/com.zenotv.app/files/Zeno TV) — no
     * permission needed, the app always keeps working.
     */
    fun root(context: Context): File {
        return if (hasAllFilesAccess(context)) {
            File(Environment.getExternalStorageDirectory(), FOLDER_NAME)
        } else {
            File(context.getExternalFilesDir(null), FOLDER_NAME)
        }
    }

    fun subfolder(context: Context, name: String): File = File(root(context), name)

    /**
     * Intent for the system All-files-access page (Android 11+).
     * The first-launch window explains in plain words why the app
     * asks, then opens this page; "Plus tard" never blocks the app.
     * Below API 30 the action does not exist — fall back to the app
     * details page (v1.0.4: no callers yet, but an unguarded intent
     * would crash if ever used on an old phone).
     */
    fun allFilesAccessIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= 30) {
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        }

    /** A playlist file inside Playlists/ (exported m3u lists live here). */
    fun playlistFile(context: Context, fileName: String): File =
        File(subfolder(context, "Playlists"), fileName)

    /** A downloaded cover/poster inside Covers/. */
    fun coverFile(context: Context, fileName: String): File =
        File(subfolder(context, "Covers"), fileName)

    /** Delete old timestamped database backups, keeping the newest [keep]. */
    fun pruneOldBackups(context: Context, keep: Int = 7) {
        try {
            val backups = subfolder(context, "Backups")
            val files = backups.listFiles()
                ?.filter { it.name.startsWith("zeno-tv-") && it.name.endsWith(".db") }
                ?.sortedByDescending { it.lastModified() }
                ?: return
            files.drop(keep).forEach { file ->
                file.delete()
                File(file.path + "-wal").delete()
                File(file.path + "-shm").delete()
            }
        } catch (e: Exception) {
            // v1.0.4: a silent failure here used to hide a broken
            // backup rotation (the disk could fill up unnoticed).
            Log.e(TAG, "pruneOldBackups failed", e)
        }
    }

    /** Create the root + all subfolders. Never throws; returns the root. */
    fun ensureFolders(context: Context): File {
        val r = root(context)
        try {
            r.mkdirs()
            for (sub in SUBFOLDERS) File(r, sub).mkdirs()
        } catch (_: Exception) {
        }
        return r
    }

    /**
     * Copy the live Room database (+ WAL sidecars, same base name) into
     * Backups/, plus a stable "zeno-tv-latest.db" export overwritten
     * each time. Returns the timestamped backup file, or null on
     * failure. Never throws.
     */
    fun backupDatabase(context: Context): File? {
        return try {
            val backups = subfolder(context, "Backups").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val dbFile = context.getDatabasePath(DB_NAME)
            if (!dbFile.exists()) return null
            val dest = File(backups, "zeno-tv-$stamp.db")
            dbFile.copyTo(dest, overwrite = true)
            for (suffix in listOf("-wal", "-shm")) {
                val side = File(dbFile.path + suffix)
                if (side.exists()) side.copyTo(File(dest.path + suffix), overwrite = true)
            }
            dbFile.copyTo(File(backups, "zeno-tv-latest.db"), overwrite = true)
            Prefs.lastDbBackupMs = System.currentTimeMillis()
            writeLog(context, "backup", "Base sauvegardée : ${dest.name}")
            dest
        } catch (e: Exception) {
            // v1.0.4: a silent null hid "the backup never ran".
            Log.e(TAG, "backupDatabase failed", e)
            null
        }
    }

    /** Automatic backup on launch, at most once a day. */
    fun backupIfDue(context: Context) {
        if (System.currentTimeMillis() - Prefs.lastDbBackupMs >= BACKUP_INTERVAL_MS) {
            if (backupDatabase(context) == null) {
                Log.e(TAG, "backupIfDue: backup failed, will retry tomorrow")
            }
        }
    }

    /** Append one line to Logs/zeno-tv.log. Never throws. */
    fun writeLog(context: Context, tag: String, message: String) {        try {
            val logs = subfolder(context, "Logs").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val file = File(logs, "zeno-tv.log")
            // v1.0.5 (R-07): the log grew without bound — rotate:
            // keep the last 512 KB so a crash loop can never fill
            // the device's storage.
            if (file.exists() && file.length() > 512 * 1024L) {
                val bytes = file.readBytes()
                val keep = bytes.copyOfRange(
                    (bytes.size - 256 * 1024).coerceAtLeast(0), bytes.size
                )
                file.writeBytes(keep)
            }
            file.appendText("[$stamp] $tag: $message\n")
        } catch (e: Throwable) {
            // v1.0.5: never let the log itself throw (OOM-safe).
            try {
                Log.e(TAG, "writeLog failed", e)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * T-123 (Log Viewer data half): the tail of Logs/zeno-tv.log —
     * the last [maxChars] characters, never more. Read-only, never
     * throws, returns "" when there is no log. The viewer SCREEN
     * itself is a UI addition and needs a coach decision; this is
     * the data it will read.
     */
    fun readLogTail(context: Context, maxChars: Int = 64 * 1024): String {
        return try {
            val file = File(subfolder(context, "Logs"), "zeno-tv.log")
            if (!file.exists()) return ""
            val text = file.readText()
            if (text.length <= maxChars) text else text.takeLast(maxChars)
        } catch (_: Throwable) {
            ""
        }
    }
}
