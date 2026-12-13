package com.midrive.core.micloud

import com.midrive.core.micloud.drive.MiKssDownloader
import com.midrive.core.micloud.model.CloudDownloadSpec
import com.midrive.core.micloud.model.CloudItem
import com.midrive.core.micloud.model.CloudRecordType
import com.midrive.core.micloud.model.CloudUploadResult
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ReleaseVerificationTest {
    private val downloader = MiKssDownloader()
    private val abcSha1 = "a9993e364706816aba3e25717850c26c9cd0d89d"

    private val receipt = CloudUploadResult("123", false, abcSha1, 3L)
    private val detail = CloudItem("123", "1", "photo.jpg", CloudRecordType.PIC, 3L, null, "jpg", 0L, 0L)

    @Test
    fun freshAndRapidUploadsRequireExactReadbackEvenWhenFingerprintsAgree() = runTest {
        MockWebServer().use { server ->
            val spec = CloudDownloadSpec(server.url("/original").toString())
            for (rapid in listOf(false, true)) {
                val result = receipt.copy(rapidUploaded = rapid)
                server.enqueue(MockResponse().setBody("abd"))
                assertFalse(downloader.verifyUpload(result, 3, abcSha1) { detail.copy(sha1 = abcSha1) to spec })
                server.enqueue(MockResponse().setChunkedBody("abc", 1))
                assertTrue(downloader.verifyUpload(result, 3, abcSha1.uppercase()) {
                    assertEquals("123", it)
                    detail to spec
                })
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun conflictingOrIncompleteReceiptCannotChangeLocalFingerprint() = runTest {
        for (bad in listOf(receipt.copy(fileId = ""), receipt.copy(sizeBytes = 4),
            receipt.copy(sha1 = ""), receipt.copy(sha1 = "a".repeat(40)))) {
            assertFalse(downloader.verifyUpload(bad, 3, abcSha1) { error("invalid receipt") })
        }
    }

    @Test
    fun changedOrMissingObjectIsNotABackup() = runTest {
        val spec = CloudDownloadSpec("invalid")
        assertFalse(downloader.verifyUpload(receipt, 3, abcSha1) { null })
        for (bad in listOf(detail.copy(id = "124"), detail.copy(sizeBytes = 0), detail.copy(sizeBytes = 4),
            detail.copy(sha1 = "a".repeat(40)), detail.copy(type = CloudRecordType.FOLDER))) {
            assertFalse(downloader.verifyUpload(receipt, 3, abcSha1) { bad to spec })
        }
    }

    @Test
    fun fullResponseUsesPostMetadataAndNeverRequestsRange() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setChunkedBody("abc", 1))
            val spec = CloudDownloadSpec(server.url("/cdn").toString(), "signed")
            assertTrue(downloader.verifyOriginal(spec, 3L, abcSha1.uppercase()))
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("meta=signed", request.body.readUtf8())
            assertNull(request.getHeader("Range"))
            assertNull(request.getHeader("Cookie"))
        }
    }

    @Test
    fun wrongBytesTruncationExcessPartialAndExpiredResponsesFailClosed() = runTest {
        MockWebServer().use { server ->
            val spec = CloudDownloadSpec(server.url("/cdn").toString())
            for (response in listOf(
                MockResponse().setBody("abd"),
                MockResponse().setChunkedBody("ab", 1),
                MockResponse().setChunkedBody("abcd", 1),
                MockResponse().setBody("abc").setResponseCode(206),
                MockResponse().setBody("abc").setHeader("Content-Range", "bytes 0-2/4"),
                MockResponse().setBody("abc").setResponseCode(403),
            )) {
                server.enqueue(response)
                assertFalse(downloader.verifyOriginal(spec, 3L, abcSha1))
            }
        }
    }

    @Test
    fun cancellationAndInvalidFingerprintDoNotFetch() = runTest {
        MockWebServer().use { server ->
            val spec = CloudDownloadSpec(server.url("/cdn").toString())
            assertFalse(downloader.verifyOriginal(spec, 3L, abcSha1) { true })
            assertFalse(downloader.verifyOriginal(spec, 3L, "g".repeat(40)))
            assertFalse(downloader.verifyOriginal(spec, 0L, abcSha1))
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun downloadSecretsAreNotPrintable() {
        val spec = CloudDownloadSpec("https://example.invalid/?secret", "sensitive")
        assertEquals("CloudDownloadSpec(<redacted>)", spec.toString())
    }
}
