package com.jeerovan.comfer

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class LauncherNotePayloadReadTest {
    @Test fun aRestartReusesVerifiedBytesAndStillChecksAccessAndIntegrity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun uuid() = UUID.randomUUID().toString()
        val slot = "qa-restore-" + uuid()
        val scope = EnrollmentScope(uuid(), uuid(), uuid(), null)
        val data = ByteArray(4096) { (it % 251).toByte() }
        val box = JSONObject().put("payloadObject", uuid())
            .put("ciphertextSize", data.size.toString()).put("ciphertextSha256", EnrollmentCrypto.hex(data))
        var fetched = 0
        var checked = 0
        var allowed = true
        fun reader() = LauncherNotePayloads(context, slot, scope, { checked++; check(allowed) },
            { route, body ->
                assertEquals("objects/leases", route)
                JSONObject(body.toString()).put("purpose", "entity-payload")
                    .put("keyEpoch",1).put("partCount",1).put("partBytes", 5*1024*1024)
                    .put("ciphertextSize",box.getString("ciphertextSize"))
                    .put("ciphertextSha256",box.getString("ciphertextSha256"))
            }, { _, _, _ -> fetched++; data.copyOf() }, { _, _, _ -> error("unexpected upload") })
        try {
            assertArrayEquals(data, reader().read(box))
            assertEquals(1, fetched)
            val before = checked
            assertArrayEquals(data, reader().read(box))
            assertTrue(checked > before)
            assertEquals("A restarted reader fetched an unchanged object again", 1, fetched)
            allowed = false
            assertThrows(IllegalStateException::class.java) { reader().read(box) }
            allowed = true
            val cache = java.io.File(context.noBackupFilesDir, "$slot.note.payload.last-read")
            cache.writeBytes(data.reversedArray())
            assertArrayEquals(data, reader().read(box))
            assertEquals("Corrupt ciphertext must be fetched again", 2, fetched)
        } finally {
            context.noBackupFilesDir.listFiles().orEmpty().filter { it.name.startsWith(slot+".") }.forEach { it.delete() }
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); if (containsAlias(slot)) deleteEntry(slot) }
        }
    }
}
