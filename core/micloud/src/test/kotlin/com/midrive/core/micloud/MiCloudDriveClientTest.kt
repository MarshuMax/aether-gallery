package com.midrive.core.micloud

import com.midrive.core.micloud.auth.MiAuthClient
import com.midrive.core.micloud.drive.MiCloudDriveClient
import com.midrive.core.micloud.drive.MiKssDownloader
import com.midrive.core.micloud.model.CloudDeleteTarget
import com.midrive.core.micloud.model.CloudException
import com.midrive.core.micloud.model.CloudRecordType
import com.midrive.core.micloud.model.CloudUploadProgress
import com.midrive.core.micloud.model.MiAuthSession
import com.midrive.core.micloud.util.MiDriveNameRules
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLDecoder
import java.security.MessageDigest

class MiCloudDriveClientTest {

    private lateinit var iMiServer: MockWebServer
    private lateinit var accountServer: MockWebServer
    private lateinit var kssServer: MockWebServer
    private lateinit var authClient: MiAuthClient
    private lateinit var driveClient: MiCloudDriveClient
    private val updatedSessions = mutableListOf<MiAuthSession>()

    @Before
    fun setUp() {
        iMiServer = MockWebServer().apply { start() }
        accountServer = MockWebServer().apply { start() }
        kssServer = MockWebServer().apply { start() }
        updatedSessions.clear()

        val okHttp = OkHttpClient()
        val iMiUrl = iMiServer.url("/").toString().trimEnd('/')
        val accountUrl = accountServer.url("/").toString().trimEnd('/')

        authClient = MiAuthClient(
            httpClient = okHttp,
            iMiBaseUrl = iMiUrl,
            accountBaseUrl = accountUrl,
        )
        driveClient = MiCloudDriveClient(
            authClient = authClient,
            httpClient = okHttp,
            iMiBaseUrl = iMiUrl,
            onSessionUpdated = { updatedSessions.add(it) },
        )
        driveClient.updateSession(
            MiAuthSession(
                userId = "10086",
                serviceToken = "st_initial==",
                passToken = "pt_long_lived",
                deviceId = "wb_device_1",
                deviceFingerprint = "0123456789abcdef0123456789abcdef",
            ),
        )
    }

    @After
    fun tearDown() {
        iMiServer.shutdown()
        accountServer.shutdown()
        kssServer.shutdown()
    }

    @Test
    fun `getQuota parses Drive and GalleryImage usedDetail, e2eeStatus, and captures refreshed serviceToken`() = runTest {
        iMiServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Set-Cookie", "serviceToken=st_from_quota==; Path=/; Secure")
                .addHeader("Set-Cookie", "i.mi.com_slh=slh_quota; Path=/")
                .setBody(
                    """
                    {
                      "result": "ok",
                      "code": 0,
                      "data": {
                        "totalQuota": 214748364800,
                        "used": 53687091200,
                        "usedDetail": {
                          "Drive": {"size": 10737418240, "text": "云盘"},
                          "GalleryImage": {"size": 42949672960, "text": "云相册"}
                        },
                        "e2eeStatus": "open"
                      }
                    }
                    """.trimIndent(),
                ),
        )

        val quota = driveClient.getQuota()
        assertEquals(214748364800L, quota.totalBytes)
        assertEquals(53687091200L, quota.usedBytes)
        assertEquals(10737418240L, quota.driveUsedBytes)
        assertEquals(42949672960L, quota.galleryUsedBytes)
        assertTrue(quota.e2eeEnabled)

        assertEquals("st_from_quota==", driveClient.currentSession()!!.serviceToken)
        assertEquals("slh_quota", driveClient.currentSession()!!.slh)
        assertEquals(1, updatedSessions.size)
        assertEquals("st_from_quota==", updatedSessions.first().serviceToken)
    }

    @Test
    fun `listChildren handles numeric root parentId 0 and string IDs`() = runTest {
        iMiServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "result": "ok",
                      "code": 0,
                      "data": {
                        "hasMore": false,
                        "allCount": 2,
                        "records": [
                          {
                            "id": "900100200300400",
                            "parentId": 0,
                            "name": "PhotoVault",
                            "type": "folder",
                            "size": 0,
                            "createTime": 1700000001000,
                            "modifyTime": 1700000002000,
                            "revision": "rev_1"
                          },
                          {
                            "id": 900100200300401,
                            "parentId": "900100200300400",
                            "name": "IMG_001.jpg",
                            "type": "pic",
                            "size": 204800,
                            "sha1": "aabbccddeeff00112233445566778899aabbccdd",
                            "label": "jpg",
                            "createTime": 1700000003000,
                            "modifyTime": 1700000004000,
                            "localCreateTime": 1700000002500,
                            "localModifyTime": 1700000002600
                          }
                        ]
                      }
                    }
                    """.trimIndent(),
                ),
        )

        val page = driveClient.listChildren(parentId = "0", pageNo = 1, limit = 100, foldersOnly = false)
        assertEquals(2L, page.totalCount)
        assertFalse(page.hasMore)
        assertEquals(2, page.items.size)

        val folder = page.items[0]
        assertEquals("900100200300400", folder.id)
        assertEquals("0", folder.parentId)
        assertEquals(CloudRecordType.FOLDER, folder.type)
        assertTrue(folder.isFolder)

        val photo = page.items[1]
        assertEquals("900100200300401", photo.id)
        assertEquals("900100200300400", photo.parentId)
        assertEquals(CloudRecordType.PIC, photo.type)
        assertEquals("jpg", photo.extension)
        assertEquals("aabbccddeeff00112233445566778899aabbccdd", photo.sha1)
        assertEquals(1700000002500L, photo.localCreateTimeMs)

        val req = iMiServer.takeRequest()
        assertEquals("serviceToken=st_initial==; userId=10086", req.getHeader("Cookie"))
        assertTrue(req.path!!.startsWith("/drive/v2/user/folders/children?"))
        assertTrue(req.path!!.contains("parentId=0"))
    }

    @Test
    fun `createOrGetFolder and ensureFolderPath send serviceToken in Cookie and POST form`() = runTest {
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"id":"101","name":"PhotoVault","type":"folder","existed":true}}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"id":"202","name":"Camera","type":"folder","existed":false}}"""),
        )

        val leafId = driveClient.ensureFolderPath(listOf("PhotoVault", "Camera"))
        assertEquals("202", leafId)

        val req1 = iMiServer.takeRequest()
        assertEquals("/drive/v2/user/folders/create", req1.path)
        assertEquals("serviceToken=st_initial==; userId=10086", req1.getHeader("Cookie"))
        val form1 = parseFormBody(req1.body.readUtf8())
        assertEquals("0", form1["parentId"])
        assertEquals("PhotoVault", form1["name"])
        assertEquals("st_initial==", form1["serviceToken"])

        val req2 = iMiServer.takeRequest()
        val form2 = parseFormBody(req2.body.readUtf8())
        assertEquals("101", form2["parentId"])
        assertEquals("Camera", form2["name"])
        assertEquals("st_initial==", form2["serviceToken"])
    }

    @Test
    fun `uploadFile handles rapid upload when exists is true without touching KSS`() = runTest {
        val payload = "hello xiaomi drive rapid upload!".toByteArray(Charsets.UTF_8)
        val expectedSha1 = sha1Hex(payload)
        val expectedMd5 = md5Hex(payload)

        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"exists":true,"id":"777888999","uploadId":"u_rapid"}}"""),
        )

        val progressEvents = mutableListOf<CloudUploadProgress>()
        val result = driveClient.uploadFile(
            parentId = "202",
            fileName = "hello.txt",
            mimeType = "text/plain",
            sizeBytes = payload.size.toLong(),
            localCreateTimeMs = 1700000000000L,
            localModifyTimeMs = 1700000000000L,
            openStream = { ByteArrayInputStream(payload) },
            onProgress = { progressEvents.add(it) },
        )

        assertEquals("777888999", result.fileId)
        assertTrue(result.rapidUploaded)
        assertEquals(expectedSha1, result.sha1)
        assertEquals(payload.size.toLong(), result.sizeBytes)
        assertEquals(0, kssServer.requestCount)
        assertEquals(1, progressEvents.size)
        assertEquals(1f, progressEvents.last().fraction, 0.0001f)

        val createReq = iMiServer.takeRequest()
        assertEquals("/drive/v2/user/files/create", createReq.path)
        val form = parseFormBody(createReq.body.readUtf8())
        assertEquals("false", form["temp"])
        assertEquals("false", form["isClientUploadThumbnail"])
        assertEquals("st_initial==", form["serviceToken"])

        val dataJson = Json.parseToJsonElement(form["data"]!!).jsonObject
        assertEquals(expectedSha1, dataJson["sha1"]!!.jsonPrimitive.content)
        val kssJson = Json.parseToJsonElement(form["kss"]!!).jsonObject
        val block0 = kssJson["block_infos"]!!.jsonArray[0].jsonObject
        assertEquals(expectedSha1, block0["sha1"]!!.jsonPrimitive.content)
        assertEquals(expectedMd5, block0["md5"]!!.jsonPrimitive.content)
        assertEquals(payload.size, block0["size"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `uploadFile performs 4 MiB multi-block chunked upload with is_existed skip, CONTINUE_UPLOAD, double ampersand, and ordered commit`() = runTest {
        val blockSize = CloudStorageProvider.KSS_BLOCK_SIZE_BYTES
        val tailBytes = 16
        val data = ByteArray(blockSize + tailBytes) { idx -> (idx % 251).toByte() }
        val nodeBaseUrl = kssServer.url("/2/node01").toString().trimEnd('/')

        // 1. /drive/v2/user/files/create -> block 0 already existed, block 1 needs KSS upload
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "code": 0,
                  "data": {
                    "exists": false,
                    "uploadId": "up_multi_1",
                    "kss": {
                      "stat": "OK",
                      "file_meta": "FM+abc/123==",
                      "node_urls": ["$nodeBaseUrl"],
                      "block_metas": [
                        {"is_existed": 1, "commit_meta": "cm_block_0"},
                        {"is_existed": 0, "block_meta": "BM_block_1"}
                      ]
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        // 2a. KSS block 1 first attempt -> CONTINUE_UPLOAD at offset 8
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"stat":"CONTINUE_UPLOAD","upload_id":"kss_uid_99","next_pos":8,"left_bytes":8}"""),
        )
        // 2b. KSS block 1 second attempt -> BLOCK_COMPLETED
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"stat":"BLOCK_COMPLETED","commit_meta":"cm_block_1"}"""),
        )
        // 3. /drive/v2/user/files/commit
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"id":"file_committed_42"}}"""),
        )

        val progress = mutableListOf<CloudUploadProgress>()
        val result = driveClient.uploadFile(
            parentId = "202",
            fileName = "big_video.mp4",
            mimeType = "video/mp4",
            sizeBytes = data.size.toLong(),
            localCreateTimeMs = 1700000000000L,
            localModifyTimeMs = 1700000000000L,
            openStream = { ByteArrayInputStream(data) },
            onProgress = { progress.add(it) },
        )

        assertEquals("file_committed_42", result.fileId)
        assertFalse(result.rapidUploaded)
        assertEquals(data.size.toLong(), result.sizeBytes)
        assertTrue(progress.any { it.completedBlocks == 1 && it.totalBlocks == 2 })
        assertEquals(2, progress.last().completedBlocks)
        assertEquals(data.size.toLong(), progress.last().bytesUploaded)

        // Verify KSS requests: double '&&', NO Cookie, octet-stream, and upload_id on resume
        assertEquals(2, kssServer.requestCount)
        val kssReq1 = kssServer.takeRequest()
        assertTrue("KSS URL must contain double &&", kssReq1.path!!.contains("chunk_pos=0&&file_meta="))
        assertNull("KSS upload must NOT send i.mi.com Cookie", kssReq1.getHeader("Cookie"))
        assertEquals("application/octet-stream", kssReq1.getHeader("Content-Type"))
        assertArrayEquals(data.copyOfRange(blockSize, blockSize + tailBytes), kssReq1.body.readByteArray())

        val kssReq2 = kssServer.takeRequest()
        assertTrue(kssReq2.path!!.contains("chunk_pos=8&&file_meta="))
        assertTrue(kssReq2.path!!.contains("upload_id=kss_uid_99"))
        assertNull(kssReq2.getHeader("Cookie"))
        assertArrayEquals(data.copyOfRange(blockSize + 8, blockSize + tailBytes), kssReq2.body.readByteArray())

        // Verify commit sends commit_metas in strict block order
        iMiServer.takeRequest() // create
        val commitReq = iMiServer.takeRequest()
        assertEquals("/drive/v2/user/files/commit", commitReq.path)
        val commitForm = parseFormBody(commitReq.body.readUtf8())
        assertEquals("up_multi_1", commitForm["uploadId"])
        assertEquals("st_initial==", commitForm["serviceToken"])
        val metas = Json.parseToJsonElement(commitForm["commit_metas"]!!).jsonArray
        assertEquals(2, metas.size)
        assertEquals("cm_block_0", metas[0].jsonObject["commit_meta"]!!.jsonPrimitive.content)
        assertEquals("cm_block_1", metas[1].jsonObject["commit_meta"]!!.jsonPrimitive.content)
    }

    @Test
    fun `uploadFile rejects 0-byte and over-4GiB files and never retries 50005`() = runTest {
        try {
            driveClient.uploadBytes("0", "empty.jpg", "image/jpeg", ByteArray(0))
            fail("Expected InvalidParams for 0-byte file")
        } catch (e: CloudException.InvalidParams) {
            assertEquals(10008, e.code)
        }

        try {
            driveClient.uploadFile(
                parentId = "0",
                fileName = "huge.mov",
                mimeType = "video/quicktime",
                sizeBytes = CloudStorageProvider.MAX_SINGLE_FILE_BYTES + 1L,
                localCreateTimeMs = 0L,
                localModifyTimeMs = 0L,
                openStream = { ByteArrayInputStream(ByteArray(1)) },
            )
            fail("Expected FileTooLarge")
        } catch (_: CloudException.FileTooLarge) {
            // expected
        }

        // Verify code 50005 with retriable:true is NOT retried
        val nodeBaseUrl = kssServer.url("/2/node02").toString().trimEnd('/')
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"code":0,"data":{"exists":false,"uploadId":"u50005","kss":{"stat":"OK","file_meta":"FM","node_urls":["$nodeBaseUrl"],"block_metas":[{"is_existed":1,"commit_meta":"cm0"}]}}}""",
            ),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":50005,"retriable":true,"reason":"storage commit failed"}"""),
        )
        try {
            driveClient.uploadBytes("0", "test.bin", "application/octet-stream", byteArrayOf(1, 2, 3))
            fail("Expected StorageError 50005")
        } catch (e: CloudException.StorageError) {
            assertEquals(50005, e.code)
            assertEquals(2, iMiServer.requestCount) // create + single commit, NO retry
        }
    }

    @Test
    fun `2-step GET download and 3-step JSONP POST fallback both stream bytes accurately`() = runTest {
        val sampleBytes = "Sample JPEG/WebP Payload 1234567890".toByteArray(Charsets.UTF_8)
        val directDownloadUrl = kssServer.url("/2/f1/download_file?sig=direct").toString()

        // Fast 2-step GET
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "code": 0,
                  "data": {
                    "id": "f1",
                    "parentId": "202",
                    "name": "photo.jpg",
                    "type": "pic",
                    "size": ${sampleBytes.size},
                    "storage": {
                      "downloadUrl": "$directDownloadUrl",
                      "expireAt": 1900000000000
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(Buffer().write(sampleBytes)),
        )

        val tempFile = File.createTempFile("micloud_dl_", ".jpg")
        try {
            val progressList = mutableListOf<Pair<Long, Long>>()
            driveClient.downloadFile("f1", tempFile) { dl, total -> progressList.add(dl to total) }
            assertArrayEquals(sampleBytes, tempFile.readBytes())
            assertTrue(progressList.isNotEmpty())
            assertEquals(sampleBytes.size.toLong(), progressList.last().first)
            val dlReq = kssServer.takeRequest()
            assertEquals("GET", dlReq.method)
            assertNull("Storage download must NOT send Cookie", dlReq.getHeader("Cookie"))
        } finally {
            tempFile.delete()
        }

        // 3-step POST fallback
        val jsonpUrl = kssServer.url("/jsonp?cb=miCb").toString()
        val postStorageUrl = kssServer.url("/2/f2/download_file?sig=post").toString()

        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "code": 0,
                  "data": {
                    "downLoads": [
                      {"jsonpUrl": "$jsonpUrl", "expireAt": 1900000099999}
                    ]
                  }
                }
                """.trimIndent(),
            ),
        )
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""miCb({"url":"$postStorageUrl","meta":"META_SECRET_VALUE"});"""),
        )
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(Buffer().write(sampleBytes)),
        )

        val spec = driveClient.resolveDownloadSpec("f2", preferPostFallback = true)
        assertEquals(postStorageUrl, spec.url)
        assertEquals("META_SECRET_VALUE", spec.postFormMeta)
        assertTrue(spec.usesPostBody)
        assertEquals(1900000099999L, spec.expireAtMs)

        val downloader = MiKssDownloader(OkHttpClient())
        val downloadedBytes = downloader.downloadToBytes(spec)
        assertArrayEquals(sampleBytes, downloadedBytes)

        kssServer.takeRequest() // jsonpUrl
        val postReq = kssServer.takeRequest()
        assertEquals("POST", postReq.method)
        assertNull(postReq.getHeader("Cookie"))
        assertEquals("META_SECRET_VALUE", parseFormBody(postReq.body.readUtf8())["meta"])
    }

    @Test
    fun `moveToTrash chunks over 200 items, polls taskquery, and reports failedRecords with nested from id`() = runTest {
        val targets = (1..205).map { idx ->
            CloudDeleteTarget(id = "id_$idx", type = CloudRecordType.PIC)
        }

        // Batch 1 (200 items): task1 RUNNING -> SUCCESS with 1 nested failedRecord (id_5)
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"taskId":"task_1","interval":10,"expireTime":1900000000000}}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"status":"RUNNING"}}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(
                    """
                    {
                      "code": 0,
                      "data": {
                        "status": "SUCCESS",
                        "failedRecords": [
                          {"errCode": 50001, "errMessage": "server busy", "from": {"id": "id_5"}}
                        ]
                      }
                    }
                    """.trimIndent(),
                ),
        )

        // Batch 2 (5 items): task2 immediate SUCCESS with no failures
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"taskId":"task_2","interval":10,"expireTime":1900000000000}}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"status":"SUCCESS","failedRecords":[]}}"""),
        )

        val result = driveClient.moveToTrash(targets)
        assertFalse(result.allSucceeded)
        assertEquals(204, result.succeededIds.size)
        assertFalse("id_5" in result.succeededIds)
        assertEquals(1, result.failures.size)
        assertEquals("id_5", result.failures[0].recordId)
        assertEquals(50001, result.failures[0].errCode)

        // Verify batch sizes sent to filemanager
        val batch1Req = iMiServer.takeRequest()
        assertEquals("/drive/v2/user/records/filemanager", batch1Req.path)
        val batch1Form = parseFormBody(batch1Req.body.readUtf8())
        assertEquals("DELETE", batch1Form["operateType"])
        assertEquals(200, Json.parseToJsonElement(batch1Form["operateRecords"]!!).jsonArray.size)

        iMiServer.takeRequest() // taskquery 1 (RUNNING)
        iMiServer.takeRequest() // taskquery 1 (SUCCESS)

        val batch2Req = iMiServer.takeRequest()
        val batch2Form = parseFormBody(batch2Req.body.readUtf8())
        assertEquals(5, Json.parseToJsonElement(batch2Form["operateRecords"]!!).jsonArray.size)
    }

    @Test
    fun `trash list, restore, and purge follow spec endpoints and map 11002 to NotFound`() = runTest {
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "code": 0,
                  "data": {
                    "cursor": "cur_page_2",
                    "hasMore": true,
                    "list": [
                      {"id": "t_1", "name": "deleted.jpg", "size": 4096, "type": "pic", "label": "jpg", "modifyTime": 1700000009000}
                    ]
                  }
                }
                """.trimIndent(),
            ),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"code":0,"reason":"success"}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"code":0,"data":{"deleted":true}}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"code":11002,"reason":"not in trash"}"""),
        )

        val page = driveClient.listTrash(cursor = null)
        assertTrue(page.hasMore)
        assertEquals("cur_page_2", page.nextCursor)
        assertEquals(1, page.items.size)
        assertEquals("t_1", page.items[0].id)
        assertEquals(CloudRecordType.PIC, page.items[0].type)

        driveClient.restoreFromTrash("t_1")
        driveClient.purgeFromTrash("t_1")

        try {
            driveClient.purgeFromTrash("t_missing")
            fail("Expected NotFound")
        } catch (e: CloudException.NotFound) {
            assertEquals(11002, e.code)
        }

        assertEquals("/drive/user/trash?cursor=", iMiServer.takeRequest().path)
        val restoreReq = iMiServer.takeRequest()
        assertEquals("/drive/user/trash/t_1/restore", restoreReq.path)
        assertEquals("st_initial==", parseFormBody(restoreReq.body.readUtf8())["serviceToken"])
        val purgeReq = iMiServer.takeRequest()
        assertEquals("/drive/user/trash/t_1/purge", purgeReq.path)
    }

    @Test
    fun `automatic 401 recovery refreshes serviceToken via passToken and retries once`() = runTest {
        val loginUrl = accountServer.url("/pass/serviceLogin?callback=cb&sid=i.mi.com").toString()
        val stsUrl = iMiServer.url("/sts?sign=recovered").toString()

        // 1. Initial listChildren -> HTTP 401 with clearing Set-Cookie
        iMiServer.enqueue(
            MockResponse()
                .setResponseCode(401)
                .addHeader("Set-Cookie", "serviceToken=; Max-Age=0; Path=/")
                .setBody("""{"R":401,"S":"Err","D":"https://i.mi.com/login"}"""),
        )
        // 2. passToken recovery step 1: /api/user/login
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"loginUrl":"$loginUrl"}}"""),
        )
        // 3. passToken recovery step 2: accountServer -> code 0, securityStatus 0
        accountServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""&&&START&&&{"code":0,"securityStatus":0,"location":"$stsUrl","userId":10086}"""),
        )
        // 4. passToken recovery step 3: STS 302 -> new serviceToken
        iMiServer.enqueue(
            MockResponse().setResponseCode(302)
                .addHeader("Location", "https://i.mi.com/")
                .addHeader("Set-Cookie", "serviceToken=st_recovered_99==; Path=/; Secure")
                .addHeader("Set-Cookie", "userId=10086; Path=/"),
        )
        // 5. Retried listChildren succeeds!
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"records":[],"hasMore":false,"allCount":0}}"""),
        )

        val page = driveClient.listChildren("0")
        assertEquals(0L, page.totalCount)
        assertEquals("st_recovered_99==", driveClient.currentSession()!!.serviceToken)
        assertEquals(1, updatedSessions.size)
        assertEquals("st_recovered_99==", updatedSessions.first().serviceToken)

        // Verify the retried request carried the recovered token
        iMiServer.takeRequest() // 401
        iMiServer.takeRequest() // /api/user/login
        iMiServer.takeRequest() // /sts
        val retryReq = iMiServer.takeRequest()
        assertEquals("serviceToken=st_recovered_99==; userId=10086", retryReq.getHeader("Cookie"))
    }

    @Test
    fun `getFileDetail returns item and download spec and returns null on 11002`() = runTest {
        val dlUrl = kssServer.url("/2/f9/download_file").toString()
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "code": 0,
                  "data": {
                    "id": "f9",
                    "parentId": "0",
                    "name": "clip.mp4",
                    "type": "video",
                    "size": 102400,
                    "sha1": "0123456789abcdef0123456789abcdef01234567",
                    "label": "mp4",
                    "createTime": 1700000000000,
                    "modifyTime": 1700000001000,
                    "storage": {
                      "downloadUrl": "$dlUrl",
                      "expireAt": 1900000000000
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":11002,"reason":"resource not found"}"""),
        )

        val detail = driveClient.getFileDetail("f9")
        assertNotNull(detail)
        assertEquals("clip.mp4", detail!!.first.name)
        assertEquals(CloudRecordType.VIDEO, detail.first.type)
        assertEquals(dlUrl, detail.second.url)

        val missing = driveClient.getFileDetail("f_deleted")
        assertNull(missing)
    }

    @Test
    fun `rename maps 11005 to NameConflict and proactive 5-min keepAlive renews stale serviceToken`() = runTest {
        // Make session appear 6 minutes old so proactive keepAlive runs before rename
        driveClient.updateSession(
            driveClient.currentSession()!!.copy(
                serviceTokenIssuedAtMs = System.currentTimeMillis() - 6L * 60L * 1000L,
            ),
        )

        // 1. Proactive keepAlive response
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Set-Cookie", "serviceToken=st_keepalive_fresh==; Path=/; Secure")
                .setBody("""{"code":0}"""),
        )
        // 2. Rename returns 11005 conflict
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":11005,"reason":"duplicate name"}"""),
        )

        try {
            driveClient.rename("f9", "existing.mp4")
            fail("Expected NameConflict")
        } catch (e: CloudException.NameConflict) {
            assertEquals(11005, e.code)
        }

        assertEquals("st_keepalive_fresh==", driveClient.currentSession()!!.serviceToken)
        val keepAliveReq = iMiServer.takeRequest()
        assertEquals("/status/lite/setting?type=AutoRenewal&inactiveTime=10", keepAliveReq.path)
        val renameReq = iMiServer.takeRequest()
        assertEquals("/drive/v2/user/records/rename", renameReq.path)
        val renameForm = parseFormBody(renameReq.body.readUtf8())
        assertEquals("f9", renameForm["id"])
        assertEquals("existing.mp4", renameForm["newName"])
        assertEquals("st_keepalive_fresh==", renameForm["serviceToken"])
    }

    @Test
    fun `code -1 with misleading retriable true is NOT retried`() = runTest {
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":-1,"retriable":true,"description":"服务维护中"}"""),
        )

        try {
            driveClient.listChildren("0")
            fail("Expected ApiError(-1)")
        } catch (e: CloudException.ApiError) {
            assertEquals(-1, e.code)
            assertEquals(1, iMiServer.requestCount)
        }
    }

    @Test
    fun `MiDriveNameRules validates and sanitizes all spec section 6 rules`() {
        // Allowed names
        assertTrue(MiDriveNameRules.validateName("IMG_2026.jpg"))
        assertTrue(MiDriveNameRules.validateName(".hidden"))
        assertTrue(MiDriveNameRules.validateName("end."))
        assertTrue(MiDriveNameRules.validateName("CON"))
        assertTrue(MiDriveNameRules.validateName("a\u00A0b.png")) // NBSP allowed
        assertTrue(MiDriveNameRules.validateName("a".repeat(200)))
        assertTrue(MiDriveNameRules.validateName("中".repeat(126))) // 378 bytes <= 380

        // Disallowed names
        assertFalse(MiDriveNameRules.validateName(""))
        assertFalse(MiDriveNameRules.validateName("."))
        assertFalse(MiDriveNameRules.validateName(".."))
        assertFalse(MiDriveNameRules.validateName("..."))
        assertFalse(MiDriveNameRules.validateName(" leading.jpg"))
        assertFalse(MiDriveNameRules.validateName("trailing.jpg "))
        assertFalse(MiDriveNameRules.validateName("bad/name.jpg"))
        assertFalse(MiDriveNameRules.validateName("bad:name.jpg"))
        assertFalse(MiDriveNameRules.validateName("bad\tname.jpg"))
        assertFalse(MiDriveNameRules.validateName("bad\u0000name.jpg"))
        assertFalse(MiDriveNameRules.validateName("a".repeat(201)))
        assertFalse(MiDriveNameRules.validateName("中".repeat(128))) // 384 bytes > 380

        // Sanitization checks
        assertEquals("abcdef.jpg", MiDriveNameRules.sanitizeFileName("  ab/c\\d:e*f?.jpg  "))
        assertEquals("unnamed", MiDriveNameRules.sanitizeFileName("..."))
        assertEquals("unnamed", MiDriveNameRules.sanitizeFileName("///:::   "))

        val longAscii = "${"a".repeat(250)}.jpeg"
        val sanitizedAscii = MiDriveNameRules.sanitizeFileName(longAscii)
        assertTrue(MiDriveNameRules.validateName(sanitizedAscii))
        assertTrue(sanitizedAscii.endsWith(".jpeg"))
        assertTrue(sanitizedAscii.length <= 200)

        val longCjk = "${"照片".repeat(80)}.webp" // 480 + 5 bytes
        val sanitizedCjk = MiDriveNameRules.sanitizeFileName(longCjk)
        assertTrue(MiDriveNameRules.validateName(sanitizedCjk))
        assertTrue(sanitizedCjk.endsWith(".webp"))
        assertTrue(sanitizedCjk.toByteArray(Charsets.UTF_8).size <= 380)

        // Emoji surrogate-pair safety (4 UTF-8 bytes & 2 UTF-16 chars per emoji)
        val longEmoji = "${"📷".repeat(120)}.png"
        val sanitizedEmoji = MiDriveNameRules.sanitizeFileName(longEmoji)
        assertTrue(MiDriveNameRules.validateName(sanitizedEmoji))
        assertTrue(sanitizedEmoji.endsWith(".png"))
        assertTrue(sanitizedEmoji.toByteArray(Charsets.UTF_8).size <= 380)
        // Ensure no lone UTF-16 surrogates remain
        var i = 0
        while (i < sanitizedEmoji.length) {
            val ch = sanitizedEmoji[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue(i + 1 < sanitizedEmoji.length && Character.isLowSurrogate(sanitizedEmoji[i + 1]))
                i += 2
            } else {
                assertFalse(Character.isLowSurrogate(ch))
                i += 1
            }
        }
    }

    @Test
    fun `moveToTrash polls PENDING and WAITING, treats 11002 idempotently, and fails whole chunk on blank recordId or unknown status`() = runTest {
        // Case 1: PENDING -> WAITING -> SUCCESS with 11002 -> idempotent success
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"taskId":"task_p1","interval":10}}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"status":"PENDING"}}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"status":"WAITING"}}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(
                    """
                    {
                      "code": 0,
                      "data": {
                        "status": "SUCCESS",
                        "failedRecords": [
                          {"errCode": 11002, "errMessage": "not found", "from": {"id": "d_gone"}}
                        ]
                      }
                    }
                    """.trimIndent(),
                ),
        )

        val res1 = driveClient.moveToTrash(
            listOf(
                CloudDeleteTarget("d_ok", CloudRecordType.PIC),
                CloudDeleteTarget("d_gone", CloudRecordType.PIC),
            ),
        )
        assertTrue(res1.allSucceeded)
        assertEquals(listOf("d_ok", "d_gone"), res1.succeededIds)

        // Case 2: Blank recordId in failedRecords -> fail whole chunk instead of falsely succeeding
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"taskId":"task_p2","interval":10}}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(
                    """
                    {
                      "code": 0,
                      "data": {
                        "status": "PARTIAL_FAILED",
                        "failedRecords": [
                          {"errCode": 50001, "errMessage": "unknown item error"}
                        ]
                      }
                    }
                    """.trimIndent(),
                ),
        )
        val res2 = driveClient.moveToTrash(
            listOf(
                CloudDeleteTarget("d_a", CloudRecordType.PIC),
                CloudDeleteTarget("d_b", CloudRecordType.PIC),
            ),
        )
        assertTrue(res2.succeededIds.isEmpty())
        assertEquals(2, res2.failures.size)

        // Case 3: Unknown status ("CANCELLED") -> fail whole chunk
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"taskId":"task_p3","interval":10}}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"status":"CANCELLED"}}"""),
        )
        val res3 = driveClient.moveToTrash(listOf(CloudDeleteTarget("d_c", CloudRecordType.PIC)))
        assertTrue(res3.succeededIds.isEmpty())
        assertEquals(1, res3.failures.size)
    }

    @Test
    fun `getFileDetail returns null for deleted or 0-byte Drive records and strips Cookie on cross-host 3xx redirect`() = runTest {
        // Deleted flag -> null
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "code": 0,
                  "data": {
                    "id": "f_del",
                    "name": "gone.jpg",
                    "type": "pic",
                    "size": 1024,
                    "status": "deleted",
                    "sha1": "0123456789abcdef0123456789abcdef01234567"
                  }
                }
                """.trimIndent(),
            ),
        )
        assertNull(driveClient.getFileDetail("f_del"))

        // 0-byte record -> throws StorageError (fail closed)
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "code": 0,
                  "data": {
                    "id": "f_zero",
                    "name": "zero.jpg",
                    "type": "pic",
                    "size": 0,
                    "sha1": "da39a3ee5e6b4b0d3255bfef95601890afd80709"
                  }
                }
                """.trimIndent(),
            ),
        )
        try {
            driveClient.getFileDetail("f_zero")
            fail("Expected StorageError for 0-byte Drive record")
        } catch (_: CloudException.StorageError) {
            // expected fail-closed
        }

        // Cross-host 302 redirect from iMiServer to kssServer MUST strip Cookie
        val externalUrl = kssServer.url("/redirected/detail").toString()
        val dlUrl = kssServer.url("/blob/f_redir").toString()
        iMiServer.enqueue(
            MockResponse().setResponseCode(302)
                .addHeader("Location", externalUrl),
        )
        kssServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "code": 0,
                  "data": {
                    "id": "f_redir",
                    "name": "ok.jpg",
                    "type": "pic",
                    "size": 2048,
                    "sha1": "0123456789abcdef0123456789abcdef01234567",
                    "storage": { "downloadUrl": "$dlUrl" }
                  }
                }
                """.trimIndent(),
            ),
        )
        val redirDetail = driveClient.getFileDetail("f_redir")
        assertTrue(redirDetail != null)
        val externalReq = kssServer.takeRequest()
        assertNull("Cross-host 302 redirect must strip Cookie header", externalReq.getHeader("Cookie"))
    }

    @Test
    fun `uploadFile rejects precomputedSha1 and sizeBytes mismatch before any HTTP request`() = runTest {
        val payload = "drive original media bytes".toByteArray(Charsets.UTF_8)
        val wrongSha1 = "1".repeat(40)

        try {
            driveClient.uploadFile(
                parentId = "202",
                fileName = "IMG_DRIVE_MISMATCH.jpg",
                mimeType = "image/jpeg",
                sizeBytes = payload.size.toLong(),
                localCreateTimeMs = 1700000000000L,
                localModifyTimeMs = 1700000000000L,
                openStream = { ByteArrayInputStream(payload) },
                precomputedSha1 = wrongSha1,
            )
            fail("Expected StorageError on Drive precomputedSha1 mismatch")
        } catch (_: CloudException.StorageError) {
            // expected
        }
        assertEquals("No HTTP request may fire on SHA-1 mismatch", 0, iMiServer.requestCount)
        assertEquals(0, kssServer.requestCount)

        try {
            driveClient.uploadFile(
                parentId = "202",
                fileName = "IMG_DRIVE_SIZE_DRIFT.jpg",
                mimeType = "image/jpeg",
                sizeBytes = payload.size.toLong() + 50L,
                localCreateTimeMs = 1700000000000L,
                localModifyTimeMs = 1700000000000L,
                openStream = { ByteArrayInputStream(payload) },
                precomputedSha1 = sha1Hex(payload),
            )
            fail("Expected StorageError on Drive sizeBytes mismatch")
        } catch (_: CloudException.StorageError) {
            // expected
        }
        assertEquals("No HTTP request may fire on size mismatch", 0, iMiServer.requestCount)
        assertEquals(0, kssServer.requestCount)
    }

    @Test
    fun `uploadFile rapid dedup rejects deleted or trashed Drive records`() = runTest {
        val payload = "drive rapid dedup deleted guard".toByteArray(Charsets.UTF_8)
        val expectedSha1 = sha1Hex(payload)

        // Case 1: deleted = true
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"exists":true,"id":"777888111","deleted":true,"sha1":"$expectedSha1"}}"""),
        )
        try {
            driveClient.uploadFile(
                parentId = "202",
                fileName = "deleted_rapid.jpg",
                mimeType = "image/jpeg",
                sizeBytes = payload.size.toLong(),
                localCreateTimeMs = 1700000000000L,
                localModifyTimeMs = 1700000000000L,
                openStream = { ByteArrayInputStream(payload) },
                precomputedSha1 = expectedSha1,
            )
            fail("Expected StorageError when Drive rapid-dedup returns deleted=true")
        } catch (_: CloudException.StorageError) {
            // expected
        }

        // Case 2: status = "trashed"
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"exists":true,"id":"777888222","status":"trashed","sha1":"$expectedSha1"}}"""),
        )
        try {
            driveClient.uploadFile(
                parentId = "202",
                fileName = "trashed_rapid.jpg",
                mimeType = "image/jpeg",
                sizeBytes = payload.size.toLong(),
                localCreateTimeMs = 1700000000000L,
                localModifyTimeMs = 1700000000000L,
                openStream = { ByteArrayInputStream(payload) },
                precomputedSha1 = expectedSha1,
            )
            fail("Expected StorageError when Drive rapid-dedup returns status=trashed")
        } catch (_: CloudException.StorageError) {
            // expected
        }

        // Case 3: status = "deleted"
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"exists":true,"id":"777888333","status":"deleted","sha1":"$expectedSha1"}}"""),
        )
        try {
            driveClient.uploadFile(
                parentId = "202",
                fileName = "status_deleted_rapid.jpg",
                mimeType = "image/jpeg",
                sizeBytes = payload.size.toLong(),
                localCreateTimeMs = 1700000000000L,
                localModifyTimeMs = 1700000000000L,
                openStream = { ByteArrayInputStream(payload) },
                precomputedSha1 = expectedSha1,
            )
            fail("Expected StorageError when Drive rapid-dedup returns status=deleted")
        } catch (_: CloudException.StorageError) {
            // expected
        }
    }

    @Test
    fun `executeWithRetry never retries post-send connection reset on non-idempotent requests`() = runTest {
        var attempts = 0
        try {
            com.midrive.core.micloud.internal.executeWithRetry(maxAttempts = 3, isIdempotent = false) {
                attempts++
                throw CloudException.NetworkError(
                    "Software caused connection abort (os error 103)",
                    java.net.SocketException("Software caused connection abort"),
                )
            }
            fail("Expected NetworkError without retry")
        } catch (_: CloudException.NetworkError) {
            assertEquals("Non-idempotent POST must NOT retry post-send socket abort", 1, attempts)
        }
    }

    private fun sha1Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun parseFormBody(body: String): Map<String, String> =
        body.split('&')
            .filter { it.isNotEmpty() }
            .associate { pair ->
                val idx = pair.indexOf('=')
                if (idx < 0) {
                    URLDecoder.decode(pair, "UTF-8") to ""
                } else {
                    URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                        URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                }
            }
}
