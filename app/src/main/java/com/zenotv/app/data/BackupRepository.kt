package com.zenotv.app.data

import android.content.Context
import android.util.Base64
import androidx.room.withTransaction
import com.zenotv.app.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * T-130 — user file backup: favourites + watch history + profiles
 * (the source definitions — not the imported catalog, which
 * re-imports from its sources) + settings, in one JSON file the
 * user can keep, copy and restore.
 *
 * - **Optional encryption**: with a passphrase the file is an
 *   AES-256-GCM envelope (PBKDF2-HMAC-SHA256, 100 000 iterations);
 *   without one it is plain JSON. The file name tells them apart
 *   (`.zenobak` = encrypted, `.json` = plain), but the content is
 *   detected, not the extension.
 * - **Verify-before-restore, all-or-nothing**: the whole file is
 *   parsed and validated FIRST (format version, every section,
 *   every row); only then does the restore run, inside ONE Room
 *   transaction (favourites + history replaced, profiles upserted
 *   — never deleted, per the "old lists are never deleted" rule).
 *   On any failure nothing is written. Before the transaction the
 *   current database is copied to Backups/ (the undo).
 * - The file itself is written through [SafeFileWriter] (T-097:
 *   pending → fsync → rename), so a crash mid-export never leaves
 *   a half-written backup.
 * - Settings travel as the raw preference map; the parental code
 *   travels as its salt:hash, never plaintext. A restore applies
 *   the settings only after the database transaction commits (the
 *   map is pre-validated, so the apply cannot fail).
 *
 * There is no UI for this yet (export / import / passphrase entry
 * need a screen) — this is the data half, ready for it.
 */
object BackupRepository {

    const val FORMAT_VERSION = 1
    private const val PBKDF2_ITERATIONS = 100_000
    private const val KEY_BITS = 256

    sealed class RestoreResult {
        object Ok : RestoreResult()
        data class Failed(val reason: String) : RestoreResult()
    }

    data class BackupMeta(
        val file: File,
        val encrypted: Boolean,
        val appVersion: String,
        val exportedAt: Long
    )

    // ------------------------------------------------------------------
    // Export
    // ------------------------------------------------------------------

    /** Build the backup file in Backups/. Returns null on failure. */
    suspend fun export(context: Context, passphrase: String?): File? =
        withContext(Dispatchers.IO) {
            try {
                val db = AppDatabase.get(context)
                val json = JSONObject().apply {
                    put("format", FORMAT_VERSION)
                    put("appVersion", appVersionName(context))
                    put("exportedAt", System.currentTimeMillis())
                    val profiles = JSONArray()
                    for (p in db.profileDao().all()) {
                        profiles.put(JSONObject().apply {
                            put("id", p.id)
                            put("name", p.name)
                            put("sourceType", p.sourceType)
                            put("sourceRef", p.sourceRef)
                            put("enabled", p.enabled)
                        })
                    }
                    put("profiles", profiles)
                    val favorites = JSONArray()
                    for (f in db.favoriteDao().all()) {
                        favorites.put(JSONObject().apply {
                            put("itemType", f.itemType)
                            put("itemId", f.itemId)
                            put("addedAt", f.addedAt)
                        })
                    }
                    put("favorites", favorites)
                    val history = JSONArray()
                    for (h in db.historyDao().history()) {
                        history.put(JSONObject().apply {
                            put("itemId", h.itemId)
                            put("title", h.title)
                            put("positionMs", h.positionMs)
                            put("durationMs", h.durationMs)
                            put("watchedAt", h.watchedAt)
                        })
                    }
                    put("history", history)
                    val settings = JSONObject()
                    for ((k, v) in Prefs.snapshotAll()) {
                        when (v) {
                            is Set<*> -> settings.put(
                                k, JSONArray(v.map { it.toString() })
                            )
                            null -> { /* skip nulls */ }
                            else -> settings.put(k, v)
                        }
                    }
                    put("settings", settings)
                }
                val bytes: ByteArray
                val name: String
                val stamp = SimpleDateFormat(
                    "yyyyMMdd-HHmmss", Locale.US
                ).format(Date())
                if (!passphrase.isNullOrBlank()) {
                    val (salt, iv, cipher) = encrypt(
                        json.toString().toByteArray(Charsets.UTF_8), passphrase
                    )
                    val envelope = JSONObject().apply {
                        put("encrypted", true)
                        put("format", FORMAT_VERSION)
                        put("appVersion", appVersionName(context))
                        put("exportedAt", System.currentTimeMillis())
                        put("salt", b64(salt))
                        put("iv", b64(iv))
                        put("data", b64(cipher))
                    }
                    bytes = envelope.toString().toByteArray(Charsets.UTF_8)
                    name = "zeno-tv-backup-$stamp.zenobak"
                } else {
                    bytes = json.toString().toByteArray(Charsets.UTF_8)
                    name = "zeno-tv-backup-$stamp.json"
                }
                val dir = DeviceStorage.subfolder(context, "Backups").apply { mkdirs() }
                val file = File(dir, name)
                if (SafeFileWriter.write(file, bytes)) file else null
            } catch (_: Throwable) {
                null
            }
        }

    // ------------------------------------------------------------------
    // Inspect / restore
    // ------------------------------------------------------------------

    /** Read the metadata of a backup file (no passphrase needed). */
    fun inspect(file: File): BackupMeta? {
        return try {
            if (!file.exists()) return null
            val root = JSONObject(file.readText())
            val encrypted = root.optBoolean("encrypted", false)
            val appVersion = root.optString("appVersion").ifBlank { "?" }
            val exportedAt = root.optLong("exportedAt", 0L)
            if (root.optInt("format", -1) != FORMAT_VERSION) return null
            BackupMeta(file, encrypted, appVersion, exportedAt)
        } catch (_: Throwable) {
            null
        }
    }

    /** Restore a backup file. Fully verified before anything is written. */
    suspend fun restore(
        context: Context, file: File, passphrase: String?
    ): RestoreResult = withContext(Dispatchers.IO) {
        try {
            val meta = inspect(file) ?: return@withContext RestoreResult.Failed(
                "Fichier de sauvegarde illisible"
            )
            val innerText: String = if (meta.encrypted) {
                if (passphrase.isNullOrBlank()) {
                    return@withContext RestoreResult.Failed(
                        "Sauvegarde chiffrée : mot de passe requis"
                    )
                }
                val root = JSONObject(file.readText())
                val plain = decrypt(
                    unb64(root.optString("salt")),
                    unb64(root.optString("iv")),
                    unb64(root.optString("data")),
                    passphrase
                ) ?: return@withContext RestoreResult.Failed(
                    "Mot de passe incorrect ou fichier corrompu"
                )
                String(plain, Charsets.UTF_8)
            } else {
                file.readText()
            }
            // ---- Verify everything BEFORE writing anything. ----
            val parsed = parseBackup(innerText)
                ?: return@withContext RestoreResult.Failed(
                    "Sauvegarde invalide : contenu incomplet ou corrompu"
                )
            // ---- Safety copy of the current database (the undo). ----
            val dbFile = context.getDatabasePath("zeno-tv.db")
            if (dbFile.exists() && DeviceStorage.backupDatabase(context) == null) {
                return@withContext RestoreResult.Failed(
                    "Sauvegarde actuelle impossible — restauration annulée"
                )
            }
            // ---- One transaction: all sections, or nothing. ----
            val db = AppDatabase.get(context)
            db.withTransaction {
                db.favoriteDao().clear()
                db.historyDao().clear()
                for (f in parsed.favorites) db.favoriteDao().insert(f)
                for (h in parsed.history) db.historyDao().upsert(h)
                for (p in parsed.profiles) db.profileDao().upsert(p)
            }
            // Settings: pre-validated above, applied after the commit.
            Prefs.restoreAll(parsed.settings)
            RestoreResult.Ok
        } catch (t: Throwable) {
            RestoreResult.Failed(t.message ?: "Erreur inconnue")
        }
    }

    // ------------------------------------------------------------------
    // Parsing (verification)
    // ------------------------------------------------------------------

    private data class ParsedBackup(
        val profiles: List<ProfileEntity>,
        val favorites: List<FavoriteEntity>,
        val history: List<WatchHistoryEntity>,
        val settings: Map<String, Any?>
    )

    /** Parse + validate a backup JSON. Null = invalid (nothing is written). */
    private fun parseBackup(text: String): ParsedBackup? {
        return try {
            val root = JSONObject(text)
            if (root.optInt("format", -1) != FORMAT_VERSION) return null
            val profiles = mutableListOf<ProfileEntity>()
            val profilesJson = root.optJSONArray("profiles") ?: return null
            for (i in 0 until profilesJson.length()) {
                val o = profilesJson.optJSONObject(i) ?: return null
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
                val name = o.optString("name").takeIf { it.isNotBlank() } ?: return null
                val sourceType = o.optString("sourceType")
                if (sourceType !in setOf("M3U_URL", "M3U8_URL", "M3U_FILE")) return null
                val sourceRef = o.optString("sourceRef")
                    .takeIf { it.isNotBlank() } ?: return null
                profiles += ProfileEntity(
                    id = id, name = name, sourceType = sourceType,
                    sourceRef = sourceRef, enabled = o.optBoolean("enabled", true)
                )
            }
            val favorites = mutableListOf<FavoriteEntity>()
            val favoritesJson = root.optJSONArray("favorites") ?: return null
            for (i in 0 until favoritesJson.length()) {
                val o = favoritesJson.optJSONObject(i) ?: return null
                val itemType = o.optString("itemType")
                if (itemType !in setOf("CHANNEL", "MOVIE", "SERIES")) return null
                val itemId = o.optString("itemId").takeIf { it.isNotBlank() } ?: return null
                favorites += FavoriteEntity(
                    itemType, itemId, o.optLong("addedAt", System.currentTimeMillis())
                )
            }
            val history = mutableListOf<WatchHistoryEntity>()
            val historyJson = root.optJSONArray("history") ?: return null
            for (i in 0 until historyJson.length()) {
                val o = historyJson.optJSONObject(i) ?: return null
                val itemId = o.optString("itemId").takeIf { it.isNotBlank() } ?: return null
                history += WatchHistoryEntity(
                    itemId = itemId,
                    title = o.optString("title"),
                    positionMs = o.optLong("positionMs", 0L),
                    durationMs = o.optLong("durationMs", 0L),
                    watchedAt = o.optLong("watchedAt", System.currentTimeMillis())
                )
            }
            val settings = mutableMapOf<String, Any?>()
            val settingsJson = root.optJSONObject("settings") ?: return null
            val keys = settingsJson.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = settingsJson.opt(k)
                when (v) {
                    is String, is Int, is Long, is Boolean -> settings[k] = v
                    is Double -> settings[k] = v
                    is JSONArray -> {
                        val set = mutableSetOf<String>()
                        for (j in 0 until v.length()) {
                            set += v.optString(j)
                        }
                        settings[k] = set
                    }
                    JSONObject.NULL -> { /* skip */ }
                    else -> return null
                }
            }
            ParsedBackup(profiles, favorites, history, settings)
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Crypto (AES-256-GCM + PBKDF2)
    // ------------------------------------------------------------------

    private fun b64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun unb64(text: String): ByteArray =
        Base64.decode(text, Base64.DEFAULT)

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_BITS)
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }

    /** Returns (salt, iv, ciphertext). */
    private fun encrypt(plain: ByteArray, passphrase: String): Triple<ByteArray, ByteArray, ByteArray> {
        val random = SecureRandom()
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt), GCMParameterSpec(128, iv))
        return Triple(salt, iv, cipher.doFinal(plain))
    }

    /** Null on a wrong passphrase or corrupt data. */
    private fun decrypt(
        salt: ByteArray, iv: ByteArray, cipherText: ByteArray, passphrase: String
    ): ByteArray? {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, deriveKey(passphrase, salt),
                GCMParameterSpec(128, iv)
            )
            cipher.doFinal(cipherText)
        } catch (_: Throwable) {
            null
        }
    }

    private fun appVersionName(context: Context): String {
        return try {
            context.packageManager
                .getPackageInfo(context.packageName, 0).versionName ?: "?"
        } catch (_: Throwable) {
            "?"
        }
    }
}
