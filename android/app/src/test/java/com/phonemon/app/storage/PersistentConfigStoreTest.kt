package com.phonemon.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PersistentConfigStoreTest {
    @Test
    fun roundTripsSnapshotAtomicallyToDisk() {
        val dir = Files.createTempDirectory("phonemon-cfg-test").toFile()
        try {
            val file = File(dir, "phonemon_persistent_config.json")
            val store = PersistentConfigStore(file)
            assertNull(store.load())

            val expected = PersistentConfigStore.Snapshot(
                ingestBaseUrl = "https://mon.example.com/ingest/v1",
                deviceId = "alex-pixel",
                deviceLabel = "Alex Pixel 8a",
                wifiOnly = false,
                reportIntervalMinutes = 30,
                isPaired = true,
                pairedKeyFingerprint = "8f4c1a9b2e7d0315",
                pairedHardwareBacked = true,
                activeKeyAlias = "phonemon_device_signing_key_123",
                lastSeq = 42L,
                unlockPublicKeySpkiB64 = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtest",
                dbIntegritySeq = 17L,
                dbIntegrityDigest = "abcd1234",
                usedUnlockNonces = mapOf("nonce1" to 1_700_000_000_000L)
            )
            store.save(expected)
            val loaded = store.load()
            assertNotNull(loaded)
            assertEquals(expected, loaded)
        } finally {
            dir.deleteRecursively()
        }
    }
}
