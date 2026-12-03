package com.meetspace.core.data

import com.meetspace.core.model.User
import java.io.RandomAccessFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionStoragePolicyTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `session envelope accepts a bounded complete file`() {
        val bytes = ByteArray(32 * 1024) { (it % 256).toByte() }
        val file = folder.newFile()
        file.writeBytes(bytes)
        assertArrayEquals(bytes, file.inputStream().use(::readSessionEnvelope))
    }

    @Test fun `reject invalid envelope sizes before reading any of the file`() {
        val file = folder.newFile()
        for (size in listOf(29L, 32 * 1024L + 1)) {
            RandomAccessFile(file, "rw").use { it.setLength(size) }
            file.inputStream().use { input ->
                assertThrows(IllegalStateException::class.java) { readSessionEnvelope(input) }
                assertTrue(input.channel.position() == 0L)
            }
        }
    }

    @Test fun `credential diagnostics omit data without changing cookie serialization`() {
        val testValue = "synthetic-session-value"
        val user = User("fixture-user", "fixture-user@example.test")
        val credential = StoredCredential(testValue, 12345L)
        assertFalse(credential.toString().contains(testValue))
        assertFalse(LoginCredentials(testValue, user).toString().contains(testValue))
        assertFalse(GuestCredentials(testValue, user, "fixture-room").toString().contains(testValue))
        val serialized = wireJson.encodeToString(StoredCredential.serializer(), credential)
        assertTrue(wireJson.decodeFromString(StoredCredential.serializer(), serialized) == credential)
    }
}
