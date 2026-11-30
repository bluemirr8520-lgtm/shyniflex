package io.mirr.shynigsy.data

import org.junit.Assert.*
import org.junit.Test
import javax.crypto.spec.SecretKeySpec

class MultipartResumeStoreTest {
    private class MemoryRecords : MultipartResumeRecords {
        val values = linkedMapOf<String, String>()
        val reads = mutableListOf<String>()
        override fun read(key: String): String? { reads += key; return values[key] }
        override fun write(key: String, value: String): Boolean { values[key] = value; return true }
        override fun remove(key: String): Boolean { values.remove(key); return true }
        override fun removePrefix(prefix: String): Boolean {
            values.keys.filter { it.startsWith(prefix) }.toList().forEach(values::remove)
            return true
        }
        override fun keys(prefix: String) = values.keys.filter { it.startsWith(prefix) }
    }

    private val records = MemoryRecords()
    private val cipher = MultipartResumeAesCipher { SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES") }
    private val store = MultipartResumeStore(records, cipher) { 123456L }
    private val server = "https://fixture.example"
    private val token = "fixture-private-session-token"
    private val revision = "a".repeat(64)
    private val owner = "fixture-session"

    @Test fun savesEncryptedCoordinatesForTheExactAccountAndView() {
        assertTrue(store.save(server, token, 1, 2, 3, false, false, 4, 500, 1000, revision, owner))
        assertEquals(MultipartResume(4, 500, 1000, 123456, revision, owner), store.load(server, token, 1, 2, 3, false, false))
        assertNull(store.load(server, "another-token", 1, 2, 3, false, false))
        assertNull(store.load("https://other.example", token, 1, 2, 3, false, false))
        assertNull(store.load(server, token, 1, 9, 3, false, false))
        assertNull(store.load(server, token, 1, 2, 9, false, false))
        assertNull(store.load(server, token, 1, 2, 3, true, true))
        val key = records.values.keys.single()
        val stored = records.values.values.single()
        assertFalse(key.contains(token) || key.contains(server))
        assertFalse(stored.contains(token) || stored.contains(server) || stored.contains("position"))
    }

    @Test fun privateProgressCannotBeReadOrWrittenWithoutAnActiveGrant() {
        assertFalse(store.save(server, token, 1, 2, 3, true, false, 4, 500, 1000, revision, owner))
        assertTrue(store.save(server, token, 1, 2, 3, true, true, 4, 500, 1000, revision, owner))
        assertNull(store.load(server, token, 1, 2, 3, true, false))
        assertEquals(4, store.load(server, token, 1, 2, 3, true, true)?.partId)
    }

    @Test fun authenticatedCiphertextCannotBeMovedToAnotherItem() {
        assertTrue(store.save(server, token, 1, 2, 3, false, false, 4, 500, 1000, revision, owner))
        assertTrue(store.save(server, token, 1, 2, 8, false, false, 9, 600, 1000, revision, owner))
        val keys = records.values.keys.toList()
        records.values[keys[1]] = records.values.getValue(keys[0])
        assertNull(store.load(server, token, 1, 2, 8, false, false))
    }

    @Test fun invalidPositionsAndStorageFailuresNeverFallBackToPlaintext() {
        assertFalse(store.save(server, token, 1, 2, 3, false, false, 0, 500, 1000, revision, owner))
        assertFalse(store.save(server, token, 1, 2, 3, false, false, 4, 1001, 1000, revision, owner))
        assertFalse(store.save(server, token, 0, 2, 3, false, false, 4, 500, 1000, revision, owner))
        assertFalse(store.save(server, token, 1, 2, 3, false, false, 4, 500, 1000, null, owner))
        assertFalse(store.save(server, token, 1, 2, 3, false, false, 4, 500, 1000, "invalid", owner))
        assertFalse(store.save(server, token, 1, 2, 3, false, false, 4, 500, 1000, revision, null))
        val broken = MultipartResumeStore(records, object : MultipartResumeCipher {
            override fun seal(value: String, binding: String): String = error("unavailable")
            override fun open(value: String, binding: String): String = error("unavailable")
        })
        assertFalse(broken.save(server, token, 1, 2, 3, false, false, 4, 500, 1000, revision, owner))
        assertTrue(records.values.isEmpty())
    }

    @Test fun logoutClearsOnlyTheCurrentAccount() {
        assertTrue(store.save(server, token, 1, 2, 3, false, false, 4, 500, 1000, revision, owner))
        assertTrue(store.save(server, token, 1, 2, 5, true, true, 6, 0, 1000, revision, owner))
        assertTrue(store.save(server, "other", 1, 2, 3, false, false, 7, 500, 1000, revision, owner))
        assertTrue(store.clearAccount(server, token))
        assertNull(store.load(server, token, 1, 2, 3, false, false))
        assertNull(store.load(server, token, 1, 2, 5, true, true))
        assertEquals(7, store.load(server, "other", 1, 2, 3, false, false)?.partId)
    }

    @Test fun revokedOlderPlayerCannotEraseNewerPlayersPosition() {
        assertTrue(store.save(server, token, 1, 2, 3, false, false, 4, 500, 1000, revision, owner))
        assertTrue(store.save(server, token, 1, 2, 3, false, false, 4, 700, 1000, revision, "new-session"))
        assertTrue(store.clearIfOwned(server, token, 1, 2, 3, false, owner))
        assertEquals(700L, store.load(server, token, 1, 2, 3, false, false)?.positionMs)
        assertTrue(store.clearIfOwned(server, token, 1, 2, 3, false, "new-session"))
        assertNull(store.load(server, token, 1, 2, 3, false, false))
    }

    @Test fun homeListStaysAccountScopedAndDoesNotOpenPrivateRecordsWhileLocked() {
        assertTrue(store.save(server, token, 1, 2, 3, false, false, 4, 500, 1000, revision, owner))
        assertTrue(store.save(server, token, 1, 2, 5, true, true, 6, 0, 1000, revision, owner))
        assertTrue(store.save(server, "another-token", 1, 2, 7, false, false, 8, 500, 1000, revision, owner))
        records.reads.clear()
        val locked = store.list(server, token, privateGranted = false)
        assertEquals(listOf(3), locked.map { it.itemId })
        assertTrue("Private ciphertext must not be read while locked", records.reads.none { ":private:" in it })
        val unlocked = store.list(server, token, privateGranted = true)
        assertEquals(setOf(3, 5), unlocked.map { it.itemId }.toSet())
        assertEquals(listOf(7), store.list(server, "another-token", privateGranted = false).map { it.itemId })
        assertTrue(records.values.values.none { it.contains("library") || it.contains("private") })
    }
}
