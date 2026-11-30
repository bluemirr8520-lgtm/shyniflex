package io.mirr.shynigsy.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Only non-secret playback coordinates are persisted, encrypted and bound to an account and View. */
internal data class MultipartResume(val partId: Int, val positionMs: Long, val durationMs: Long,
    val savedAtMs: Long, val serverRevision: String, val ownerSessionId: String)

/** The identity is encrypted at rest; it is hydrated only for the current account's Home. */
internal data class MultipartResumeEntry(val libraryId: Int, val viewItemId: Int, val itemId: Int,
    val isSpoiler: Boolean, val resume: MultipartResume)

internal interface MultipartResumeRecords {
    fun read(key: String): String?
    fun write(key: String, value: String): Boolean
    fun remove(key: String): Boolean
    fun removePrefix(prefix: String): Boolean
    fun keys(prefix: String): List<String>
}

internal interface MultipartResumeCipher {
    fun seal(value: String, binding: String): String
    fun open(value: String, binding: String): String
}

/** The preference key is authenticated as additional data, so ciphertext cannot be moved across scopes. */
internal class MultipartResumeAesCipher(private val secret: () -> SecretKey) : MultipartResumeCipher {
    override fun seal(value: String, binding: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, secret())
            updateAAD(binding.toByteArray(Charsets.UTF_8))
        }
        return Base64.getEncoder().encodeToString(cipher.iv) + ":" +
            Base64.getEncoder().encodeToString(cipher.doFinal(value.toByteArray(Charsets.UTF_8)))
    }

    override fun open(value: String, binding: String): String {
        require(value.length in 1..4096)
        val fields = value.split(':', limit = 2)
        require(fields.size == 2)
        val iv = Base64.getDecoder().decode(fields[0])
        require(iv.size == 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, iv))
            updateAAD(binding.toByteArray(Charsets.UTF_8))
        }
        return String(cipher.doFinal(Base64.getDecoder().decode(fields[1])), Charsets.UTF_8)
    }
}

private class PreferenceMultipartResumeRecords(private val preferences: SharedPreferences) : MultipartResumeRecords {
    override fun read(key: String) = preferences.getString(key, null)
    override fun write(key: String, value: String) = preferences.edit().putString(key, value).commit()
    override fun remove(key: String) = preferences.edit().remove(key).commit()
    override fun removePrefix(prefix: String): Boolean {
        val editor = preferences.edit()
        preferences.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
        return editor.commit()
    }
    override fun keys(prefix: String): List<String> = preferences.all.keys.filter { it.startsWith(prefix) }
}

private object MultipartResumeKey {
    private const val ALIAS = "shyniflex_multipart_resume_v1"

    @Synchronized fun get(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
}

/** All store instances share one lock, including logout and asynchronous player writers. */
private object MultipartResumeAccessLock

/**
 * Device-local progress is used only for verified multipart movies. Server progress cannot safely
 * represent an intermediate part on older servers. Calls perform disk/Keystore IO: use an IO worker.
 */
internal class MultipartResumeStore internal constructor(
    private val records: MultipartResumeRecords,
    private val cipher: MultipartResumeCipher,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(
        PreferenceMultipartResumeRecords(context.applicationContext.getSharedPreferences("multipart_resume_v1", Context.MODE_PRIVATE)),
        MultipartResumeAesCipher(MultipartResumeKey::get),
    )

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun accountPrefix(server: String, token: String): String? {
        if (server.isBlank() || token.isBlank()) return null
        return "v1:${digest("${server.length}:$server${token.length}:$token")}:"
    }

    private fun identity(server: String, token: String, libraryId: Int, viewItemId: Int, itemId: Int,
        isSpoiler: Boolean): String? {
        if (libraryId <= 0 || viewItemId <= 0 || itemId <= 0) return null
        val prefix = accountPrefix(server, token) ?: return null
        return prefix + (if (isSpoiler) "private:" else "public:") +
            digest("$libraryId:$viewItemId:$itemId:${if (isSpoiler) 1 else 0}")
    }

    fun save(server: String, token: String, libraryId: Int, viewItemId: Int, itemId: Int,
        isSpoiler: Boolean, privateGranted: Boolean, partId: Int, positionMs: Long, durationMs: Long,
        serverRevision: String?, ownerSessionId: String?): Boolean = synchronized(MultipartResumeAccessLock) {
        if ((isSpoiler && !privateGranted) || partId <= 0 || positionMs < 0 || durationMs < 0 ||
            (durationMs > 0 && positionMs > durationMs) || serverRevision == null ||
            !serverRevision.matches(Regex("[0-9a-f]{64}")) || ownerSessionId.isNullOrBlank() ||
            ownerSessionId.length > 128 || ownerSessionId.any { it.code < 33 || it.code > 126 }) return@synchronized false
        val key = identity(server, token, libraryId, viewItemId, itemId, isSpoiler) ?: return@synchronized false
        runCatching {
            val timestamp = now().coerceAtLeast(1)
            val body = JSONObject().put("part", partId).put("position", positionMs)
                .put("duration", durationMs).put("savedAt", timestamp).put("revision", serverRevision)
                .put("owner", ownerSessionId).put("library", libraryId).put("view", viewItemId)
                .put("item", itemId).put("private", isSpoiler).toString()
            records.write(key, cipher.seal(body, key))
        }.getOrDefault(false)
    }

    fun load(server: String, token: String, libraryId: Int, viewItemId: Int, itemId: Int,
        isSpoiler: Boolean, privateGranted: Boolean): MultipartResume? = synchronized(MultipartResumeAccessLock) {
        if (isSpoiler && !privateGranted) return@synchronized null
        val key = identity(server, token, libraryId, viewItemId, itemId, isSpoiler) ?: return@synchronized null
        readEntry(key, server, token)?.takeIf { it.libraryId == libraryId && it.viewItemId == viewItemId &&
            it.itemId == itemId && it.isSpoiler == isSpoiler }?.resume
    }

    private fun readEntry(key: String, server: String, token: String): MultipartResumeEntry? = runCatching {
        val value = records.read(key) ?: return null
        val body = JSONObject(cipher.open(value, key))
        val library = body.getInt("library")
        val view = body.getInt("view")
        val item = body.getInt("item")
        val privateItem = body.getBoolean("private")
        val part = body.getInt("part")
        val position = body.getLong("position")
        val duration = body.getLong("duration")
        val savedAt = body.getLong("savedAt")
        val revision = body.getString("revision")
        val owner = body.getString("owner")
        require(key == identity(server, token, library, view, item, privateItem) && part > 0 && position >= 0 &&
            duration >= 0 && savedAt > 0 && (duration == 0L || position <= duration) &&
            revision.matches(Regex("[0-9a-f]{64}")) && owner.isNotBlank() && owner.length <= 128 &&
            owner.all { it.code in 33..126 })
        MultipartResumeEntry(library, view, item, privateItem,
            MultipartResume(part, position, duration, savedAt, revision, owner))
    }.getOrNull()

    /** Never open private ciphertext while the current private grant is locked. */
    fun list(server: String, token: String, privateGranted: Boolean): List<MultipartResumeEntry> =
        synchronized(MultipartResumeAccessLock) {
            val prefix = accountPrefix(server, token) ?: return@synchronized emptyList()
            runCatching {
                val allowed = records.keys(prefix + "public:") +
                    if (privateGranted) records.keys(prefix + "private:") else emptyList()
                // Bounded work without deleting a user's older resumable positions.
                allowed.take(256).mapNotNull { readEntry(it, server, token) }
                    .sortedByDescending { it.resume.savedAtMs }
            }.getOrDefault(emptyList())
        }

    fun clear(server: String, token: String, libraryId: Int, viewItemId: Int, itemId: Int,
        isSpoiler: Boolean): Boolean = synchronized(MultipartResumeAccessLock) {
        val key = identity(server, token, libraryId, viewItemId, itemId, isSpoiler) ?: return@synchronized false
        runCatching { records.remove(key) }.getOrDefault(false)
    }

    /** Cleanup after grant/session revocation must not erase another player's newer record. */
    fun clearIfOwned(server: String, token: String, libraryId: Int, viewItemId: Int, itemId: Int,
        isSpoiler: Boolean, ownerSessionId: String?): Boolean = synchronized(MultipartResumeAccessLock) {
        if (ownerSessionId.isNullOrBlank()) return@synchronized false
        val record = load(server, token, libraryId, viewItemId, itemId, isSpoiler, privateGranted = true)
            ?: return@synchronized true
        if (record.ownerSessionId != ownerSessionId) return@synchronized true
        clear(server, token, libraryId, viewItemId, itemId, isSpoiler)
    }

    fun clearAccount(server: String, token: String): Boolean = synchronized(MultipartResumeAccessLock) {
        val prefix = accountPrefix(server, token) ?: return@synchronized false
        runCatching { records.removePrefix(prefix) }.getOrDefault(false)
    }
}
