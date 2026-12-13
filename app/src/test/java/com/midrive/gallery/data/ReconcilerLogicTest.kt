package com.midrive.gallery.data

import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.gallery.data.local.db.CloudMediaEntity
import com.midrive.gallery.data.local.db.LocalMediaEntity
import com.midrive.gallery.data.local.db.toDomain
import com.midrive.gallery.data.local.mediastore.DateTakenParser
import com.midrive.gallery.data.local.mediastore.IncrementalSha1Hasher
import com.midrive.gallery.data.local.mediastore.MediaStoreScanner
import com.midrive.gallery.data.local.mediastore.MotionPhotoParser
import com.midrive.gallery.data.sync.DeletePlanBuilder
import com.midrive.gallery.data.sync.ReconcilerEngine
import com.midrive.gallery.data.sync.SafeDeleteCoordinator
import com.midrive.gallery.domain.AppSettings
import com.midrive.gallery.domain.DisplayState
import com.midrive.gallery.domain.DeleteMode
import com.midrive.gallery.domain.permitsProtectedDeletion
import com.midrive.gallery.domain.MediaKind
import com.midrive.gallery.domain.LocalDeleteRoute
import com.midrive.gallery.domain.localDeleteRoute
import com.midrive.gallery.data.media.LocalSlimmer
import com.midrive.gallery.domain.SyncStatus
import com.midrive.gallery.domain.UnifiedMediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class ReconcilerLogicTest {

    private val utcZone = ZoneOffset.UTC
    private val sampleSha1 = "a94a8fe5ccb19ba61c4c0873d391e987982fbbd3"
    private val otherSha1 = "0beec7b5ea3f0fdbc95d0dd47f3c5bc275da8a33"

    @Test
    fun strongSha1AndSizeMatchProducesBothAndLinksThumbnail() {
        val local = sampleLocal(
            id = 101L,
            name = "IMG_20250601_120000.jpg",
            sizeBytes = 2_450_000L,
            sha1 = sampleSha1.uppercase(),
            dateTakenMs = 1_748_779_200_000L, // 2025-06-01T12:00:00Z
        )
        val cloud = sampleCloud(
            id = "cloud_901",
            name = "IMG_20250601_120000.jpg",
            sizeBytes = 2_450_000L,
            sha1 = sampleSha1.lowercase(),
            takenTimeMs = 1_748_779_200_000L,
            thumbId = null,
        )

        val result = ReconcilerEngine.reconcile(
            localItems = listOf(local),
            cloudItems = listOf(cloud),
            cloudThumbBySha1 = mapOf(sampleSha1 to "thumb_file_777"),
            zoneId = utcZone,
        )

        assertEquals(1, result.size)
        val unified = result.single()
        assertEquals("sha1:$sampleSha1", unified.unifiedId)
        assertEquals(DisplayState.BOTH.name, unified.displayState)
        assertEquals(101L, unified.primaryLocalId)
        assertEquals("cloud_901", unified.primaryCloudId)
        assertEquals("thumb_file_777", unified.cloudThumbFileId)
        assertEquals(1, unified.localCount)
        assertEquals(1, unified.cloudCount)
        assertEquals(20250601, unified.dayBucket)
        assertEquals(sampleSha1, unified.sha1)
    }

    @Test
    fun cloudThumbUrlPropagatesToCloudOnlyAndBothUnifiedItems() {
        val bothThumbUrl = "https://i.mi.com/gallery/storage?id=both_thumb"
        val cloudOnlyThumbUrl = "https://i.mi.com/gallery/storage?id=cloud_only_thumb"
        val unhashedCloudThumbUrl = "https://i.mi.com/gallery/storage?id=unhashed_thumb"

        val localMatched = sampleLocal(
            id = 501L,
            name = "IMG_BOTH.jpg",
            sizeBytes = 3_000_000L,
            sha1 = sampleSha1,
        )
        val localOnly = sampleLocal(
            id = 502L,
            name = "IMG_LOCAL.jpg",
            sizeBytes = 1_200_000L,
            sha1 = null,
        )
        val cloudMatched = sampleCloud(
            id = "gal_both",
            name = "IMG_BOTH.jpg",
            sizeBytes = 3_000_000L,
            sha1 = sampleSha1,
            thumbUrl = bothThumbUrl,
        )
        val cloudOnlyHashed = sampleCloud(
            id = "gal_cloud_only",
            name = "IMG_CLOUD.jpg",
            sizeBytes = 4_000_000L,
            sha1 = otherSha1,
            thumbUrl = cloudOnlyThumbUrl,
        )
        val cloudOnlyUnhashed = sampleCloud(
            id = "gal_unhashed",
            name = "IMG_UNHASHED.jpg",
            sizeBytes = 900_000L,
            sha1 = null,
            thumbUrl = unhashedCloudThumbUrl,
        )

        val entities = ReconcilerEngine.reconcile(
            localItems = listOf(localMatched, localOnly),
            cloudItems = listOf(cloudMatched, cloudOnlyHashed, cloudOnlyUnhashed),
            zoneId = utcZone,
        )

        assertEquals(4, entities.size)
        val byId = entities.associateBy { it.unifiedId }

        val bothEntity = byId["sha1:$sampleSha1"]!!
        assertEquals(DisplayState.BOTH.name, bothEntity.displayState)
        assertEquals(bothThumbUrl, bothEntity.cloudThumbUrl)
        assertEquals(bothThumbUrl, bothEntity.toDomain().cloudThumbUrl)

        val cloudOnlyEntity = byId["sha1:$otherSha1"]!!
        assertEquals(DisplayState.CLOUD_ONLY.name, cloudOnlyEntity.displayState)
        assertEquals(cloudOnlyThumbUrl, cloudOnlyEntity.cloudThumbUrl)
        assertEquals(cloudOnlyThumbUrl, cloudOnlyEntity.toDomain().cloudThumbUrl)

        val unhashedCloudEntity = byId["cloud:gal_unhashed"]!!
        assertEquals(DisplayState.CLOUD_ONLY.name, unhashedCloudEntity.displayState)
        assertEquals(unhashedCloudThumbUrl, unhashedCloudEntity.cloudThumbUrl)
        assertEquals(unhashedCloudThumbUrl, unhashedCloudEntity.toDomain().cloudThumbUrl)

        val localOnlyEntity = byId["local:502"]!!
        assertEquals(DisplayState.LOCAL_ONLY.name, localOnlyEntity.displayState)
        assertNull(localOnlyEntity.cloudThumbUrl)
        assertNull(localOnlyEntity.toDomain().cloudThumbUrl)
    }

    @Test
    fun appSettingsDefaultsToXiaomiGalleryEngine() {
        val defaults = AppSettings()
        assertEquals(CloudEngineMode.XIAOMI_GALLERY, defaults.cloudEngineMode)
    }

    @Test
    fun mediaStoreScannerMotionPhotoHeuristicIsFastAndAccurate() {
        assertTrue(MediaStoreScanner.isLikelyMotionPhotoName("MVIMG_20250601_120000.jpg", isVideo = false))
        assertTrue(MediaStoreScanner.isLikelyMotionPhotoName("MP_20250601_120000.jpg", isVideo = false))
        assertTrue(MediaStoreScanner.isLikelyMotionPhotoName("live_photo_01.jpg", isVideo = false))
        assertFalse(MediaStoreScanner.isLikelyMotionPhotoName("IMG_20250601_120000.jpg", isVideo = false))
        assertFalse(MediaStoreScanner.isLikelyMotionPhotoName("MVIMG_20250601_120000.mp4", isVideo = true))
    }

    @Test
    fun safeDeleteCoordinatorRecognizesPreservedLocalFolder() {
        assertTrue(SafeDeleteCoordinator.isPreservedLocalLocation("Pictures/云翼本地保留/", "云翼本地保留"))
        assertTrue(SafeDeleteCoordinator.isPreservedLocalLocation("Movies/云翼本地保留/", "Movies"))
        assertFalse(SafeDeleteCoordinator.isPreservedLocalLocation("DCIM/Camera/", "Camera"))
    }

    @Test
    fun weakMatchWithoutSha1NeverMergesIntoBoth() {
        val unhashedLocal = sampleLocal(
            id = 201L,
            name = "IMG_20250601_120000.jpg",
            sizeBytes = 2_450_000L,
            sha1 = null,
        )
        val cloud = sampleCloud(
            id = "cloud_902",
            name = "IMG_20250601_120000.jpg",
            sizeBytes = 2_450_000L,
            sha1 = sampleSha1,
        )

        val result = ReconcilerEngine.reconcile(
            localItems = listOf(unhashedLocal),
            cloudItems = listOf(cloud),
            zoneId = utcZone,
        )

        assertEquals(2, result.size)
        assertTrue(result.any { it.displayState == DisplayState.LOCAL_ONLY.name && it.unifiedId == "local:201" })
        assertTrue(result.any { it.displayState == DisplayState.CLOUD_ONLY.name && it.primaryCloudId == "cloud_902" })
        assertTrue(result.none { it.displayState == DisplayState.BOTH.name })
    }

    @Test
    fun sameSha1WithDifferentSizeNeverMergesIntoBoth() {
        val local = sampleLocal(
            id = 301L,
            name = "photo.jpg",
            sizeBytes = 1_000_000L,
            sha1 = sampleSha1,
        )
        val cloud = sampleCloud(
            id = "cloud_903",
            name = "photo.jpg",
            sizeBytes = 1_000_512L,
            sha1 = sampleSha1,
        )

        val result = ReconcilerEngine.reconcile(
            localItems = listOf(local),
            cloudItems = listOf(cloud),
            zoneId = utcZone,
        )

        assertEquals(2, result.size)
        assertEquals(2, result.map { it.unifiedId }.toSet().size)
        assertTrue(result.none { it.displayState == DisplayState.BOTH.name })
        assertTrue(result.any { it.displayState == DisplayState.LOCAL_ONLY.name })
        assertTrue(result.any { it.displayState == DisplayState.CLOUD_ONLY.name })
    }

    @Test
    fun trashedLocalAndCloudRecordsAreExcluded() {
        val activeLocal = sampleLocal(id = 1L, name = "keep.jpg", sizeBytes = 500L, sha1 = sampleSha1)
        val trashedLocal = sampleLocal(id = 2L, name = "gone.jpg", sizeBytes = 500L, sha1 = otherSha1, isTrashed = true)
        val trashedCloud = sampleCloud(id = "c1", name = "keep.jpg", sizeBytes = 500L, sha1 = sampleSha1, isInTrash = true)

        val result = ReconcilerEngine.reconcile(
            localItems = listOf(activeLocal, trashedLocal),
            cloudItems = listOf(trashedCloud),
            zoneId = utcZone,
        )

        assertEquals(1, result.size)
        assertEquals(DisplayState.LOCAL_ONLY.name, result.single().displayState)
        assertEquals(1L, result.single().primaryLocalId)
        assertNull(result.single().primaryCloudId)
    }

    @Test
    fun emptyCloudCircuitBreakerTriggersOnlyAboveThreshold() {
        assertTrue(ReconcilerEngine.shouldTriggerEmptyCloudCircuitBreaker(previousCloudCount = 51, fetchedCloudCount = 0))
        assertTrue(ReconcilerEngine.shouldTriggerEmptyCloudCircuitBreaker(previousCloudCount = 500, fetchedCloudCount = 0))
        assertFalse(ReconcilerEngine.shouldTriggerEmptyCloudCircuitBreaker(previousCloudCount = 50, fetchedCloudCount = 0))
        assertFalse(ReconcilerEngine.shouldTriggerEmptyCloudCircuitBreaker(previousCloudCount = 0, fetchedCloudCount = 0))
        assertFalse(ReconcilerEngine.shouldTriggerEmptyCloudCircuitBreaker(previousCloudCount = 500, fetchedCloudCount = 1))
    }

    @Test
    fun buildDeletePlanCalculatesMixedCountsAndReleasableBytesAccurately() {
        val localOnly = sampleUnified(id = "u1", state = DisplayState.LOCAL_ONLY, sizeBytes = 1_000L)
        val cloudOnly = sampleUnified(id = "u2", state = DisplayState.CLOUD_ONLY, sizeBytes = 2_500L)
        val both = sampleUnified(id = "u3", state = DisplayState.BOTH, sizeBytes = 4_000L)

        // Include duplicate entry to verify deduplication.
        val plan = DeletePlanBuilder.buildDeletePlan(listOf(localOnly, cloudOnly, both, both))

        assertEquals(3, plan.totalCount)
        assertEquals(1, plan.localOnlyCount)
        assertEquals(1, plan.cloudOnlyCount)
        assertEquals(1, plan.bothCount)
        assertEquals(5_000L, plan.releasableLocalBytes)
        assertEquals(6_500L, plan.releasableCloudBytes)
        assertTrue(plan.canDeleteLocalOnly)
        assertTrue(plan.canDeleteCloudOnly)
        assertTrue(plan.canDeleteBoth)
        assertTrue(plan.hasUnbackedLocalItems)
    }

    @Test
    fun buildDeletePlanSingleStatePermissionsAreAccurate() {
        val cloudOnlyPlan = DeletePlanBuilder.buildDeletePlan(
            listOf(sampleUnified("c1", DisplayState.CLOUD_ONLY, 3_000L)),
        )
        assertFalse(cloudOnlyPlan.canDeleteLocalOnly)
        assertTrue(cloudOnlyPlan.canDeleteCloudOnly)
        assertFalse(cloudOnlyPlan.canDeleteBoth)
        assertFalse(cloudOnlyPlan.hasUnbackedLocalItems)
        assertEquals(0L, cloudOnlyPlan.releasableLocalBytes)
        assertEquals(3_000L, cloudOnlyPlan.releasableCloudBytes)

        val bothOnlyPlan = DeletePlanBuilder.buildDeletePlan(
            listOf(sampleUnified("b1", DisplayState.BOTH, 8_000L)),
        )
        assertTrue(bothOnlyPlan.canDeleteLocalOnly)
        assertTrue(bothOnlyPlan.canDeleteCloudOnly)
        assertTrue(bothOnlyPlan.canDeleteBoth)
        assertFalse(bothOnlyPlan.hasUnbackedLocalItems)
        assertEquals(8_000L, bothOnlyPlan.releasableLocalBytes)
        assertEquals(8_000L, bothOnlyPlan.releasableCloudBytes)
    }

    @Test
    fun sha1HasherPrioritizesCloudWeakMatchesThenPhotosThenVideos() {
        val oldPhoto = sampleLocal(id = 1L, name = "a.jpg", sizeBytes = 100L, sha1 = null, dateTakenMs = 1000L)
        val newVideo = sampleLocal(
            id = 2L,
            name = "b.mp4",
            sizeBytes = 5000L,
            sha1 = null,
            dateTakenMs = 9000L,
            mediaKind = MediaKind.VIDEO,
        )
        val weakMatchedVideo = sampleLocal(
            id = 3L,
            name = "VID_MATCH.mp4",
            sizeBytes = 7777L,
            sha1 = null,
            dateTakenMs = 2000L,
            mediaKind = MediaKind.VIDEO,
        )
        val newerPhoto = sampleLocal(id = 4L, name = "c.jpg", sizeBytes = 200L, sha1 = null, dateTakenMs = 5000L)

        val ordered = IncrementalSha1Hasher.prioritizeCandidates(
            unhashed = listOf(oldPhoto, newVideo, weakMatchedVideo, newerPhoto),
            cloudWeakKeys = setOf("vid_match.mp4" to 7777L),
        )

        assertEquals(listOf(3L, 4L, 1L, 2L), ordered.map { it.mediaStoreId })
    }

    @Test
    fun motionPhotoParserDetectsXiaomiAndGoogleXmpMarkers() {
        val v1Xmp = """
            <x:xmpmeta><rdf:RDF><rdf:Description GCamera:MicroVideo="1" GCamera:MicroVideoOffset="142857" /></rdf:RDF></x:xmpmeta>
        """.trimIndent().toByteArray(Charsets.ISO_8859_1)

        val v1Result = MotionPhotoParser.parseXmpBytes(v1Xmp, totalFileSize = 3_500_000L)
        assertTrue(v1Result.isMotionPhoto)
        assertEquals(142_857L, v1Result.microVideoOffset)

        val v2Xmp = """
            <x:xmpmeta GCamera:MotionPhoto="1">
              <Container:Item Item:Mime="video/mp4" Item:Length="256000" />
            </x:xmpmeta>
        """.trimIndent().toByteArray(Charsets.ISO_8859_1)

        val v2Result = MotionPhotoParser.parseXmpBytes(v2Xmp, totalFileSize = 4_000_000L)
        assertTrue(v2Result.isMotionPhoto)
        assertEquals(256_000L, v2Result.microVideoOffset)

        val plainJpeg = "not a motion photo header".toByteArray(Charsets.ISO_8859_1)
        val plainResult = MotionPhotoParser.parseXmpBytes(plainJpeg, totalFileSize = 2_000_000L)
        assertFalse(plainResult.isMotionPhoto)
        assertNull(plainResult.microVideoOffset)
    }

    @Test
    fun dateTakenParserExtractsFilenameTimestampsAndDayBuckets() {
        val parsedImg = DateTakenParser.parseFromFileName(
            displayName = "IMG_20241005_183045.jpg",
            zoneId = utcZone,
            nowMs = 1_800_000_000_000L,
        )
        assertTrue(parsedImg != null)
        assertEquals(20241005, DateTakenParser.computeDayBucket(parsedImg!!, utcZone))

        val parsedShot = DateTakenParser.parseFromFileName(
            displayName = "Screenshot_2025-03-19-09-12-00-123_com.miui.gallery.png",
            zoneId = utcZone,
            nowMs = 1_800_000_000_000L,
        )
        assertTrue(parsedShot != null)
        assertEquals(20250319, DateTakenParser.computeDayBucket(parsedShot!!, utcZone))
    }

    @Test
    fun localSlimmerFormatsAndParsesXiaomiUserCommentFormats() {
        val sha1 = "323357519767b84c46cd744ef0ad0059dbe4e099"
        val formatted = com.midrive.gallery.data.media.LocalSlimmer.formatXiaomiUserComment(sha1, "jpg")
        assertEquals("""{"ext":"jpg","sha1":"$sha1"}""", formatted)
        assertEquals(sha1, com.midrive.gallery.data.media.LocalSlimmer.parseXiaomiSlimSha1(formatted))
        assertEquals(sha1, com.midrive.gallery.data.media.LocalSlimmer.parseXiaomiSlimSha1("ASCII\u0000\u0000\u0000$formatted"))

        val b64 = java.util.Base64.getEncoder().encodeToString(formatted.toByteArray(Charsets.UTF_8))
        assertEquals(sha1, com.midrive.gallery.data.media.LocalSlimmer.parseXiaomiSlimSha1(b64))
        assertNull(com.midrive.gallery.data.media.LocalSlimmer.parseXiaomiSlimSha1("ordinary user comment"))
    }

    @Test
    fun slimmedLocalThumbnailReconcilesWithCloudOriginalAsCloudOnlyKeepingLocalUri() {
        val sha1 = "323357519767b84c46cd744ef0ad0059dbe4e099"
        val slimLocal = sampleLocal(
            id = 9001L,
            name = "Screenshot_test.jpg",
            sizeBytes = 28_500L,
            sha1 = sha1,
            isSlimThumbnail = true,
        )
        val cloudOrig = sampleCloud(
            id = "27235156869134912",
            name = "Screenshot_test.jpg",
            sizeBytes = 1_942_000L,
            sha1 = sha1,
            thumbUrl = "https://i.mi.com/gallery/thumb/9001",
        )

        val unified = ReconcilerEngine.reconcile(
            localItems = listOf(slimLocal),
            cloudItems = listOf(cloudOrig),
            zoneId = utcZone,
        )

        assertEquals(1, unified.size)
        val item = unified.single()
        assertEquals(DisplayState.CLOUD_ONLY.name, item.displayState)
        assertEquals(0, item.localCount)
        assertEquals(1, item.cloudCount)
        assertEquals(slimLocal.contentUri, item.localContentUri)
        assertEquals(slimLocal.mediaStoreId, item.primaryLocalId)
        assertEquals(cloudOrig.sizeBytes, item.sizeBytes)
        assertEquals(sha1, item.sha1)
    }

    @Test
    fun hideTruncateUnlinkReleasesMediaFilesWithoutScanningDirectory() {
        val dir = java.nio.file.Files.createTempDirectory("midrive_release_test").toFile()
        try {
            val photo = java.io.File(dir, "MVIMG_20261211_133325.jpg").apply {
                writeBytes(ByteArray(128 * 1024) { 0x5A })
            }
            val video = java.io.File(dir, "VID_20261211_133325.mp4").apply {
                writeBytes(ByteArray(256 * 1024) { 0x3C })
            }
            val unrelatedFile = java.io.File(dir, "IMG_KEEP.jpg").apply {
                writeBytes(ByteArray(4096) { 0x11 })
            }

            val freedPhoto = com.midrive.gallery.data.media.LocalSlimmer.releaseFileViaHideTruncateUnlink(photo)
            val freedVideo = com.midrive.gallery.data.media.LocalSlimmer.releaseFileViaHideTruncateUnlink(video)

            assertEquals(128L * 1024L, freedPhoto)
            assertEquals(256L * 1024L, freedVideo)
            assertFalse(photo.exists())
            assertFalse(video.exists())
            assertTrue(unrelatedFile.exists())
            assertEquals(listOf("IMG_KEEP.jpg"), dir.list()?.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun officialXiaomiThumbnailWithoutExifCommentAttachesToCloudOnlyWithoutPromotingToBoth() {
        val cloudOrig = sampleCloud(
            id = "27235156869135555",
            name = "MVIMG_20261211_133325.jpg",
            sizeBytes = 3_570_000L,
            sha1 = sampleSha1,
            takenTimeMs = 1_748_779_200_000L,
            thumbUrl = "https://i.mi.com/gallery/thumb/5555",
        )
        // Stock Xiaomi Gallery auto-downloaded a 376 KB thumbnail at the exact same path/name.
        val officialThumb = sampleLocal(
            id = 9102L,
            name = "MVIMG_20261211_133325.jpg",
            sizeBytes = 376_020L,
            sha1 = otherSha1, // hash of thumbnail bytes differs from original cloud SHA-1
            dateTakenMs = 1_748_779_205_000L,
            isSlimThumbnail = false,
        )

        assertTrue(com.midrive.gallery.data.media.LocalSlimmer.MAX_DETECT_SLIM_FILE_BYTES >= 1_500_000L)
        // Bare 40-hex strings, extra keys, and invalid "ext" must NOT be classified as Xiaomi slim EXIF,
        // while real Xiaomi {"sha1":"<40-hex>"} (without "ext") is accepted by parseXiaomiSlimSha1
        // and rejected by parseXiaomiSlimSha1Strict (in-place overwrite gate).
        assertNull(com.midrive.gallery.data.media.LocalSlimmer.parseXiaomiSlimSha1(sampleSha1.uppercase()))
        assertNull(com.midrive.gallery.data.media.LocalSlimmer.parseXiaomiSlimSha1("""{"app":"x","sha1":"$sampleSha1"}"""))
        assertNull(com.midrive.gallery.data.media.LocalSlimmer.parseXiaomiSlimSha1("""{"ext":"../jpg","sha1":"$sampleSha1"}"""))
        assertNull(com.midrive.gallery.data.media.LocalSlimmer.parseXiaomiSlimSha1("""{"ext":"a b","sha1":"$sampleSha1"}"""))
        assertEquals(
            sampleSha1,
            com.midrive.gallery.data.media.LocalSlimmer.parseXiaomiSlimSha1("""{"sha1":"$sampleSha1"}"""),
        )
        assertNull(
            com.midrive.gallery.data.media.LocalSlimmer.parseXiaomiSlimSha1Strict("""{"sha1":"$sampleSha1"}"""),
        )
        assertEquals(
            sampleSha1,
            com.midrive.gallery.data.media.LocalSlimmer.parseXiaomiSlimSha1(
                """{"ext":"jpg","sha1":"${sampleSha1.uppercase()}"}""",
            ),
        )
        assertEquals(
            sampleSha1,
            com.midrive.gallery.data.media.LocalSlimmer.parseXiaomiSlimSha1Strict(
                """{"ext":"jpg","sha1":"${sampleSha1.uppercase()}"}""",
            ),
        )
        assertTrue(com.midrive.gallery.data.media.LocalSlimmer.isExifReadableImage("shot.png", "image/png", MediaKind.PHOTO.name))
        assertTrue(com.midrive.gallery.data.media.LocalSlimmer.isExifReadableImage("shot.heic", "image/heic", MediaKind.PHOTO.name))
        assertTrue(com.midrive.gallery.data.media.LocalSlimmer.isExifReadableImage("shot.jpe", "image/jpeg", MediaKind.PHOTO.name))
        assertTrue(com.midrive.gallery.data.media.LocalSlimmer.isExifReadableImage("shot.jfif", "image/jpeg", MediaKind.PHOTO.name))
        assertTrue(com.midrive.gallery.data.media.LocalSlimmer.isExifReadableImage("shot.avif", "image/avif", MediaKind.PHOTO.name))
        assertTrue(com.midrive.gallery.data.media.LocalSlimmer.isSlimDetectableVideo("clip.mp4", "video/mp4", MediaKind.VIDEO.name))
        assertTrue(com.midrive.gallery.data.media.LocalSlimmer.isSlimDetectableVideo("clip.3gp", "video/3gpp", MediaKind.VIDEO.name))
        assertTrue(com.midrive.gallery.data.media.LocalSlimmer.isSlimDetectableVideo("clip.m4v", "video/x-m4v", MediaKind.VIDEO.name))

        val unified = ReconcilerEngine.reconcile(
            localItems = listOf(officialThumb),
            cloudItems = listOf(cloudOrig),
            zoneId = utcZone,
        )

        // Must remain a single CLOUD_ONLY item (never duplicate LOCAL_ONLY, never promoted to BOTH).
        assertEquals(1, unified.size)
        val item = unified.single()
        assertEquals(DisplayState.CLOUD_ONLY.name, item.displayState)
        assertTrue(item.isSlimThumbnail)
        assertEquals(0, item.localCount)
        assertEquals(1, item.cloudCount)
        assertEquals(officialThumb.contentUri, item.localContentUri)
        assertEquals(cloudOrig.sizeBytes, item.sizeBytes)
        assertEquals(sampleSha1, item.sha1)
    }

    @Test
    fun transcodedSlimMp4AndVideoLargeThumbnailAttachToCloudVideoWithoutPromotingToBoth() {
        val cloudVideo = sampleCloud(
            id = "gal_vid_888",
            name = "VID_20261211_133325.mp4",
            sizeBytes = 48_000_000L,
            sha1 = sampleSha1,
            takenTimeMs = 1_748_779_200_000L,
            thumbUrl = "https://i.mi.com/gallery/thumb/888",
            mediaKind = MediaKind.VIDEO,
        )
        // Xiaomi Gallery's `videoLargeThumbnail` `.jpg` sharing stem with cloud `.mp4` (and +8h timezone offset)
        val videoPosterThumb = sampleLocal(
            id = 9201L,
            name = "VID_20261211_133325.jpg",
            sizeBytes = 145_000L,
            sha1 = otherSha1,
            dateTakenMs = 1_748_779_200_000L + 8L * 3_600_000L,
            mediaKind = MediaKind.PHOTO,
            isSlimThumbnail = false,
        )

        val unified = ReconcilerEngine.reconcile(
            localItems = listOf(videoPosterThumb),
            cloudItems = listOf(cloudVideo),
            zoneId = utcZone,
        )

        assertEquals(1, unified.size)
        val item = unified.single()
        assertEquals(DisplayState.CLOUD_ONLY.name, item.displayState)
        assertEquals(MediaKind.VIDEO.name, item.mediaKind)
        assertTrue(item.isSlimThumbnail)
        assertEquals(0, item.localCount)
        assertEquals(1, item.cloudCount)
        assertEquals(cloudVideo.sizeBytes, item.sizeBytes)
    }

    @Test
    fun formatDeleteCompletedMessageReportsNativeCloudReleaseAndCancelledRemainingCount() {
        val nativeResult = com.midrive.gallery.domain.DeleteExecutionResult.Completed(
            mode = com.midrive.gallery.domain.DeleteMode.LOCAL_ONLY,
            succeededCount = 18,
            skippedCount = 0,
            usedNativeCloudRelease = true,
            freedBytes = 150L * 1024L * 1024L,
            cancelledRemainingCount = 19,
        )
        val msg = com.midrive.gallery.ui.state.formatDeleteCompletedMessage(
            result = nativeResult,
            engineMode = CloudEngineMode.XIAOMI_GALLERY,
        )
        assertTrue(msg.contains("已处理 18 项本地文件"))
        assertFalse(msg.contains("云端原件完整保留"))
        assertTrue(msg.contains("150.0 MB"))
        assertTrue(msg.contains("已停止剩余 19 项"))
        assertFalse("Native release must NOT falsely claim system trash", msg.contains("系统回收站"))

        assertEquals("9999", com.midrive.gallery.ui.util.formatCompactCount(9999))
        assertEquals("2.0万", com.midrive.gallery.ui.util.formatCompactCount(20_162))
        assertEquals("12万", com.midrive.gallery.ui.util.formatCompactCount(125_000))
    }

    @Test
    fun highEntropyTimestampedFilenameClassifierDistinguishesCameraNamesFromGenericNames() {
        val slimmer = com.midrive.gallery.data.media.LocalSlimmer
        assertEquals(4L * 1024L * 1024L, slimmer.MAX_DETECT_SLIM_FILE_BYTES)
        assertTrue(slimmer.hasHighEntropyTimestampedName("MVIMG_20261206_173055_1796551381629edit.jpg"))
        assertTrue(slimmer.hasHighEntropyTimestampedName("IMG_20261206_173055.jpg"))
        assertTrue(slimmer.hasHighEntropyTimestampedName("Screenshot_2026-12-11-21-36-53-553_com.midrive.gallery.jpg"))
        assertTrue(slimmer.hasHighEntropyTimestampedName("mmexport1765459200123.jpg"))
        assertTrue(slimmer.hasHighEntropyTimestampedName("DJI_20261206173055_0001_D.JPG"))

        assertFalse(slimmer.hasHighEntropyTimestampedName("IMG_0001.jpg"))
        assertFalse(slimmer.hasHighEntropyTimestampedName("DSC00123.jpg"))
        assertFalse(slimmer.hasHighEntropyTimestampedName("1.jpg"))
        assertFalse(slimmer.hasHighEntropyTimestampedName("photo.jpg"))
        assertFalse(slimmer.hasHighEntropyTimestampedName("IMG_20261206.jpg"))
    }

    @Test
    fun largeMotionPhotoOfficialThumbnailExceedingOld1500KbCapReconcilesAsCloudOnly() {
        val fileName = "MVIMG_20261206_173055_1796551381629edit.jpg"
        val cloudOrig = sampleCloud(
            id = "gal_mvimg_10mb",
            name = fileName,
            sizeBytes = 10_485_760L, // 10 MiB cloud original
            sha1 = sampleSha1,
            takenTimeMs = 1_796_551_381_629L,
            thumbUrl = "https://i.mi.com/gallery/thumb/mvimg_10mb",
            bucketName = "Album_999", // different server album name than local bucket
        )
        // Stock Xiaomi Gallery downloaded a 1.5 MiB EXIF-less Motion Photo thumbnail with a 5-day timestamp drift.
        val officialThumb = sampleLocal(
            id = 9301L,
            name = fileName,
            sizeBytes = 1_572_864L, // 1.5 MiB (> old 1,500,000 B cap!)
            sha1 = otherSha1,
            dateTakenMs = 1_796_551_381_629L + 5L * 86_400_000L,
            isSlimThumbnail = false,
            bucketName = "Camera",
        )

        val unified = ReconcilerEngine.reconcile(
            localItems = listOf(officialThumb),
            cloudItems = listOf(cloudOrig),
            zoneId = utcZone,
        )

        assertEquals(1, unified.size)
        val item = unified.single()
        assertEquals(DisplayState.CLOUD_ONLY.name, item.displayState)
        assertTrue(item.isSlimThumbnail)
        assertEquals(0, item.localCount)
        assertEquals(1, item.cloudCount)
        assertEquals(officialThumb.contentUri, item.localContentUri)
        assertEquals(10_485_760L, item.sizeBytes)
        assertEquals(sampleSha1, item.sha1)
    }

    @Test
    fun secondary08MbThumbnailPairsWithLargest10MbCloudOriginalWhen1MbDuplicateExists() {
        val fileName = "MVIMG_20261206_173055_1796551381629edit.jpg"
        val thirdSha1 = "111122223333444455556666777788889999aaaa"
        val cloud10Mb = sampleCloud(
            id = "gal_10mb",
            name = fileName,
            sizeBytes = 10_000_000L,
            sha1 = sampleSha1,
        )
        val cloud1MbDup = sampleCloud(
            id = "gal_1mb_dup",
            name = fileName,
            sizeBytes = 1_000_000L,
            sha1 = otherSha1,
        )
        val local08MbThumb = sampleLocal(
            id = 9401L,
            name = fileName,
            sizeBytes = 800_000L,
            sha1 = thirdSha1,
            isSlimThumbnail = false,
        )

        // When both 10 MB original and 1 MB accidental duplicate exist, 0.8 MB thumb MUST attach to the 10 MB original.
        val unified = ReconcilerEngine.reconcile(
            localItems = listOf(local08MbThumb),
            cloudItems = listOf(cloud1MbDup, cloud10Mb),
            zoneId = utcZone,
        )
        assertEquals(2, unified.size)
        assertTrue(unified.none { it.displayState == DisplayState.LOCAL_ONLY.name })
        assertTrue(unified.none { it.displayState == DisplayState.BOTH.name })
        val origUnified = unified.single { it.primaryCloudId == "gal_10mb" }
        val dupUnified = unified.single { it.primaryCloudId == "gal_1mb_dup" }
        assertTrue(origUnified.isSlimThumbnail)
        assertEquals(local08MbThumb.contentUri, origUnified.localContentUri)
        assertFalse(dupUnified.isSlimThumbnail)
        assertNull(dupUnified.localContentUri)

        // 80% ratio (0.8 MB vs 1.0 MB) also pairs cleanly when only 1 MB exists; 90% (0.9 MB vs 1.0 MB) does not.
        val paired80 = ReconcilerEngine.reconcile(
            localItems = listOf(local08MbThumb),
            cloudItems = listOf(cloud1MbDup),
            zoneId = utcZone,
        )
        assertEquals(1, paired80.size)
        assertEquals(DisplayState.CLOUD_ONLY.name, paired80.single().displayState)
        assertTrue(paired80.single().isSlimThumbnail)

        val unpaired90 = ReconcilerEngine.reconcile(
            localItems = listOf(local08MbThumb.copy(sizeBytes = 900_000L)),
            cloudItems = listOf(cloud1MbDup),
            zoneId = utcZone,
        )
        assertEquals(2, unpaired90.size)
        assertTrue(unpaired90.any { it.displayState == DisplayState.LOCAL_ONLY.name })
    }

    @Test
    fun syncProgressCalculatorComputesBatchUploadCoverageAndActiveFractions() {
        val calc = com.midrive.gallery.data.sync.SyncProgressCalculator
        // 2 completed out of 6 + 50% of 3rd file => 2.5 / 6 = 0.4167
        assertEquals(
            2.5f / 6f,
            calc.overallUploadFraction(completedInBatch = 2, totalInBatch = 6, currentFileFraction = 0.5f),
            0.001f,
        )
        assertEquals(
            1f,
            calc.overallUploadFraction(completedInBatch = 6, totalInBatch = 6, currentFileFraction = 0.5f),
            0.001f,
        )

        val counts = com.midrive.gallery.domain.MediaCounts(
            allCount = 20_000,
            localOnlyCount = 615,
            cloudOnlyCount = 15_323,
            bothCount = 4_062,
            releasableLocalBytes = 21L * 1024L * 1024L * 1024L,
        )
        assertEquals((15_323f + 4_062f) / 20_000f, calc.cloudBackupCoverageFraction(counts), 0.0005f)

        val uploadingSnap = com.midrive.gallery.domain.SyncProgressSnapshot(
            isUploading = true,
            uploadCompletedInBatch = 3,
            uploadTotalInBatch = 6,
            currentUploadProgress = 0.0f,
        )
        assertEquals(0.5f, calc.activeTaskFraction(uploadingSnap, deleteProgress = null)!!, 0.001f)

        val deleteSnap = com.midrive.gallery.domain.DeleteProgressSnapshot(
            phase = com.midrive.gallery.domain.DeleteProgressPhase.RELEASING_LOCAL,
            completed = 18,
            total = 36,
            freedBytes = 150L * 1024L * 1024L,
        )
        assertEquals(0.5f, calc.activeTaskFraction(uploadingSnap, deleteProgress = deleteSnap)!!, 0.001f)

        val backfillSnap = com.midrive.gallery.domain.SyncProgressSnapshot(
            isBackfillingCloud = true,
            syncedCloudCount = 12_000,
            cloudBackfillTotalEstimate = 20_000,
        )
        assertEquals(0.6f, calc.activeTaskFraction(backfillSnap, deleteProgress = null)!!, 0.001f)
        assertEquals("21.00 GB", calc.formatCompactBytes(21L * 1024L * 1024L * 1024L))
        assertEquals("1.5 MB", calc.formatCompactBytes(1_572_864L))
    }

    @Test
    fun deletePlanFlagsUnbackedCloudOnlyItemsAndMessageWarnsCorrectly() {
        val cloudOnly = sampleUnified(id = "c1", state = DisplayState.CLOUD_ONLY, sizeBytes = 4_000_000L)
        val both = sampleUnified(id = "b1", state = DisplayState.BOTH, sizeBytes = 3_000_000L)
        val localOnly = sampleUnified(id = "l1", state = DisplayState.LOCAL_ONLY, sizeBytes = 2_000_000L)

        assertTrue(DeletePlanBuilder.buildDeletePlan(listOf(cloudOnly)).hasUnbackedCloudOnlyItems)
        assertTrue(DeletePlanBuilder.buildDeletePlan(listOf(cloudOnly, both)).hasUnbackedCloudOnlyItems)
        assertFalse(DeletePlanBuilder.buildDeletePlan(listOf(both)).hasUnbackedCloudOnlyItems)
        assertFalse(DeletePlanBuilder.buildDeletePlan(listOf(localOnly)).hasUnbackedCloudOnlyItems)

        val unbackedCloudDeleteResult = com.midrive.gallery.domain.DeleteExecutionResult.Completed(
            mode = com.midrive.gallery.domain.DeleteMode.CLOUD_ONLY,
            succeededCount = 1,
            skippedCount = 0,
            hadUnbackedCloudOnly = true,
        )
        val msg = com.midrive.gallery.ui.state.formatDeleteCompletedMessage(
            result = unbackedCloudDeleteResult,
            engineMode = CloudEngineMode.XIAOMI_GALLERY,
        )
        assertFalse(
            "Deleting unbacked CLOUD_ONLY item must NOT falsely claim local copy preserved",
            msg.contains("本地原图保持不动"),
        )
        assertTrue("Unexpected message: $msg", msg.contains("含仅云端原件"))
    }

    @Test
    fun p03ReconcilerBlocksRawJpgPairingDriveHeuristicThirdPartyCrossBucketAndOversizedThumb() {
        val rawCloud = sampleCloud(
            id = "gal_raw_dng",
            name = "IMG_20261206_173055.dng",
            sizeBytes = 28_000_000L,
            sha1 = sampleSha1,
            bucketName = "Camera",
        )
        val companionJpg = sampleLocal(
            id = 9501L,
            name = "IMG_20261206_173055.jpg",
            sizeBytes = 2_200_000L,
            sha1 = otherSha1,
            isSlimThumbnail = false,
            bucketName = "Camera",
        )
        val rawPairResult = ReconcilerEngine.reconcile(
            localItems = listOf(companionJpg),
            cloudItems = listOf(rawCloud),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = true,
        )
        assertEquals(2, rawPairResult.size)
        assertTrue(rawPairResult.any { it.displayState == DisplayState.LOCAL_ONLY.name })
        assertTrue(rawPairResult.any { it.displayState == DisplayState.CLOUD_ONLY.name && !it.isSlimThumbnail })

        // In XIAOMI_DRIVE mode (enableOfficialThumbHeuristic = false), EXIF-less local files NEVER pair as thumbnails.
        val cloudOrig = sampleCloud(
            id = "drv_orig_10mb",
            name = "MVIMG_20261206_173055.jpg",
            sizeBytes = 10_000_000L,
            sha1 = sampleSha1,
            bucketName = "Camera",
        )
        val localSmaller = sampleLocal(
            id = 9502L,
            name = "MVIMG_20261206_173055.jpg",
            sizeBytes = 600_000L,
            sha1 = otherSha1,
            isSlimThumbnail = false,
            bucketName = "Camera",
        )
        val driveModeResult = ReconcilerEngine.reconcile(
            localItems = listOf(localSmaller),
            cloudItems = listOf(cloudOrig),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = false,
        )
        assertEquals(2, driveModeResult.size)
        assertTrue(driveModeResult.any { it.displayState == DisplayState.LOCAL_ONLY.name })

        // Third-party edited folder (Snapseed) or preserved folder must NEVER cross-bucket pair as official thumbnail.
        val snapseedExport = localSmaller.copy(
            mediaStoreId = 9503L,
            bucketName = "Snapseed",
            relativePath = "Pictures/Snapseed/",
            sha1 = "22223333444455556666777788889999aaaabbbb",
        )
        val preservedCopy = localSmaller.copy(
            mediaStoreId = 9504L,
            bucketName = "云翼本地保留",
            relativePath = "Pictures/云翼本地保留/",
            sha1 = "3333444455556666777788889999aaaabbbbcccc",
        )
        val crossBucketResult = ReconcilerEngine.reconcile(
            localItems = listOf(snapseedExport, preservedCopy),
            cloudItems = listOf(cloudOrig.copy(bucketName = "Album_999")),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = true,
        )
        assertEquals(3, crossBucketResult.size)
        assertEquals(2, crossBucketResult.count { it.displayState == DisplayState.LOCAL_ONLY.name })
        assertTrue(crossBucketResult.single { it.displayState == DisplayState.CLOUD_ONLY.name }.let { !it.isSlimThumbnail })

        // 5 MiB EXIF-less local photo exceeds HEURISTIC_THUMB_MAX_PHOTO_BYTES (4 MiB) and must NOT be treated as thumbnail.
        val fiveMbLocalPhoto = localSmaller.copy(
            mediaStoreId = 9505L,
            sizeBytes = 5L * 1024L * 1024L,
        )
        val oversizedResult = ReconcilerEngine.reconcile(
            localItems = listOf(fiveMbLocalPhoto),
            cloudItems = listOf(cloudOrig),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = true,
        )
        assertEquals(2, oversizedResult.size)
        assertTrue(oversizedResult.any { it.displayState == DisplayState.LOCAL_ONLY.name })
    }

    @Test
    fun sameSizeEditWithPreservedTimestampIsNotReleased() {
        val file = java.io.File.createTempFile("aether", ".jpg")
        try {
            file.writeText("abc")
            val hash = "a9993e364706816aba3e25717850c26c9cd0d89d"
            val time = file.lastModified()
            val row = sampleLocal(1, file.name, 3L, hash).copy(dateModifiedSec = time / 1000)
            assertNull(LocalSlimmer.verifyLocalDiskFileUnchanged(file, row, hash, 3L))
            file.writeText("abd")
            assertTrue(file.setLastModified(time))
            assertNotNull(LocalSlimmer.verifyLocalDiskFileUnchanged(file, row, hash, 3L))
            assertEquals("abd", file.readText())
        } finally {
            file.delete()
        }
    }

    @Test
    fun galleryRequiresConsentAndAccessEvenForMixedBatches() {
        for (mixed in listOf(false, true)) {
            assertEquals(LocalDeleteRoute.BLOCKED, localDeleteRoute(true, true, mixed, true, false, true))
            assertEquals(LocalDeleteRoute.BLOCKED, localDeleteRoute(true, true, mixed, true, true, false))
            assertEquals(LocalDeleteRoute.DIRECT, localDeleteRoute(true, true, mixed, true, true, true))
        }
    }

    @Test
    fun unbackedOriginalsNeverUseDirectDeletion() {
        assertEquals(LocalDeleteRoute.TRASH, localDeleteRoute(true, false, true, true, true, true))
        assertEquals(LocalDeleteRoute.TRASH, localDeleteRoute(false, true, true, true, true, true))
        assertEquals(LocalDeleteRoute.TRASH, localDeleteRoute(false, true, false, true, false, true))
        assertEquals(LocalDeleteRoute.DIRECT, localDeleteRoute(false, true, false, true, true, true))
        assertEquals(LocalDeleteRoute.BLOCKED, localDeleteRoute(false, true, false, false, true, true))
    }

    @Test
    fun atomicReplacementKeepsOriginalOnInvalidInputAndCleansUp() {
        val dir = java.nio.file.Files.createTempDirectory("aether-atomic").toFile()
        try {
            val target = java.io.File(dir, "original.jpg").apply { writeText("original") }
            val staged = java.io.File(dir, "candidate.jpg")
            val mtime = target.lastModified()
            assertFalse(LocalSlimmer.atomicReplaceOnDisk(target, staged, mtime))
            assertFalse(LocalSlimmer.atomicReplaceOnDisk(target, target, mtime))
            staged.writeText("")
            assertFalse(LocalSlimmer.atomicReplaceOnDisk(target, staged, mtime))
            assertEquals("original", target.readText())
            staged.writeText("replacement")
            assertTrue(LocalSlimmer.atomicReplaceOnDisk(target, staged, mtime))
            assertEquals("replacement", target.readText())
            assertEquals(mtime, target.lastModified())
            assertEquals(2, dir.listFiles()?.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun sampleLocal(
        id: Long,
        name: String,
        sizeBytes: Long,
        sha1: String?,
        dateTakenMs: Long = 1_748_779_200_000L,
        mediaKind: MediaKind = MediaKind.PHOTO,
        isTrashed: Boolean = false,
        isSlimThumbnail: Boolean = false,
        bucketName: String = "Camera",
    ): LocalMediaEntity = LocalMediaEntity(
        mediaStoreId = id,
        contentUri = "content://media/external/images/media/$id",
        bucketId = "b_cam",
        bucketName = bucketName,
        relativePath = "DCIM/Camera/",
        displayName = name,
        mimeType = if (mediaKind == MediaKind.VIDEO) "video/mp4" else "image/jpeg",
        mediaKind = mediaKind.name,
        sizeBytes = sizeBytes,
        dateTakenMs = dateTakenMs,
        dateModifiedSec = dateTakenMs / 1000L,
        width = 4000,
        height = 3000,
        durationMs = if (mediaKind == MediaKind.VIDEO) 12_000L else 0L,
        sha1 = sha1,
        isMotionPhoto = false,
        microVideoOffset = null,
        isTrashed = isTrashed,
        scanGeneration = 1L,
        isSlimThumbnail = isSlimThumbnail,
    )

    private fun sampleCloud(
        id: String,
        name: String,
        sizeBytes: Long,
        sha1: String?,
        takenTimeMs: Long = 1_748_779_200_000L,
        thumbId: String? = null,
        thumbUrl: String? = null,
        isInTrash: Boolean = false,
        mediaKind: MediaKind = MediaKind.PHOTO,
        bucketName: String = "Camera",
    ): CloudMediaEntity = CloudMediaEntity(
        cloudFileId = id,
        parentFolderId = "folder_cam",
        bucketName = bucketName,
        cloudPath = "/PhotoVault/$bucketName/$name",
        fileName = name,
        mimeType = if (mediaKind == MediaKind.VIDEO) "video/mp4" else "image/jpeg",
        mediaKind = mediaKind.name,
        sizeBytes = sizeBytes,
        sha1 = sha1,
        createTimeMs = takenTimeMs,
        modifyTimeMs = takenTimeMs,
        takenTimeMs = takenTimeMs,
        cloudThumbFileId = thumbId,
        cloudThumbUrl = thumbUrl,
        isInTrash = isInTrash,
        syncGeneration = 1L,
    )

    @Test
    fun timelineScrubIndexMapsFractionsAndGridPositionsAccuratelyAcrossYears() {
        val groups = listOf(
            com.midrive.gallery.ui.state.TimelineDateGroup(
                dayBucket = 20261211,
                headerLabel = "今天 · 2026年12月11日",
                items = (1..8).map { sampleUnified("a$it", DisplayState.BOTH, 2_000_000L) },
            ),
            com.midrive.gallery.ui.state.TimelineDateGroup(
                dayBucket = 20260526,
                headerLabel = "2026年05月26日",
                items = (1..12).map { sampleUnified("b$it", DisplayState.LOCAL_ONLY, 1_500_000L) },
            ),
            com.midrive.gallery.ui.state.TimelineDateGroup(
                dayBucket = 20250815,
                headerLabel = "2025年08月15日",
                items = (1..16).map { sampleUnified("c$it", DisplayState.CLOUD_ONLY, 3_000_000L) },
            ),
            com.midrive.gallery.ui.state.TimelineDateGroup(
                dayBucket = 20240103,
                headerLabel = "2024年01月03日",
                items = (1..4).map { sampleUnified("d$it", DisplayState.BOTH, 1_000_000L) },
            ),
        )

        val index = com.midrive.gallery.ui.components.TimelineScrubIndex.build(
            groups = groups,
            columnCount = 4,
            leadingHeaderCount = 1,
        )

        assertEquals(40, index.totalItems)
        assertEquals(4, index.entries.size)
        // Multi-year library produces Year milestones ("2026", "2025", "2024")
        assertEquals(listOf("2026", "2025", "2024"), index.milestones.map { it.label })

        val topTarget = index.resolveAtFraction(0f)!!
        assertEquals(0, topTarget.gridIndex)
        assertEquals(20261211, topTarget.entry.dayBucket)
        assertEquals(0, topTarget.progressPercent)

        val bottomTarget = index.resolveAtFraction(1f)!!
        assertEquals(20240103, bottomTarget.entry.dayBucket)
        assertEquals(40, bottomTarget.approxItemNumber)
        assertEquals(100, bottomTarget.progressPercent)

        // Reverse-mapping at top and bottom endpoints clamps cleanly to 0f and 1f
        assertEquals(0f, index.fractionForGridPosition(0, canScrollBackward = false, canScrollForward = true), 0.001f)
        assertEquals(1f, index.fractionForGridPosition(35, canScrollBackward = true, canScrollForward = false), 0.001f)

        // Mid-grid reverse mapping lands inside [0.1, 0.9]
        val midFrac = index.fractionForGridPosition(
            firstVisibleItemIndex = index.entries[2].headerGridIndex,
            canScrollBackward = true,
            canScrollForward = true,
        )
        assertTrue("Expected midFrac in (0.35, 0.8), got $midFrac", midFrac in 0.35f..0.8f)

        // Tight vertical track height filters out overlapping milestone tags
        val filteredTight = index.filterVisibleMilestones(trackHeightPx = 100f, minSpacingPx = 60f)
        assertTrue(filteredTight.size < index.milestones.size)
        assertEquals("2026年5月26日", com.midrive.gallery.ui.components.TimelineScrubIndex.formatBubbleDate(20260526))
    }

    @Test
    fun timelineScrubIndexGeneratesMonthMilestonesWithinSingleYear() {
        val groups = listOf(
            com.midrive.gallery.ui.state.TimelineDateGroup(
                dayBucket = 20261211,
                headerLabel = "2026年12月11日",
                items = (1..4).map { sampleUnified("m1_$it", DisplayState.BOTH, 1_000_000L) },
            ),
            com.midrive.gallery.ui.state.TimelineDateGroup(
                dayBucket = 20260902,
                headerLabel = "2026年09月02日",
                items = (1..4).map { sampleUnified("m2_$it", DisplayState.BOTH, 1_000_000L) },
            ),
            com.midrive.gallery.ui.state.TimelineDateGroup(
                dayBucket = 20260526,
                headerLabel = "2026年05月26日",
                items = (1..4).map { sampleUnified("m3_$it", DisplayState.BOTH, 1_000_000L) },
            ),
        )
        val index = com.midrive.gallery.ui.components.TimelineScrubIndex.build(groups, columnCount = 4, leadingHeaderCount = 1)
        assertEquals(listOf("12月", "9月", "5月"), index.milestones.map { it.label })
    }

    @Test
    fun mediaLocationResolverFormatsChinesePlacesAndParsesIso6709() {
        val resolver = com.midrive.gallery.data.media.MediaLocationResolver.Companion
        assertEquals(
            "北京市, 顺义区",
            resolver.formatChinesePlaceName(
                adminArea = "北京市",
                locality = "北京市",
                subLocality = "顺义区",
            ),
        )
        assertEquals(
            "杭州市, 西湖区",
            resolver.formatChinesePlaceName(
                adminArea = "浙江省",
                locality = "杭州市",
                subLocality = "西湖区",
            ),
        )
        assertEquals(
            "上海市",
            resolver.formatChinesePlaceName(
                adminArea = "上海市",
                locality = "上海市",
                subLocality = "上海市",
            ),
        )
        val coords = resolver.parseIso6709Location("+39.9042+116.4074+43.2/")
        assertNotNull(coords)
        assertEquals(39.9042, coords!!.first, 0.0001)
        assertEquals(116.4074, coords.second, 0.0001)
        assertNull(resolver.parseIso6709Location("+0.0000+0.0000/"))
        assertEquals("3990,11641", resolver.quantizeGeoCell(39.9042, 116.4074))
    }

    @Test
    fun unmatchedSlimThumbnailNeverAppearsInLocalOnlyAndLinksOnceCloudArrives() {
        val slimLocal = sampleLocal(
            id = 9601L,
            name = "IMG_20261212_100000.jpg",
            sizeBytes = 65_000L,
            sha1 = sampleSha1,
            isSlimThumbnail = true,
        )

        // With empty cloudItems (e.g. before backfill finishes), slim thumbnail MUST emit 0 LOCAL_ONLY rows.
        val beforeCloud = ReconcilerEngine.reconcile(
            localItems = listOf(slimLocal),
            cloudItems = emptyList(),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = true,
        )
        assertTrue("Unmatched slim thumbnail must produce 0 unified rows", beforeCloud.isEmpty())

        // Even in Drive mode (enableOfficialThumbHeuristic = false), confirmed slim thumbnails MUST NOT leak into LOCAL_ONLY.
        val driveMode = ReconcilerEngine.reconcile(
            localItems = listOf(slimLocal),
            cloudItems = emptyList(),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = false,
        )
        assertTrue("Confirmed slim thumbnail must produce 0 LOCAL_ONLY rows in Drive mode", driveMode.isEmpty())

        // Once the cloud original arrives, the slim thumbnail links cleanly onto CLOUD_ONLY.
        val cloudOrig = sampleCloud(
            id = "gal_orig_9601",
            name = "IMG_20261212_100000.jpg",
            sizeBytes = 4_800_000L,
            sha1 = sampleSha1,
            thumbUrl = "https://i.mi.com/gallery/thumb/9601",
        )
        val afterCloud = ReconcilerEngine.reconcile(
            localItems = listOf(slimLocal),
            cloudItems = listOf(cloudOrig),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = true,
        )
        assertEquals(1, afterCloud.size)
        val linked = afterCloud.single()
        assertEquals(DisplayState.CLOUD_ONLY.name, linked.displayState)
        assertEquals(slimLocal.contentUri, linked.localContentUri)
        assertEquals(slimLocal.mediaStoreId, linked.primaryLocalId)
        assertEquals(0, linked.localCount)
        assertEquals(1, linked.cloudCount)
        assertTrue(linked.isSlimThumbnail)
    }

    @Test
    fun confirmedSlimThumbnailWithNullSha1NeverLeaksIntoLocalOnly() {
        val slimWithoutSha1 = sampleLocal(
            id = 9602L,
            name = "IMG_20261212_100500.jpg",
            sizeBytes = 42_000L,
            sha1 = null,
            isSlimThumbnail = true,
        )
        val result = ReconcilerEngine.reconcile(
            localItems = listOf(slimWithoutSha1),
            cloudItems = emptyList(),
            zoneId = utcZone,
        )
        assertTrue("Confirmed slim thumbnail with null sha1 must never emit LOCAL_ONLY", result.isEmpty())
    }

    @Test
    fun deletePlanExcludesSlimThumbnailsFromLocalOnlyCountsAndEligibility() {
        val slimLocalOnly = sampleUnified(
            id = "local:9701",
            state = DisplayState.LOCAL_ONLY,
            sizeBytes = 50_000L,
        ).copy(isSlimThumbnail = true)
        val realLocalOnly = sampleUnified(
            id = "local:9702",
            state = DisplayState.LOCAL_ONLY,
            sizeBytes = 3_000_000L,
        ).copy(isSlimThumbnail = false)

        val slimOnlyPlan = DeletePlanBuilder.buildDeletePlan(listOf(slimLocalOnly))
        assertEquals(0, slimOnlyPlan.localOnlyCount)
        assertEquals(0L, slimOnlyPlan.releasableLocalBytes)
        assertFalse(slimOnlyPlan.canDeleteLocalOnly)
        assertFalse(slimOnlyPlan.hasUnbackedLocalItems)

        val mixedPlan = DeletePlanBuilder.buildDeletePlan(listOf(slimLocalOnly, realLocalOnly))
        assertEquals(1, mixedPlan.localOnlyCount)
        assertEquals(3_000_000L, mixedPlan.releasableLocalBytes)
        assertTrue(mixedPlan.canDeleteLocalOnly)
    }

    @Test
    fun bilingualBucketAliasesMatchInTier1WhileDownloadNeverCrossBucketPairsInTier2() {
        val pairs = listOf(
            "Download" to "下载",
            "WeiXin" to "微信",
            "ScreenRecorder" to "屏幕录制",
        )
        for ((idx, pair) in pairs.withIndex()) {
            val (localBucket, cloudBucket) = pair
            val fileName = "IMG_20261212_11000${idx}.jpg"
            val cloudOrig = sampleCloud(
                id = "gal_bilingual_$idx",
                name = fileName,
                sizeBytes = 5_000_000L,
                sha1 = sampleSha1,
                bucketName = cloudBucket,
            )
            val localThumb = sampleLocal(
                id = 9800L + idx,
                name = fileName,
                sizeBytes = 320_000L,
                sha1 = otherSha1,
                isSlimThumbnail = false,
                bucketName = localBucket,
            )
            val reconciled = ReconcilerEngine.reconcile(
                localItems = listOf(localThumb),
                cloudItems = listOf(cloudOrig),
                zoneId = utcZone,
                enableOfficialThumbHeuristic = true,
            )
            assertEquals("Expected $localBucket <-> $cloudBucket to pair", 1, reconciled.size)
            assertEquals(DisplayState.CLOUD_ONLY.name, reconciled.single().displayState)
            assertTrue(reconciled.single().isSlimThumbnail)
            assertEquals(localThumb.contentUri, reconciled.single().localContentUri)
        }

        // Download / 下载 MUST NOT be in Tier 2 stock cross-bucket whitelist.
        assertFalse(ReconcilerEngine.isXiaomiStockOrServerBucket("Download"))
        assertFalse(ReconcilerEngine.isXiaomiStockOrServerBucket("下载"))
        val downloadLocal = sampleLocal(
            id = 9850L,
            name = "IMG_20261212_115500.jpg",
            sizeBytes = 320_000L,
            sha1 = otherSha1,
            isSlimThumbnail = false,
            bucketName = "Download",
        )
        val cameraCloud = sampleCloud(
            id = "gal_cam_9850",
            name = "IMG_20261212_115500.jpg",
            sizeBytes = 5_000_000L,
            sha1 = sampleSha1,
            bucketName = "Camera",
        )
        val noCrossBucket = ReconcilerEngine.reconcile(
            localItems = listOf(downloadLocal),
            cloudItems = listOf(cameraCloud),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = true,
        )
        assertEquals(2, noCrossBucket.size)
        assertTrue(noCrossBucket.any { it.displayState == DisplayState.LOCAL_ONLY.name })
    }

    @Test
    fun postDownloadExiflessThumbnailIsAbsorbedWhenOriginalExistsAsRenamedOrPreservedBoth() {
        val cloudOrig = sampleCloud(
            id = "gal_mvimg_postdl",
            name = "MVIMG_20261212_120000.jpg",
            sizeBytes = 10_000_000L,
            sha1 = sampleSha1,
            bucketName = "Camera",
        )
        // Downloaded full-res original saved as `MVIMG_20261212_120000 (1).jpg` (matches cloud -> BOTH).
        val downloadedCopy = sampleLocal(
            id = 9901L,
            name = "MVIMG_20261212_120000 (1).jpg",
            sizeBytes = 10_000_000L,
            sha1 = sampleSha1,
            isSlimThumbnail = false,
            bucketName = "Camera",
        )
        // Leftover 376 KB EXIF-less Xiaomi thumbnail at `MVIMG_20261212_120000.jpg`.
        val leftoverThumb = sampleLocal(
            id = 9902L,
            name = "MVIMG_20261212_120000.jpg",
            sizeBytes = 376_000L,
            sha1 = otherSha1,
            isSlimThumbnail = false,
            bucketName = "Camera",
        )

        val result = ReconcilerEngine.reconcile(
            localItems = listOf(downloadedCopy, leftoverThumb),
            cloudItems = listOf(cloudOrig),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = true,
        )
        assertEquals(1, result.size)
        val single = result.single()
        assertEquals(DisplayState.BOTH.name, single.displayState)
        assertEquals(9901L, single.primaryLocalId)
        assertEquals("gal_mvimg_postdl", single.primaryCloudId)

        // Same when full-res original lives in 云翼本地保留!
        val preservedOriginal = sampleLocal(
            id = 9903L,
            name = "MVIMG_20261212_120000.jpg",
            sizeBytes = 10_000_000L,
            sha1 = sampleSha1,
            isSlimThumbnail = false,
            bucketName = "云翼本地保留",
        ).copy(relativePath = "Pictures/云翼本地保留/")

        val resultPreserved = ReconcilerEngine.reconcile(
            localItems = listOf(preservedOriginal, leftoverThumb),
            cloudItems = listOf(cloudOrig),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = true,
        )
        assertEquals(1, resultPreserved.size)
        assertEquals(DisplayState.BOTH.name, resultPreserved.single().displayState)
        assertEquals(9903L, resultPreserved.single().primaryLocalId)
    }

    @Test
    fun p01AbsorbedByBothNeverSwallowsEditedCreativePhotoOrExportedVideoFrame() {
        // Case 1: Edited 2.1 MB photo in DCIM/Creative next to 5 MB BOTH DCIM/Camera original -> MUST NOT be swallowed!
        val cameraCloud = sampleCloud(
            id = "gal_cam_orig_5mb",
            name = "IMG_20261206_173055.jpg",
            sizeBytes = 5_000_000L,
            sha1 = sampleSha1,
            bucketName = "Camera",
        )
        val cameraLocal = sampleLocal(
            id = 9911L,
            name = "IMG_20261206_173055.jpg",
            sizeBytes = 5_000_000L,
            sha1 = sampleSha1,
            isSlimThumbnail = false,
            bucketName = "Camera",
        )
        val creativeEdit = sampleLocal(
            id = 9912L,
            name = "IMG_20261206_173055.jpg",
            sizeBytes = 2_100_000L,
            sha1 = otherSha1,
            isSlimThumbnail = false,
            bucketName = "Creative",
        ).copy(relativePath = "DCIM/Creative/")

        val editResult = ReconcilerEngine.reconcile(
            localItems = listOf(cameraLocal, creativeEdit),
            cloudItems = listOf(cameraCloud),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = true,
        )
        assertEquals(2, editResult.size)
        assertTrue(editResult.any { it.displayState == DisplayState.BOTH.name && it.primaryLocalId == 9911L })
        assertTrue(editResult.any { it.displayState == DisplayState.LOCAL_ONLY.name && it.primaryLocalId == 9912L })

        // Even a small 400 KB edit in DCIM/Creative must NEVER be absorbed via Tier 2 against a BOTH Camera original!
        val smallCreativeEdit = creativeEdit.copy(
            mediaStoreId = 9913L,
            sizeBytes = 400_000L,
        )
        val smallCreativeResult = ReconcilerEngine.reconcile(
            localItems = listOf(cameraLocal.copy(displayName = "IMG_20261206_173055 (1).jpg"), smallCreativeEdit),
            cloudItems = listOf(cameraCloud.copy(bucketName = "Album_999")),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = true,
        )
        assertEquals(2, smallCreativeResult.size)
        assertTrue(smallCreativeResult.any { it.displayState == DisplayState.LOCAL_ONLY.name && it.primaryLocalId == 9913L })

        // Case 2: Exported 2.5 MB video frame .jpg next to 50 MB BOTH .mp4 in Camera -> MUST NOT be swallowed!
        val videoCloud = sampleCloud(
            id = "gal_vid_orig_50mb",
            name = "VID_20261206_173055.mp4",
            sizeBytes = 50_000_000L,
            sha1 = sampleSha1,
            mediaKind = MediaKind.VIDEO,
            bucketName = "Camera",
        )
        val videoLocal = sampleLocal(
            id = 9921L,
            name = "VID_20261206_173055 (1).mp4",
            sizeBytes = 50_000_000L,
            sha1 = sampleSha1,
            mediaKind = MediaKind.VIDEO,
            isSlimThumbnail = false,
            bucketName = "Camera",
        )
        val exportedVideoFrame = sampleLocal(
            id = 9922L,
            name = "VID_20261206_173055.jpg",
            sizeBytes = 2_500_000L,
            sha1 = otherSha1,
            mediaKind = MediaKind.PHOTO,
            isSlimThumbnail = false,
            bucketName = "Camera",
        )
        // Also verify even a small 200 KB .jpg frame is NEVER swallowed by a BOTH .mp4!
        val smallVideoFrame = exportedVideoFrame.copy(
            mediaStoreId = 9923L,
            sizeBytes = 200_000L,
            sha1 = "22223333444455556666777788889999aaaabbbb",
        )

        val videoFrameResult = ReconcilerEngine.reconcile(
            localItems = listOf(videoLocal, exportedVideoFrame, smallVideoFrame),
            cloudItems = listOf(videoCloud),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = true,
        )
        assertEquals(3, videoFrameResult.size)
        assertEquals(1, videoFrameResult.count { it.displayState == DisplayState.BOTH.name })
        assertEquals(2, videoFrameResult.count { it.displayState == DisplayState.LOCAL_ONLY.name })

        // Case 3: Genuine 376 KB MVIMG thumbnail next to downloaded 10 MB MVIMG (1) BOTH copy IS absorbed cleanly!
        val mvimgCloud = sampleCloud(
            id = "gal_mvimg_10mb_p01",
            name = "MVIMG_20261206_173055.jpg",
            sizeBytes = 10_000_000L,
            sha1 = sampleSha1,
            bucketName = "Camera",
        )
        val mvimgDownloaded = sampleLocal(
            id = 9931L,
            name = "MVIMG_20261206_173055 (1).jpg",
            sizeBytes = 10_000_000L,
            sha1 = sampleSha1,
            isSlimThumbnail = false,
            bucketName = "Camera",
        )
        val mvimgThumb = sampleLocal(
            id = 9932L,
            name = "MVIMG_20261206_173055.jpg",
            sizeBytes = 376_000L,
            sha1 = otherSha1,
            isSlimThumbnail = false,
            bucketName = "Camera",
        )
        val mvimgResult = ReconcilerEngine.reconcile(
            localItems = listOf(mvimgDownloaded, mvimgThumb),
            cloudItems = listOf(mvimgCloud),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = true,
        )
        assertEquals(1, mvimgResult.size)
        assertEquals(DisplayState.BOTH.name, mvimgResult.single().displayState)
        assertEquals(9931L, mvimgResult.single().primaryLocalId)
    }

    @Test
    fun parseXiaomiSlimSha1StrictRequiresExtWhileStandardParserAcceptsSha1OnlyAndUnicodePrefix() {
        val sha1 = sampleSha1
        val sha1OnlyJson = """{"sha1":"$sha1"}"""
        val fullJson = """{"ext":"jpg","sha1":"$sha1"}"""
        val nullExtJson = """{"ext":null,"sha1":"$sha1"}"""
        val emptyExtJson = """{"ext":"","sha1":"$sha1"}"""
        val unicodePrefixed = "  UNICODE\u0000\u0000$sha1OnlyJson"
        val asciiPrefixed = "  ASCII\u0000\u0000$fullJson"

        assertEquals(sha1, LocalSlimmer.parseXiaomiSlimSha1(sha1OnlyJson))
        assertEquals(sha1, LocalSlimmer.parseXiaomiSlimSha1(fullJson))
        assertEquals(sha1, LocalSlimmer.parseXiaomiSlimSha1(nullExtJson))
        assertEquals(sha1, LocalSlimmer.parseXiaomiSlimSha1(emptyExtJson))
        assertEquals(sha1, LocalSlimmer.parseXiaomiSlimSha1(unicodePrefixed))
        assertEquals(sha1, LocalSlimmer.parseXiaomiSlimSha1(asciiPrefixed))

        assertNull(LocalSlimmer.parseXiaomiSlimSha1Strict(sha1OnlyJson))
        assertNull(LocalSlimmer.parseXiaomiSlimSha1Strict(nullExtJson))
        assertNull(LocalSlimmer.parseXiaomiSlimSha1Strict(emptyExtJson))
        assertNull(LocalSlimmer.parseXiaomiSlimSha1Strict(unicodePrefixed))
        assertEquals(sha1, LocalSlimmer.parseXiaomiSlimSha1Strict(fullJson))
        assertEquals(sha1, LocalSlimmer.parseXiaomiSlimSha1Strict(asciiPrefixed))
    }

    @Test
    fun unhashedCloudOriginalPairsWithExiflessLocalThumbnailAsCloudOnly() {
        val unhashedCloud = sampleCloud(
            id = "gal_unhashed_thumb_match",
            name = "MVIMG_20261212_150000.jpg",
            sizeBytes = 6_000_000L,
            sha1 = null,
            bucketName = "Camera",
        )
        val localThumb = sampleLocal(
            id = 9951L,
            name = "MVIMG_20261212_150000.jpg",
            sizeBytes = 250_000L,
            sha1 = otherSha1,
            isSlimThumbnail = false,
            bucketName = "Camera",
        )

        val result = ReconcilerEngine.reconcile(
            localItems = listOf(localThumb),
            cloudItems = listOf(unhashedCloud),
            zoneId = utcZone,
            enableOfficialThumbHeuristic = true,
        )
        assertEquals(1, result.size)
        val item = result.single()
        assertEquals("cloud:gal_unhashed_thumb_match", item.unifiedId)
        assertEquals(DisplayState.CLOUD_ONLY.name, item.displayState)
        assertTrue(item.isSlimThumbnail)
        assertEquals(localThumb.contentUri, item.localContentUri)
        assertEquals(9951L, item.primaryLocalId)
    }

    @Test
    fun oldDownloadThumbnailIsSuppressedBeforeIndexAndLinkedAfterRefresh() {
        val sha = "d02206ecfcb40c0f7ed82cbbe0b13768c19b2630"
        val parsed = LocalSlimmer.parseXiaomiSlimSha1("""{"sha1":"$sha"}""")
        assertEquals(sha, parsed)
        val thumb = sampleLocal(3001, "IMG_20261108_155322.jpg", 66_142, parsed,
            bucketName = "Download", isSlimThumbnail = true)
        val cloud = sampleCloud("123", thumb.displayName, 4_200_000, sha)
        for (heuristic in listOf(false, true)) {
            assertTrue(ReconcilerEngine.reconcile(listOf(thumb), emptyList(),
                enableOfficialThumbHeuristic = heuristic).isEmpty())
            val linked = ReconcilerEngine.reconcile(listOf(thumb), listOf(cloud),
                enableOfficialThumbHeuristic = heuristic).single()
            assertEquals(DisplayState.CLOUD_ONLY.name, linked.displayState)
            assertTrue(linked.isSlimThumbnail)
            assertEquals(thumb.contentUri, linked.localContentUri)
        }
    }

    @Test
    fun unreadablePhotoAndVideoStayPendingEvenIfPreviouslyHashed() {
        val pending = listOf(
            sampleLocal(401, "one.jpg", 100_000, sampleSha1),
            sampleLocal(402, "two.mp4", 99_000_000, null, mediaKind = MediaKind.VIDEO),
        ).map { it.copy(slimCheckPending = true) }
        assertTrue(ReconcilerEngine.reconcile(pending, emptyList()).isEmpty())
        val original = sampleCloud("a", "one.jpg", 100_000, sampleSha1)
        val row = ReconcilerEngine.reconcile(pending, listOf(original)).single()
        assertEquals(DisplayState.CLOUD_ONLY.name, row.displayState)
        assertNull(row.primaryLocalId)
        val checked = pending.map { it.copy(slimCheckPending = false) }
        val ready = ReconcilerEngine.reconcile(checked, listOf(original))
        assertEquals(setOf(DisplayState.BOTH.name, DisplayState.LOCAL_ONLY.name), ready.map { it.displayState }.toSet())
    }

    @Test
    fun thumbnailSizeAloneCannotHideSmallOriginals() {
        val local = listOf(
            sampleLocal(401, "small.jpg", 23_012, sampleSha1),
            sampleLocal(402, "small.png", 32_999, null),
        )
        val rows = ReconcilerEngine.reconcile(local, emptyList())
        assertEquals(2, rows.size)
        assertTrue(rows.all { !it.isSlimThumbnail && it.displayState == DisplayState.LOCAL_ONLY.name })
    }

    @Test
    fun protectionStartsEnabledAndPermitsOnlyVerifiedDirectLocalRelease() {
        assertTrue(AppSettings().protectCloudOriginals)
        for (mode in DeleteMode.entries) for (route in LocalDeleteRoute.entries) {
            assertFalse(permitsProtectedDeletion(true, mode, route, hasUnbacked = true))
            assertEquals(mode == DeleteMode.LOCAL_ONLY && route == LocalDeleteRoute.DIRECT,
                permitsProtectedDeletion(true, mode, route, hasUnbacked = false))
        }
        assertTrue(permitsProtectedDeletion(false, DeleteMode.CLOUD_ONLY, LocalDeleteRoute.BLOCKED, false))
    }

    @Test
    fun duplicateAcrossAlbumsAndChangedCloudRecordsCannotBeDeletedByHash() {
        val item = sampleUnified("1", DisplayState.BOTH, 1_200_000)
        val selected = sampleCloud("cloud_1", item.displayName, item.sizeBytes, sampleSha1)
        assertTrue(SafeDeleteCoordinator.matchesSelectedCloud(item, selected))
        val other = selected.copy(cloudFileId = "different", bucketName = "Screenshots")
        val grouped = ReconcilerEngine.reconcile(emptyList(), listOf(selected, other)).single().toDomain()
        assertEquals(2, grouped.cloudCount)
        for (row in listOf(selected, other)) assertFalse(SafeDeleteCoordinator.matchesSelectedCloud(grouped, row))
        for (row in listOf(other, selected.copy(isInTrash = true), selected.copy(sha1 = otherSha1),
            selected.copy(sizeBytes = item.sizeBytes - 1), selected.copy(sha1 = null))) {
            assertFalse(SafeDeleteCoordinator.matchesSelectedCloud(item, row))
        }
    }

    private fun sampleUnified(
        id: String,
        state: DisplayState,
        sizeBytes: Long,
    ): UnifiedMediaItem = UnifiedMediaItem(
        unifiedId = id,
        primaryLocalId = if (state != DisplayState.CLOUD_ONLY) 1L else null,
        localContentUri = if (state != DisplayState.CLOUD_ONLY) "content://media/external/images/media/1" else null,
        localCount = if (state != DisplayState.CLOUD_ONLY) 1 else 0,
        primaryCloudId = if (state != DisplayState.LOCAL_ONLY) "cloud_1" else null,
        cloudThumbFileId = null,
        cloudThumbUrl = null,
        cloudCount = if (state != DisplayState.LOCAL_ONLY) 1 else 0,
        displayState = state,
        syncStatus = SyncStatus.IDLE,
        takenTimeMs = 1_748_779_200_000L,
        dayBucket = 20250601,
        displayName = "IMG_$id.jpg",
        bucketName = "Camera",
        sizeBytes = sizeBytes,
        mediaKind = MediaKind.PHOTO,
        mimeType = "image/jpeg",
        width = 4000,
        height = 3000,
        durationMs = 0L,
        sha1 = sampleSha1,
        isMotionPhoto = false,
        microVideoOffset = null,
        lastError = null,
    )
}
