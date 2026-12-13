package com.midrive.core.micloud

import com.midrive.core.micloud.auth.MiAuthClient
import com.midrive.core.micloud.drive.MiCloudDriveClient
import com.midrive.core.micloud.gallery.MiCloudGalleryClient
import com.midrive.core.micloud.model.CloudDeleteTarget
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.core.micloud.model.CloudException
import com.midrive.core.micloud.model.CloudRecordType
import com.midrive.core.micloud.model.CloudUploadProgress
import com.midrive.core.micloud.model.MiAuthSession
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.security.MessageDigest

class MiCloudGalleryClientTest {

    private lateinit var iMiServer: MockWebServer
    private lateinit var accountServer: MockWebServer
    private lateinit var kssServer: MockWebServer
    private lateinit var authClient: MiAuthClient
    private lateinit var galleryClient: MiCloudGalleryClient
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
        galleryClient = MiCloudGalleryClient(
            authClient = authClient,
            httpClient = okHttp,
            iMiBaseUrl = iMiUrl,
            listGapMs = 0L,
            onSessionUpdated = { updatedSessions.add(it) },
        )
        driveClient = MiCloudDriveClient(
            authClient = authClient,
            httpClient = okHttp,
            iMiBaseUrl = iMiUrl,
            onSessionUpdated = { updatedSessions.add(it) },
        )

        val initialSession = MiAuthSession(
            userId = "10086",
            serviceToken = "st_initial==",
            passToken = "pt_long_lived",
            deviceId = "wb_device_1",
            deviceFingerprint = "0123456789abcdef0123456789abcdef",
        )
        galleryClient.updateSession(initialSession)
        driveClient.updateSession(initialSession)
    }

    @After
    fun tearDown() {
        iMiServer.shutdown()
        accountServer.shutdown()
        kssServer.shutdown()
    }

    @Test
    fun `galleryPrepare runs once per session and listChildren foldersOnly parses Camera album 1`() = runTest {
        assertEquals(CloudEngineMode.XIAOMI_GALLERY, galleryClient.engineMode)

        enqueuePrepareResponses(e2eeStatus = "close")
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "result": "ok",
                  "code": 0,
                  "data": {
                    "isLastPage": false,
                    "albums": [
                      {"id": "1", "name": "", "dateModified": 1700000001000},
                      {"albumId": 2048, "albumName": "Screenshots", "createTime": 1700000002000}
                    ]
                  }
                }
                """.trimIndent(),
            ),
        )
        // Second listChildren call should NOT re-run getEncInfo or prepare
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "result": "ok",
                  "code": 0,
                  "data": {
                    "isLastPage": true,
                    "albums": [
                      {"id": "3099", "name": ""}
                    ]
                  }
                }
                """.trimIndent(),
            ),
        )

        val page1 = galleryClient.listChildren(
            parentId = CloudStorageProvider.ROOT_FOLDER_ID,
            pageNo = 1,
            limit = 50,
            foldersOnly = true,
        )
        assertTrue(page1.hasMore)
        assertEquals(2, page1.items.size)

        val cameraAlbum = page1.items[0]
        assertEquals("1", cameraAlbum.id)
        assertEquals("Camera", cameraAlbum.name)
        assertEquals(CloudRecordType.FOLDER, cameraAlbum.type)
        assertEquals(CloudStorageProvider.ROOT_FOLDER_ID, cameraAlbum.parentId)
        assertEquals(0L, cameraAlbum.sizeBytes)
        assertNull(cameraAlbum.sha1)

        val screenshotsAlbum = page1.items[1]
        assertEquals("2048", screenshotsAlbum.id)
        assertEquals("Screenshots", screenshotsAlbum.name)
        assertEquals(CloudRecordType.FOLDER, screenshotsAlbum.type)

        val page2 = galleryClient.listChildren(
            parentId = CloudStorageProvider.ROOT_FOLDER_ID,
            pageNo = 2,
            limit = 50,
            foldersOnly = true,
        )
        assertFalse(page2.hasMore)
        assertEquals(1, page2.items.size)
        assertEquals("Album_3099", page2.items[0].name)

        // Verify exact request sequence: getEncInfo -> prepare -> album/list(0) -> album/list(1)
        assertEquals(4, iMiServer.requestCount)

        val encReq = iMiServer.takeRequest()
        assertTrue(encReq.path!!.startsWith("/mic/keybag/v1/getEncInfo?"))
        assertTrue(encReq.path!!.contains("hsid=2"))
        assertTrue(encReq.path!!.contains("appId=micloud"))
        assertEquals("serviceToken=st_initial==; userId=10086", encReq.getHeader("Cookie"))

        val prepReq = iMiServer.takeRequest()
        assertEquals("POST", prepReq.method)
        assertEquals("/gallery/user/lite/index/prepare", prepReq.path)
        assertEquals("serviceToken=st_initial==; userId=10086", prepReq.getHeader("Cookie"))
        assertEquals("st_initial==", parseFormBody(prepReq.body.readUtf8())["serviceToken"])

        val listReq1 = iMiServer.takeRequest()
        assertTrue(listReq1.path!!.startsWith("/gallery/user/album/list?"))
        assertTrue(listReq1.path!!.contains("pageNum=0"))
        assertTrue(listReq1.path!!.contains("pageSize=50"))
        assertTrue(listReq1.path!!.contains("isShared=false"))
        assertTrue(listReq1.path!!.contains("numOfThumbnails=1"))

        val listReq2 = iMiServer.takeRequest()
        assertTrue(listReq2.path!!.startsWith("/gallery/user/album/list?"))
        assertTrue(listReq2.path!!.contains("pageNum=1"))
    }

    @Test
    fun `listChildren galleries parses media metadata, thumbnail priority, 0-based pageNum, and albumId`() = runTest {
        val iMiUrl = iMiServer.url("/").toString().trimEnd('/')
        enqueuePrepareResponses()
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "result": "ok",
                  "code": 0,
                  "data": {
                    "isLastPage": true,
                    "galleries": [
                      {
                        "id": 99001,
                        "type": "image",
                        "fileName": "IMG_20261201.jpg",
                        "albumId": "2048",
                        "size": 245760,
                        "sha1": "AABBCCDDEEFF00112233445566778899AABBCCDD",
                        "dateTaken": 1701432000000,
                        "sortTime": 1701432001000,
                        "createTime": 1701432005000,
                        "dateModified": 1701432006000,
                        "mimeType": "image/jpeg",
                        "thumbnailInfo": {
                          "url": "https://cdn.example.com/thumb/99001.jpg",
                          "data": "/9j/4AAQSkZJRgABAQAAAQABAAD"
                        }
                      },
                      {
                        "id": "99002",
                        "type": "video",
                        "title": "clip_sunset",
                        "groupId": "2048",
                        "size": 10485760,
                        "sha1": "0123456789abcdef0123456789abcdef01234567",
                        "dateTaken": 1701433000000,
                        "thumbnailInfo": {
                          "data": "/9j/4AAQSkZJRgABAQAAAQABAAD"
                        },
                        "bigThumbnailInfo": {
                          "data": "/gallery/thumb/99002.jpg"
                        }
                      }
                    ]
                  }
                }
                """.trimIndent(),
            ),
        )

        val page = galleryClient.listChildren(
            parentId = "2048",
            pageNo = 2,
            limit = 150, // must clamp to 100
            foldersOnly = false,
        )

        assertFalse(page.hasMore)
        assertEquals(2, page.items.size)

        val photo = page.items[0]
        assertEquals("99001", photo.id)
        assertEquals("2048", photo.parentId)
        assertEquals("IMG_20261201.jpg", photo.name)
        assertEquals(CloudRecordType.PIC, photo.type)
        assertEquals(245760L, photo.sizeBytes)
        assertEquals("aabbccddeeff00112233445566778899aabbccdd", photo.sha1)
        assertEquals(1701432005000L, photo.createTimeMs)
        assertEquals(1701432006000L, photo.modifyTimeMs)
        assertEquals(1701432000000L, photo.localCreateTimeMs)
        assertEquals("image/jpeg", photo.mimeType)
        assertEquals("https://cdn.example.com/thumb/99001.jpg", photo.thumbnailUrl)

        val video = page.items[1]
        assertEquals("99002", video.id)
        assertEquals("clip_sunset.mp4", video.name)
        assertEquals(CloudRecordType.VIDEO, video.type)
        assertEquals("video/mp4", video.mimeType)
        assertEquals("$iMiUrl/gallery/thumb/99002.jpg", video.thumbnailUrl)

        iMiServer.takeRequest() // getEncInfo
        iMiServer.takeRequest() // prepare
        val listReq = iMiServer.takeRequest()
        assertTrue(listReq.path!!.startsWith("/gallery/user/galleries?"))
        assertTrue(listReq.path!!.contains("pageNum=1"))
        assertTrue(listReq.path!!.contains("pageSize=100"))
        assertTrue(listReq.path!!.contains("isShared=false"))
        assertTrue(listReq.path!!.contains("albumId=2048"))
    }

    @Test
    fun `listChildren retries HTTP 503 and API 50002 rate limits and recovers`() = runTest {
        // Best-effort getEncInfo 404 must not break prepare
        iMiServer.enqueue(MockResponse().setResponseCode(404).setBody("Not Found"))
        iMiServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"result":"ok","code":0}"""))

        // Attempt 0: HTTP 503
        iMiServer.enqueue(MockResponse().setResponseCode(503).setBody("Service Unavailable"))
        // Attempt 1: API code 50002
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"error","code":50002,"description":"rate limited"}"""),
        )
        // Attempt 2: Success
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "result": "ok",
                  "code": 0,
                  "data": {
                    "isLastPage": true,
                    "galleries": [
                      {"id": "g_ok", "type": "image", "fileName": "ok.jpg", "size": 512, "dateTaken": 1700000000000}
                    ]
                  }
                }
                """.trimIndent(),
            ),
        )

        val page = galleryClient.listChildren(
            parentId = CloudStorageProvider.ROOT_FOLDER_ID,
            pageNo = 1,
            limit = 20,
            foldersOnly = false,
        )

        assertEquals(1, page.items.size)
        assertEquals("g_ok", page.items[0].id)
        assertEquals("1", page.items[0].parentId)
        assertFalse(galleryClient.e2eeEnabled)
        assertEquals(5, iMiServer.requestCount)
    }

    @Test
    fun `uploadFile rapid dedup when fileExists is true skips KSS upload and commit`() = runTest {
        val payload = "hello xiaomi cloud gallery rapid dedup!".toByteArray(Charsets.UTF_8)
        val expectedSha1 = sha1Hex(payload)
        val expectedMd5 = md5Hex(payload)

        enqueuePrepareResponses()
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "result": "ok",
                  "code": 0,
                  "data": {
                    "fileExists": true,
                    "content": {
                      "id": "gal_rapid_777"
                    }
                  }
                }
                """.trimIndent(),
            ),
        )

        val progress = mutableListOf<CloudUploadProgress>()
        val result = galleryClient.uploadFile(
            parentId = CloudStorageProvider.ROOT_FOLDER_ID,
            fileName = "IMG_RAPID.jpg",
            mimeType = "image/jpeg",
            sizeBytes = payload.size.toLong(),
            localCreateTimeMs = 1700000001000L,
            localModifyTimeMs = 1700000002000L,
            openStream = { ByteArrayInputStream(payload) },
            onProgress = { progress.add(it) },
        )

        assertEquals("gal_rapid_777", result.fileId)
        assertTrue(result.rapidUploaded)
        assertEquals(expectedSha1, result.sha1)
        assertEquals(payload.size.toLong(), result.sizeBytes)
        assertEquals(0, kssServer.requestCount)
        assertEquals(1, progress.size)
        assertEquals(1f, progress.last().fraction, 0.0001f)

        iMiServer.takeRequest() // getEncInfo
        iMiServer.takeRequest() // prepare
        val fullReq = iMiServer.takeRequest()
        assertEquals("POST", fullReq.method)
        assertEquals("/gallery/user/full", fullReq.path)
        val form = parseFormBody(fullReq.body.readUtf8())
        assertEquals("true", form["withThumbnail"])
        assertEquals("st_initial==", form["serviceToken"])

        val dataObj = Json.parseToJsonElement(form["data"]!!).jsonObject
        val contentObj = dataObj["content"]!!.jsonObject
        assertEquals("image", contentObj["type"]!!.jsonPrimitive.content)
        assertEquals("1", contentObj["groupId"]!!.jsonPrimitive.content)
        assertEquals("image/jpeg", contentObj["mimeType"]!!.jsonPrimitive.content)
        assertEquals("IMG_RAPID.jpg", contentObj["fileName"]!!.jsonPrimitive.content)
        assertEquals("IMG_RAPID", contentObj["title"]!!.jsonPrimitive.content)
        assertEquals(expectedSha1, contentObj["sha1"]!!.jsonPrimitive.content)
        assertEquals(payload.size.toLong(), contentObj["size"]!!.jsonPrimitive.content.toLong())
        assertEquals(1700000001000L, contentObj["dateTaken"]!!.jsonPrimitive.content.toLong())
        assertEquals(1700000002000L, contentObj["dateModified"]!!.jsonPrimitive.content.toLong())

        val block0 = dataObj["block_infos"]!!.jsonArray[0].jsonObject
        assertEquals(expectedSha1, block0["sha1"]!!.jsonPrimitive.content)
        assertEquals(expectedMd5, block0["md5"]!!.jsonPrimitive.content)
        assertEquals(payload.size, block0["size"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `uploadFile performs full 3-step KSS plaintext upload with block skip and storage commit`() = runTest {
        val blockSize = CloudStorageProvider.KSS_BLOCK_SIZE_BYTES
        val tailBytes = 24
        val data = ByteArray(blockSize + tailBytes) { idx -> ((idx * 7) % 251).toByte() }
        val nodeBaseUrl = kssServer.url("/gallery/kss01").toString().trimEnd('/')

        enqueuePrepareResponses()
        // Step 1: POST /gallery/user/full
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "result": "ok",
                  "code": 0,
                  "data": {
                    "fileExists": false,
                    "content": {
                      "id": "gal_full_99"
                    },
                    "kss": {
                      "stat": "OK",
                      "file_meta": "GFM+xyz/99==",
                      "node_urls": ["$nodeBaseUrl"],
                      "block_metas": [
                        {"is_existed": true, "commit_meta": "gcm_block_0"},
                        {"is_existed": false, "block_meta": "GBM_block_1"}
                      ]
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        // Step 2: KSS upload for block 1
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"stat":"BLOCK_COMPLETED","commit_meta":"gcm_block_1"}"""),
        )
        // Step 3: POST /gallery/user/full/gal_full_99/storage
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"ok","code":0,"data":{"id":"gal_full_99"}}"""),
        )

        val progress = mutableListOf<CloudUploadProgress>()
        val result = galleryClient.uploadFile(
            parentId = "2048",
            fileName = "holiday_clip.mp4",
            mimeType = "video/mp4",
            sizeBytes = data.size.toLong(),
            localCreateTimeMs = 1700001000000L,
            localModifyTimeMs = 1700001005000L,
            openStream = { ByteArrayInputStream(data) },
            onProgress = { progress.add(it) },
        )

        assertEquals("gal_full_99", result.fileId)
        assertFalse(result.rapidUploaded)
        assertEquals(data.size.toLong(), result.sizeBytes)
        assertEquals(2, progress.last().completedBlocks)
        assertEquals(data.size.toLong(), progress.last().bytesUploaded)

        // Verify KSS node received ONLY block 1 with no Cookie
        assertEquals(1, kssServer.requestCount)
        val kssReq = kssServer.takeRequest()
        assertTrue(kssReq.path!!.contains("/upload_block_chunk?chunk_pos=0&&file_meta="))
        assertTrue(kssReq.path!!.contains("&block_meta=GBM_block_1"))
        assertNull("KSS node must NOT receive i.mi.com Cookie", kssReq.getHeader("Cookie"))
        assertArrayEquals(data.copyOfRange(blockSize, blockSize + tailBytes), kssReq.body.readByteArray())

        // Verify Step 1 & Step 3 requests
        iMiServer.takeRequest() // getEncInfo
        iMiServer.takeRequest() // prepare
        val step1Req = iMiServer.takeRequest()
        assertEquals("/gallery/user/full", step1Req.path)
        val step1Form = parseFormBody(step1Req.body.readUtf8())
        assertEquals("true", step1Form["withThumbnail"])
        val step1Content = Json.parseToJsonElement(step1Form["data"]!!).jsonObject["content"]!!.jsonObject
        assertEquals("video", step1Content["type"]!!.jsonPrimitive.content)
        assertEquals("2048", step1Content["groupId"]!!.jsonPrimitive.content)

        val step3Req = iMiServer.takeRequest()
        assertEquals("POST", step3Req.method)
        assertEquals("/gallery/user/full/gal_full_99/storage", step3Req.path)
        val step3Form = parseFormBody(step3Req.body.readUtf8())
        assertEquals("st_initial==", step3Form["serviceToken"])
        val mergedKss = Json.parseToJsonElement(step3Form["data"]!!).jsonObject["kss"]!!.jsonObject
        assertEquals("GFM+xyz/99==", mergedKss["file_meta"]!!.jsonPrimitive.content)
        val commitMetas = mergedKss["commit_metas"]!!.jsonArray
        assertEquals(2, commitMetas.size)
        assertEquals("gcm_block_0", commitMetas[0].jsonObject["commit_meta"]!!.jsonPrimitive.content)
        assertEquals("gcm_block_1", commitMetas[1].jsonObject["commit_meta"]!!.jsonPrimitive.content)
    }

    @Test
    fun `resolveDownloadSpec and downloadBytes unwrap JSONP and POST meta without leaking cookies`() = runTest {
        val sampleBytes = "Gallery Photo Original Binary Bytes!".toByteArray(Charsets.UTF_8)
        val storageJsonpUrl = kssServer.url("/gallery/storage_jsonp?sig=abc").toString()
        val kssDownloadUrl = kssServer.url("/gallery/download_blob?sig=xyz").toString()

        // Step 1: GET /gallery/storage
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"ok","code":0,"data":{"url":"$storageJsonpUrl"}}"""),
        )
        // Step 2: GET JSONP storage url
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""cb({"url":"$kssDownloadUrl","meta":"GALLERY_META_SECRET"});"""),
        )
        // Step 3: POST meta to kssDownloadUrl
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(Buffer().write(sampleBytes)),
        )

        val downloaded = galleryClient.downloadBytes("gal_dl_42")
        assertArrayEquals(sampleBytes, downloaded)

        val step1Req = iMiServer.takeRequest()
        assertTrue(step1Req.path!!.startsWith("/gallery/storage?"))
        assertTrue(step1Req.path!!.contains("id=gal_dl_42"))
        assertTrue(step1Req.path!!.contains("callBack=cb"))
        assertEquals("serviceToken=st_initial==; userId=10086", step1Req.getHeader("Cookie"))

        val jsonpReq = kssServer.takeRequest()
        assertEquals("GET", jsonpReq.method)
        assertNull("External storage JSONP URL must NOT receive i.mi.com Cookie", jsonpReq.getHeader("Cookie"))

        val blobReq = kssServer.takeRequest()
        assertEquals("POST", blobReq.method)
        assertNull("Storage CDN download must NOT receive i.mi.com Cookie", blobReq.getHeader("Cookie"))
        assertEquals("GALLERY_META_SECRET", parseFormBody(blobReq.body.readUtf8())["meta"])
    }

    @Test
    fun `moveToTrash posts gallery info delete per target, treats 11002 idempotently, and collects genuine failures`() = runTest {
        iMiServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"result":"ok","code":0}"""))
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"error","code":11002,"reason":"item missing"}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"error","code":50001,"reason":"server busy"}"""),
        )

        val result = galleryClient.moveToTrash(
            listOf(
                CloudDeleteTarget(id = "gal_1", type = CloudRecordType.PIC),
                CloudDeleteTarget(id = "gal_already_gone", type = CloudRecordType.PIC),
                CloudDeleteTarget(id = "gal_2", type = CloudRecordType.VIDEO),
            ),
        )

        assertFalse(result.allSucceeded)
        assertEquals(listOf("gal_1", "gal_already_gone"), result.succeededIds)
        assertEquals(1, result.failures.size)
        assertEquals("gal_2", result.failures[0].recordId)
        assertEquals(50001, result.failures[0].errCode)

        val req1 = iMiServer.takeRequest()
        assertEquals("POST", req1.method)
        assertEquals("/gallery/info/delete", req1.path)
        assertEquals("serviceToken=st_initial==; userId=10086", req1.getHeader("Cookie"))
        val form1 = parseFormBody(req1.body.readUtf8())
        assertEquals("gal_1", form1["id"])
        assertEquals("st_initial==", form1["serviceToken"])

        val req2 = iMiServer.takeRequest()
        assertEquals("/gallery/info/delete", req2.path)
        assertEquals("gal_already_gone", parseFormBody(req2.body.readUtf8())["id"])

        val req3 = iMiServer.takeRequest()
        assertEquals("/gallery/info/delete", req3.path)
        val form3 = parseFormBody(req3.body.readUtf8())
        assertEquals("gal_2", form3["id"])
        assertEquals("st_initial==", form3["serviceToken"])
    }

    @Test
    fun `downloadThumbnailUrl never leaks Cookie to third-party CDN even on 401 or 403`() = runTest {
        val cdnThumbUrl = kssServer.url("/signed/expired_thumb.jpg?exp=1").toString()
        kssServer.enqueue(MockResponse().setResponseCode(403).setBody("Forbidden"))

        try {
            galleryClient.downloadThumbnailUrl(cdnThumbUrl)
            fail("Expected ApiError(403) from expired external CDN URL")
        } catch (e: CloudException.ApiError) {
            assertEquals(403, e.code)
        }

        // Must have attempted ONLY 1 unauthenticated request — NEVER retry with i.mi.com Cookie!
        assertEquals(1, kssServer.requestCount)
        val req = kssServer.takeRequest()
        assertNull("Third-party CDN 403 must NEVER leak i.mi.com Cookie", req.getHeader("Cookie"))
    }

    @Test
    fun `getFileDetail probes real remote size via HEAD Content-Length`() = runTest {
        val storageJsonpUrl = kssServer.url("/gallery/verify_jsonp?id=gal_verify_1").toString()
        val kssDownloadUrl = kssServer.url("/gallery/verify_blob?sig=ok").toString()

        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"ok","code":0,"data":{"url":"$storageJsonpUrl"}}"""),
        )
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""cb({"url":"$kssDownloadUrl"});"""),
        )
        // HEAD response returns real Content-Length
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Length", "3145728"),
        )

        val detail = galleryClient.getFileDetail("gal_verify_1")
        assertTrue(detail != null)
        assertEquals("gal_verify_1", detail!!.first.id)
        assertEquals(3_145_728L, detail.first.sizeBytes)

        kssServer.takeRequest() // JSONP
        val headReq = kssServer.takeRequest()
        assertEquals("HEAD", headReq.method)
        assertNull("CDN HEAD probe must NOT leak Cookie", headReq.getHeader("Cookie"))
    }

    @Test
    fun `downloadThumbnailUrl authenticates with 401 refresh retry on iMi host and omits Cookie on external CDN for both Gallery and Drive clients`() = runTest {
        val thumbBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x11, 0x22)
        val iMiThumbUrl = iMiServer.url("/gallery/thumb/img_1.jpg").toString()
        val cdnThumbUrl = kssServer.url("/signed/thumb_1.jpg?exp=999").toString()
        val loginUrl = accountServer.url("/pass/serviceLogin?callback=cb&sid=i.mi.com").toString()
        val stsUrl = iMiServer.url("/sts?sign=thumb_recovered").toString()

        // --- Gallery client: iMi thumb triggers 401 -> passToken recovery -> retry 200 ---
        iMiServer.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"loginUrl":"$loginUrl"}}"""),
        )
        accountServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""&&&START&&&{"code":0,"securityStatus":0,"location":"$stsUrl","userId":10086}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(302)
                .addHeader("Location", "https://i.mi.com/")
                .addHeader("Set-Cookie", "serviceToken=st_thumb_fresh==; Path=/; Secure")
                .addHeader("Set-Cookie", "userId=10086; Path=/"),
        )
        iMiServer.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(thumbBytes)))

        val galleryIMiBytes = galleryClient.downloadThumbnailUrl(iMiThumbUrl)
        assertArrayEquals(thumbBytes, galleryIMiBytes)
        assertEquals("st_thumb_fresh==", galleryClient.currentSession()!!.serviceToken)

        val gFirstReq = iMiServer.takeRequest()
        assertEquals("serviceToken=st_initial==; userId=10086", gFirstReq.getHeader("Cookie"))
        iMiServer.takeRequest() // /api/user/login
        iMiServer.takeRequest() // /sts
        val gRetryReq = iMiServer.takeRequest()
        assertEquals("serviceToken=st_thumb_fresh==; userId=10086", gRetryReq.getHeader("Cookie"))

        // --- Gallery client: external CDN thumb sends NO Cookie ---
        kssServer.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(thumbBytes)))
        val galleryCdnBytes = galleryClient.downloadThumbnailUrl(cdnThumbUrl)
        assertArrayEquals(thumbBytes, galleryCdnBytes)
        val gCdnReq = kssServer.takeRequest()
        assertNull("Gallery CDN thumbnail must NOT leak i.mi.com Cookie", gCdnReq.getHeader("Cookie"))

        // --- Drive client: engineMode + authenticated iMi thumb with 401 recovery + plain CDN GET ---
        assertEquals(CloudEngineMode.XIAOMI_DRIVE, driveClient.engineMode)
        iMiServer.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"loginUrl":"$loginUrl"}}"""),
        )
        accountServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""&&&START&&&{"code":0,"securityStatus":0,"location":"$stsUrl","userId":10086}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(302)
                .addHeader("Location", "https://i.mi.com/")
                .addHeader("Set-Cookie", "serviceToken=st_drive_thumb==; Path=/; Secure")
                .addHeader("Set-Cookie", "userId=10086; Path=/"),
        )
        iMiServer.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(thumbBytes)))

        val driveIMiBytes = driveClient.downloadThumbnailUrl(iMiThumbUrl)
        assertArrayEquals(thumbBytes, driveIMiBytes)
        assertEquals("st_drive_thumb==", driveClient.currentSession()!!.serviceToken)

        iMiServer.takeRequest() // 401
        iMiServer.takeRequest() // /api/user/login
        iMiServer.takeRequest() // /sts
        val dRetryReq = iMiServer.takeRequest()
        assertEquals("serviceToken=st_drive_thumb==; userId=10086", dRetryReq.getHeader("Cookie"))

        kssServer.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(thumbBytes)))
        val driveCdnBytes = driveClient.downloadThumbnailUrl(cdnThumbUrl)
        assertArrayEquals(thumbBytes, driveCdnBytes)
        val dCdnReq = kssServer.takeRequest()
        assertNull("Drive CDN thumbnail must NOT leak i.mi.com Cookie", dCdnReq.getHeader("Cookie"))
    }

    @Test
    fun `ensureFolderPath maps Camera to 1, creates missing album, getQuota inherits E2EE flag, and unsupported ops throw cleanly`() = runTest {
        // Camera maps straight to system album "1" without network calls
        assertEquals("1", galleryClient.ensureFolderPath(listOf("PhotoVault", "Camera")))
        assertEquals("1", galleryClient.createOrGetFolder("0", "相机"))
        assertEquals("1", galleryClient.ensureFolderPath(emptyList()))
        assertEquals(0, iMiServer.requestCount)

        // Creating a new flat album checks existing list then POST /gallery/album/full
        enqueuePrepareResponses(e2eeStatus = "open")
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"ok","code":0,"data":{"isLastPage":true,"albums":[{"id":"1","name":""}]}}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"ok","code":0,"data":{"content":{"id":"album_travel_88"}}}"""),
        )

        val createdId = galleryClient.ensureFolderPath(listOf("PhotoVault", "Travel"))
        assertEquals("album_travel_88", createdId)
        assertTrue(galleryClient.e2eeEnabled)

        // getQuota inherits E2EE flag detected during getEncInfo even if /status/alldetail omits e2eeStatus
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Set-Cookie", "serviceToken=st_quota_renewed==; Path=/; Secure")
                .setBody(
                    """
                    {
                      "result": "ok",
                      "code": 0,
                      "data": {
                        "totalQuota": 53687091200,
                        "used": 10737418240,
                        "usedDetail": {
                          "Drive": {"size": 2147483648},
                          "GalleryImage": {"size": 8589934592}
                        }
                      }
                    }
                    """.trimIndent(),
                ),
        )
        val quota = galleryClient.getQuota()
        assertEquals(53687091200L, quota.totalBytes)
        assertEquals(8589934592L, quota.galleryUsedBytes)
        assertTrue(quota.e2eeEnabled)
        assertEquals("st_quota_renewed==", galleryClient.currentSession()!!.serviceToken)

        // Trash list & unsupported operations
        val trashPage = galleryClient.listTrash()
        assertTrue(trashPage.items.isEmpty())
        assertFalse(trashPage.hasMore)
        assertNull(trashPage.nextCursor)

        try {
            galleryClient.rename("gal_1", "new.jpg")
            fail("Expected ApiError(400) for rename")
        } catch (e: CloudException.ApiError) {
            assertEquals(400, e.code)
        }

        try {
            galleryClient.restoreFromTrash("t1")
            fail("Expected ApiError(501) for restoreFromTrash")
        } catch (e: CloudException.ApiError) {
            assertEquals(501, e.code)
        }

        try {
            galleryClient.purgeFromTrash("t1")
            fail("Expected ApiError(501) for purgeFromTrash")
        } catch (e: CloudException.ApiError) {
            assertEquals(501, e.code)
        }
    }

    @Test
    fun `createOrGetFolder maps system Camera and Screenshots aliases to album 1 and 2 with zero network calls`() = runTest {
        assertEquals("1", galleryClient.createOrGetFolder(CloudStorageProvider.ROOT_FOLDER_ID, "Camera"))
        assertEquals("1", galleryClient.createOrGetFolder(CloudStorageProvider.ROOT_FOLDER_ID, "相机"))
        assertEquals("2", galleryClient.createOrGetFolder(CloudStorageProvider.ROOT_FOLDER_ID, "Screenshots"))
        assertEquals("2", galleryClient.createOrGetFolder(CloudStorageProvider.ROOT_FOLDER_ID, "screenshots"))
        assertEquals("2", galleryClient.createOrGetFolder(CloudStorageProvider.ROOT_FOLDER_ID, "snapshot"))
        assertEquals("2", galleryClient.createOrGetFolder(CloudStorageProvider.ROOT_FOLDER_ID, "截屏"))
        assertEquals(0, iMiServer.requestCount)
    }

    @Test
    fun `uploadFile rejects missing kss when fileExists is false instead of faking rapid dedup`() = runTest {
        val payload = "must not fake rapid upload".toByteArray(Charsets.UTF_8)
        enqueuePrepareResponses()
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "result": "ok",
                  "code": 0,
                  "data": {
                    "fileExists": false,
                    "content": { "id": "gal_bad_1" }
                  }
                }
                """.trimIndent(),
            ),
        )

        try {
            galleryClient.uploadFile(
                parentId = "1",
                fileName = "fake.jpg",
                mimeType = "image/jpeg",
                sizeBytes = payload.size.toLong(),
                localCreateTimeMs = 1700000001000L,
                localModifyTimeMs = 1700000002000L,
                openStream = { ByteArrayInputStream(payload) },
            )
            fail("Expected StorageError when kss is missing and fileExists=false")
        } catch (e: CloudException.StorageError) {
            assertTrue(e.message!!.contains("kss", ignoreCase = true) || e.message!!.contains("上传"))
        }
    }

    @Test
    fun `uploadFile rejects Step 3 storage commit when kss stat is not OK`() = runTest {
        val data = "short payload for commit stat test".toByteArray(Charsets.UTF_8)
        val nodeBaseUrl = kssServer.url("/gallery/kss02").toString().trimEnd('/')

        enqueuePrepareResponses()
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "result": "ok",
                  "code": 0,
                  "data": {
                    "fileExists": false,
                    "content": { "id": "gal_commit_fail" },
                    "kss": {
                      "stat": "OK",
                      "file_meta": "FM1",
                      "node_urls": ["$nodeBaseUrl"],
                      "block_metas": [
                        {"is_existed": true, "commit_meta": "cm0"}
                      ]
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"ok","code":0,"data":{"id":"gal_commit_fail","kss":{"stat":"COMMIT_FAILED"}}}"""),
        )

        try {
            galleryClient.uploadFile(
                parentId = "1",
                fileName = "bad_commit.jpg",
                mimeType = "image/jpeg",
                sizeBytes = data.size.toLong(),
                localCreateTimeMs = 1700000001000L,
                localModifyTimeMs = 1700000002000L,
                openStream = { ByteArrayInputStream(data) },
            )
            fail("Expected StorageError when Step 3 kss.stat != OK")
        } catch (e: CloudException.StorageError) {
            assertTrue(e.message!!.contains("COMMIT_FAILED"))
        }
    }

    @Test
    fun `getFileDetail supports POST meta Range probe and fails closed on 0-byte or 416`() = runTest {
        val jsonpUrl = kssServer.url("/gallery/post_jsonp").toString()
        val postBlobUrl = kssServer.url("/gallery/post_blob?sig=s").toString()

        // Case 1: POST meta returns 206 with Content-Range total = 2048000
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"ok","code":0,"data":{"url":"$jsonpUrl"}}"""),
        )
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""cb({"url":"$postBlobUrl","meta":"M_POST"});"""),
        )
        kssServer.enqueue(
            MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 0-0/2048000")
                .setBody("X"),
        )

        val detail = galleryClient.getFileDetail("gal_post_probe")
        assertTrue(detail != null)
        assertEquals(2_048_000L, detail!!.first.sizeBytes)
        assertEquals("M_POST", detail.second?.postFormMeta)
        kssServer.takeRequest() // jsonp
        val probeReq = kssServer.takeRequest()
        assertEquals("POST", probeReq.method)
        assertEquals("bytes=0-0", probeReq.getHeader("Range"))
        assertNull(probeReq.getHeader("Cookie"))

        // Case 2: 0-byte HEAD -> getFileDetail MUST fail closed with StorageError
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"ok","code":0,"data":{"url":"$jsonpUrl"}}"""),
        )
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""cb({"url":"$postBlobUrl"});"""),
        )
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Length", "0"),
        )
        try {
            galleryClient.getFileDetail("gal_zero_byte")
            fail("0-byte HEAD must throw StorageError")
        } catch (_: CloudException.StorageError) {
            // expected fail-closed
        }

        // Case 3: HEAD 405 -> Range 416 -> getFileDetail MUST fail closed with StorageError
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"ok","code":0,"data":{"url":"$jsonpUrl"}}"""),
        )
        kssServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""cb({"url":"$postBlobUrl"});"""),
        )
        kssServer.enqueue(MockResponse().setResponseCode(405))
        kssServer.enqueue(
            MockResponse().setResponseCode(416)
                .addHeader("Content-Range", "bytes */0"),
        )
        try {
            galleryClient.getFileDetail("gal_416")
            fail("416 Range must throw StorageError")
        } catch (e: CloudException.StorageError) {
            assertEquals(416, e.code)
        }
    }

    @Test
    fun `uploadFile rejects precomputedSha1 and sizeBytes mismatch before any HTTP request`() = runTest {
        val payload = "gallery original image bytes".toByteArray(Charsets.UTF_8)
        val wrongSha1 = "0".repeat(40)

        try {
            galleryClient.uploadFile(
                parentId = "1",
                fileName = "IMG_MISMATCH.jpg",
                mimeType = "image/jpeg",
                sizeBytes = payload.size.toLong(),
                localCreateTimeMs = 1700000001000L,
                localModifyTimeMs = 1700000002000L,
                openStream = { ByteArrayInputStream(payload) },
                precomputedSha1 = wrongSha1,
            )
            fail("Expected StorageError on precomputedSha1 mismatch")
        } catch (_: CloudException.StorageError) {
            // expected
        }
        assertEquals("No HTTP request may fire on SHA-1 mismatch", 0, iMiServer.requestCount)
        assertEquals(0, kssServer.requestCount)

        try {
            galleryClient.uploadFile(
                parentId = "1",
                fileName = "IMG_SIZE_DRIFT.jpg",
                mimeType = "image/jpeg",
                sizeBytes = payload.size.toLong() + 100L,
                localCreateTimeMs = 1700000001000L,
                localModifyTimeMs = 1700000002000L,
                openStream = { ByteArrayInputStream(payload) },
                precomputedSha1 = sha1Hex(payload),
            )
            fail("Expected StorageError on sizeBytes mismatch")
        } catch (_: CloudException.StorageError) {
            // expected
        }
        assertEquals("No HTTP request may fire on size mismatch", 0, iMiServer.requestCount)
        assertEquals(0, kssServer.requestCount)
    }

    @Test
    fun `uploadFile rapid dedup rejects mismatched content sha1 or size`() = runTest {
        val payload = "gallery rapid dedup verification payload".toByteArray(Charsets.UTF_8)
        val actualSha1 = sha1Hex(payload)
        val differentSha1 = "f".repeat(40)

        enqueuePrepareResponses()
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "result": "ok",
                  "code": 0,
                  "data": {
                    "fileExists": true,
                    "content": {
                      "id": "gal_bad_sha1",
                      "sha1": "$differentSha1",
                      "size": ${payload.size}
                    }
                  }
                }
                """.trimIndent(),
            ),
        )

        try {
            galleryClient.uploadFile(
                parentId = "1",
                fileName = "IMG_BAD_DEDUP.jpg",
                mimeType = "image/jpeg",
                sizeBytes = payload.size.toLong(),
                localCreateTimeMs = 1700000001000L,
                localModifyTimeMs = 1700000002000L,
                openStream = { ByteArrayInputStream(payload) },
                precomputedSha1 = actualSha1,
            )
            fail("Expected StorageError when rapid-dedup content.sha1 mismatches")
        } catch (_: CloudException.StorageError) {
            // expected
        }

        // Now test matching sha1 but mismatched content.size
        iMiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "result": "ok",
                  "code": 0,
                  "data": {
                    "fileExists": true,
                    "content": {
                      "id": "gal_bad_size",
                      "sha1": "$actualSha1",
                      "size": ${payload.size + 999}
                    }
                  }
                }
                """.trimIndent(),
            ),
        )

        try {
            galleryClient.uploadFile(
                parentId = "1",
                fileName = "IMG_BAD_SIZE_DEDUP.jpg",
                mimeType = "image/jpeg",
                sizeBytes = payload.size.toLong(),
                localCreateTimeMs = 1700000001000L,
                localModifyTimeMs = 1700000002000L,
                openStream = { ByteArrayInputStream(payload) },
                precomputedSha1 = actualSha1,
            )
            fail("Expected StorageError when rapid-dedup content.size mismatches")
        } catch (_: CloudException.StorageError) {
            // expected
        }
    }

    private fun enqueuePrepareResponses(e2eeStatus: String = "close") {
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"ok","code":0,"data":{"e2eeStatus":"$e2eeStatus"}}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"result":"ok","code":0}"""),
        )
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
