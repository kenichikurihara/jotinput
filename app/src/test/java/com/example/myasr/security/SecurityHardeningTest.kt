package com.example.myasr.security

import android.app.Application
import android.content.Intent
import com.example.myasr.MainActivity
import com.example.myasr.context.kanakanji.domain.ConnectionMatrix
import com.example.myasr.context.kanakanji.domain.MmapDictionary
import com.example.myasr.context.provisioning.infrastructure.HttpsDownloadGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SecurityHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `HttpsDownloadGuard refuses cleartext HTTP URLs and HTTP downgrade redirects`() {
        try {
            HttpsDownloadGuard.openHttpsConnection("http://example.com/model.onnx")
            fail("Expected IOException for non-HTTPS initial URL")
        } catch (e: IOException) {
            assertTrue(e.message?.contains("non-HTTPS", ignoreCase = true) == true)
        }

        try {
            HttpsDownloadGuard.resolveAndValidateHttpsRedirect(
                currentUrl = "https://github.com/kenichikurihara/jotinput/releases/download/v0.1.0/app.apk",
                location = "http://insecure.example.com/app.apk"
            )
            fail("Expected IOException for HTTP redirect target")
        } catch (e: IOException) {
            assertTrue(e.message?.contains("non-HTTPS", ignoreCase = true) == true)
        }

        val relativeHttps = HttpsDownloadGuard.resolveAndValidateHttpsRedirect(
            currentUrl = "https://github.com/kenichikurihara/jotinput/releases/latest",
            location = "/kenichikurihara/jotinput/releases/tag/v0.1.0"
        )
        assertEquals("https://github.com/kenichikurihara/jotinput/releases/tag/v0.1.0", relativeHttps)
    }

    @Test
    fun `BoundedInputStream allows payloads within limit and fails fast when exceeded`() {
        val okBytes = ByteArray(128) { it.toByte() }
        HttpsDownloadGuard.BoundedInputStream(ByteArrayInputStream(okBytes), 128L, "test").use { stream ->
            val readAll = stream.readBytes()
            assertEquals(128, readAll.size)
        }

        // Exceed via bulk read(b, off, len)
        val tooLargeBytes = ByteArray(256) { 0x42 }
        try {
            HttpsDownloadGuard.BoundedInputStream(ByteArrayInputStream(tooLargeBytes), 100L, "bulk_blob").use { stream ->
                val buf = ByteArray(64)
                while (stream.read(buf, 0, buf.size) != -1) {
                    // draining
                }
            }
            fail("Expected IOException when exceeding byte limit via bulk read")
        } catch (e: IOException) {
            assertTrue(e.message?.contains("exceeded maximum allowed size") == true)
        }

        // Exceed via single-byte read()
        try {
            HttpsDownloadGuard.BoundedInputStream(ByteArrayInputStream(ByteArray(16)), 8L, "single_blob").use { stream ->
                while (stream.read() != -1) {
                    // draining
                }
            }
            fail("Expected IOException when exceeding byte limit via single-byte read")
        } catch (e: IOException) {
            assertTrue(e.message?.contains("exceeded maximum allowed size") == true)
        }
    }

    @Test
    fun `MmapDictionary rejects crafted headers with negative counts or out-of-bounds offsets`() {
        val dir = tempFolder.newFolder("mmap_bounds")
        val file = File(dir, "malicious.rdic")
        val buf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0, MmapDictionary.MAGIC_1)
        buf.putInt(4, MmapDictionary.MAGIC_2)
        buf.putShort(8, MmapDictionary.VERSION.toShort())
        // Claim 10,000 readings inside a 64-byte file
        buf.putInt(12, 10_000)
        buf.putInt(16, 1)
        buf.putInt(20, 64)
        buf.putInt(24, 64)
        buf.putInt(28, 64)
        buf.putInt(32, 0)
        file.writeBytes(buf.array())

        assertNull(MmapDictionary.loadFromFile(file))

        // Negative counts must also fail cleanly
        buf.putInt(12, -5)
        file.writeBytes(buf.array())
        assertNull(MmapDictionary.loadFromFile(file))
    }

    @Test
    fun `ConnectionMatrix rejects truncated payloads and oversized dimension headers`() {
        val dir = tempFolder.newFolder("conn_bounds")
        val truncated = File(dir, "truncated.bin")
        val buf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(ConnectionMatrix.MAGIC_HEADER)
        buf.putShort(2672.toShort()) // expects ~14MB, file has only 64 bytes
        truncated.writeBytes(buf.array())
        assertNull(ConnectionMatrix.loadFromBinaryFile(truncated))

        val oversized = File(dir, "oversized.bin")
        val buf2 = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        buf2.putInt(ConnectionMatrix.MAGIC_HEADER)
        buf2.putShort(9000.toShort()) // exceeds max supported dimension 8192
        oversized.writeBytes(buf2.array())
        assertNull(ConnectionMatrix.loadFromBinaryFile(oversized))
    }

    @Test
    fun `MainActivity install trigger validation accepts internal nonce and rejects forged external intents`() {
        val forgedNoNonce = Intent().apply {
            putExtra(MainActivity.EXTRA_TRIGGER_APP_UPDATE_INSTALL, true)
            putExtra(MainActivity.EXTRA_APP_UPDATE_CHANNEL, "remote_head")
        }
        assertFalse(MainActivity.isTrustedInstallTrigger(forgedNoNonce))

        val forgedWrongNonce = Intent().apply {
            putExtra(MainActivity.EXTRA_TRIGGER_APP_UPDATE_INSTALL, true)
            putExtra(MainActivity.EXTRA_INTERNAL_INSTALL_TOKEN, "0".repeat(64))
        }
        assertFalse(MainActivity.isTrustedInstallTrigger(forgedWrongNonce))

        val trusted = Intent()
        MainActivity.attachTrustedInstallTrigger(trusted, "release")
        assertTrue(MainActivity.isTrustedInstallTrigger(trusted))
        assertEquals("release", trusted.getStringExtra(MainActivity.EXTRA_APP_UPDATE_CHANNEL))
    }
}
