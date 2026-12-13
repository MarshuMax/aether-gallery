package com.midrive.gallery.data.update

import com.midrive.gallery.domain.ManualCheckFeedback
import com.midrive.gallery.domain.SemVer
import com.midrive.gallery.domain.UpdatePhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdateManagerTest {

    private lateinit var server: MockWebServer
    private lateinit var updatesDir: File
    private lateinit var httpClient: OkHttpClient
    private val scopesToCancel = mutableListOf<CoroutineScope>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        updatesDir = Files.createTempDirectory("aether_update_test").toFile()
        httpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        scopesToCancel.forEach { it.cancel() }
        scopesToCancel.clear()
        runCatching { server.shutdown() }
        updatesDir.deleteRecursively()
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
    }

    private fun newManager(
        currentVersionName: String = "2.4.2",
        supportedAbis: List<String> = listOf("arm64-v8a", "armeabi-v7a"),
        autoCheckEnabled: () -> Boolean = { true },
        launchDelayMs: Long = 0L,
        scope: CoroutineScope? = null,
        latestReleaseUrl: String? = null,
    ): AppUpdateManager {
        val managerScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO).also {
            scopesToCancel += it
        }
        return AppUpdateManager(
            okHttpClient = httpClient,
            updatesDir = updatesDir,
            currentVersionName = currentVersionName,
            supportedAbisProvider = { supportedAbis },
            isAutoCheckEnabled = autoCheckEnabled,
            latestReleaseUrl = latestReleaseUrl
                ?: server.url("/repos/MarshuMax/aether-gallery/releases/latest").toString(),
            ioDispatcher = Dispatchers.IO,
            scope = managerScope,
            launchDelayMs = launchDelayMs,
        )
    }

    private suspend fun awaitCondition(
        timeoutMs: Long = 5_000L,
        predicate: () -> Boolean,
    ) {
        withContext(Dispatchers.Default) {
            withTimeout(timeoutMs) {
                while (!predicate()) {
                    delay(15L)
                }
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun releaseJson(
        tagName: String = "v2.4.3",
        name: String = "Aether $tagName",
        body: String = "## What's Changed\n* feat: add in-app updater by @MarshuMax in https://github.com/MarshuMax/aether-gallery/pull/42",
        htmlUrl: String = "https://github.com/MarshuMax/aether-gallery/releases/tag/$tagName",
        draft: Boolean = false,
        prerelease: Boolean = false,
        assets: List<Triple<String, String, Long>> = listOf(
            Triple(
                "Aether-$tagName-arm64-v8a.apk",
                server.url("/download/Aether-$tagName-arm64-v8a.apk").toString(),
                9_961_472L,
            ),
            Triple(
                "Aether-$tagName-universal.apk",
                server.url("/download/Aether-$tagName-universal.apk").toString(),
                14_680_064L,
            ),
            Triple(
                "SHA256SUMS.txt",
                server.url("/download/SHA256SUMS.txt").toString(),
                256L,
            ),
        ),
    ): String {
        val escapedBody = body
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
        val assetsJson = assets.joinToString(",") { (assetName, url, size) ->
            """{"name":"$assetName","browser_download_url":"$url","size":$size}"""
        }
        return """
            {
              "tag_name": "$tagName",
              "name": "$name",
              "body": "$escapedBody",
              "html_url": "$htmlUrl",
              "draft": $draft,
              "prerelease": $prerelease,
              "assets": [$assetsJson]
            }
        """.trimIndent()
    }

    // -------------------------------------------------------------------------
    // 1. SemVer tests
    // -------------------------------------------------------------------------

    @Test
    fun semVerParsesComparesPreReleaseAndRejectsInvalidInputs() {
        assertTrue(SemVer.isNewer("v2.4.3", "2.4.2"))
        assertTrue(SemVer.isNewer("V2.5.0", "2.4.9"))
        assertTrue(SemVer.isNewer("2.4.3", "2.4.3-rc.1"))
        assertTrue(SemVer.isNewer("2.4.3-beta.10", "2.4.3-beta.2"))
        assertTrue(SemVer.isNewer("2.4", "2.3.9"))

        assertFalse(SemVer.isNewer("v2.4.2", "2.4.2"))
        assertFalse(SemVer.isNewer("2.4.2+build.99", "2.4.2"))
        assertFalse(SemVer.isNewer("v2.4.1", "2.4.2"))
        assertFalse(SemVer.isNewer("2.4.3-rc.1", "2.4.3"))
        assertFalse(SemVer.isNewer("nightly", "2.4.2"))

        assertNull(SemVer.parseOrNull(""))
        assertNull(SemVer.parseOrNull("2.4.2-"))
        assertNull(SemVer.parseOrNull("2.4.2--rc1"))
        assertNull(SemVer.parseOrNull("2.4.2-rc..1"))
        assertEquals(SemVer(2, 4, 0, null), SemVer.parseOrNull("v2.4"))
    }

    // -------------------------------------------------------------------------
    // 2-4. APK asset selection tests
    // -------------------------------------------------------------------------

    @Test
    fun selectBestApkAssetMatchesDeviceAbiPriorityAndIgnoresNonApkAssets() {
        val assets = listOf(
            GitHubAssetDto(name = "SHA256SUMS.txt", browserDownloadUrl = "https://example.com/SHA256SUMS.txt", size = 512),
            GitHubAssetDto(name = "Aether-v2.4.3-arm64-v8a.apk.idsig", browserDownloadUrl = "https://example.com/a.idsig", size = 1024),
            GitHubAssetDto(name = "Aether-v2.4.3-arm64-v8a.apk", browserDownloadUrl = "", size = 9_000_000),
            GitHubAssetDto(name = "Aether-v2.4.3-armeabi-v7a.apk", browserDownloadUrl = "https://example.com/v7a.apk", size = 8_500_000),
            GitHubAssetDto(name = "Aether-v2.4.3-universal.apk", browserDownloadUrl = "https://example.com/uni.apk", size = 14_000_000),
        )

        // Blank URL arm64-v8a is ignored, so second preferred ABI (armeabi-v7a) is chosen
        val selected = AppUpdateManager.selectBestApkAsset(
            tagName = "v2.4.3",
            assets = assets,
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
        )
        assertNotNull(selected)
        assertEquals("Aether-v2.4.3-armeabi-v7a.apk", selected!!.name)
        assertFalse(selected.isUnsigned)

        // When valid arm64-v8a exists, it wins over armeabi-v7a and universal
        val withArm64 = assets + GitHubAssetDto(
            name = "Aether-v2.4.3-arm64-v8a.apk",
            browserDownloadUrl = "https://example.com/arm64.apk",
            size = 9_500_000,
        )
        val arm64Selected = AppUpdateManager.selectBestApkAsset(
            tagName = "v2.4.3",
            assets = withArm64,
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
        )
        assertEquals("Aether-v2.4.3-arm64-v8a.apk", arm64Selected?.name)
    }

    @Test
    fun selectBestApkAssetPreventsAbiPrefixCollision() {
        val assets = listOf(
            GitHubAssetDto(name = "Aether-v2.4.3-armeabi-v7a.apk", browserDownloadUrl = "https://example.com/v7a.apk", size = 8_000_000),
            GitHubAssetDto(name = "Aether-v2.4.3-x86_64.apk", browserDownloadUrl = "https://example.com/x64.apk", size = 9_000_000),
            GitHubAssetDto(name = "Aether-v2.4.3-universal.apk", browserDownloadUrl = "https://example.com/uni.apk", size = 14_000_000),
        )

        // Legacy `armeabi` MUST NOT collide with `armeabi-v7a`
        val forArmeabi = AppUpdateManager.selectBestApkAsset(
            tagName = "v2.4.3",
            assets = assets,
            supportedAbis = listOf("armeabi"),
        )
        assertEquals("Aether-v2.4.3-universal.apk", forArmeabi?.name)

        // 32-bit `x86` MUST NOT collide with `x86_64`
        val forX86 = AppUpdateManager.selectBestApkAsset(
            tagName = "v2.4.3",
            assets = assets,
            supportedAbis = listOf("x86"),
        )
        assertEquals("Aether-v2.4.3-universal.apk", forX86?.name)

        // When exact `x86` APK exists alongside `x86_64`, `x86` picks exact `x86`
        val withX86 = assets + GitHubAssetDto(
            name = "Aether-v2.4.3-x86.apk",
            browserDownloadUrl = "https://example.com/x86.apk",
            size = 8_200_000,
        )
        val exactX86 = AppUpdateManager.selectBestApkAsset(
            tagName = "v2.4.3",
            assets = withX86,
            supportedAbis = listOf("x86"),
        )
        assertEquals("Aether-v2.4.3-x86.apk", exactX86?.name)
    }

    @Test
    fun selectBestApkAssetPrefersSignedFallsBackToUnsignedAndGeneric() {
        // Signed universal must beat unsigned arm64-v8a
        val mixedAssets = listOf(
            GitHubAssetDto(name = "Aether-v2.4.3-arm64-v8a-unsigned.apk", browserDownloadUrl = "https://example.com/u64.apk", size = 9_000_000),
            GitHubAssetDto(name = "Aether-v2.4.3-universal.apk", browserDownloadUrl = "https://example.com/uni.apk", size = 14_000_000),
        )
        val mixedPick = AppUpdateManager.selectBestApkAsset("v2.4.3", mixedAssets, listOf("arm64-v8a"))
        assertEquals("Aether-v2.4.3-universal.apk", mixedPick?.name)
        assertEquals(false, mixedPick?.isUnsigned)

        // If ALL APKs are unsigned, fall back to best unsigned ABI with isUnsigned = true
        val onlyUnsigned = listOf(
            GitHubAssetDto(name = "Aether-v2.4.3-universal-unsigned.apk", browserDownloadUrl = "https://example.com/uuni.apk", size = 14_000_000),
            GitHubAssetDto(name = "Aether-v2.4.3-arm64-v8a-unsigned.apk", browserDownloadUrl = "https://example.com/u64.apk", size = 9_000_000),
        )
        val unsignedPick = AppUpdateManager.selectBestApkAsset("v2.4.3", onlyUnsigned, listOf("arm64-v8a"))
        assertEquals("Aether-v2.4.3-arm64-v8a-unsigned.apk", unsignedPick?.name)
        assertEquals(true, unsignedPick?.isUnsigned)

        // Non-ABI generic APK beats unrelated ABI when no device ABI or universal matches
        val genericPool = listOf(
            GitHubAssetDto(name = "Aether-v2.4.3-x86_64.apk", browserDownloadUrl = "https://example.com/x64.apk", size = 9_000_000),
            GitHubAssetDto(name = "Aether-v2.4.3.apk", browserDownloadUrl = "https://example.com/generic.apk", size = 11_000_000),
        )
        val genericPick = AppUpdateManager.selectBestApkAsset("v2.4.3", genericPool, listOf("riscv64"))
        assertEquals("Aether-v2.4.3.apk", genericPick?.name)

        // Returns null when no APK assets exist
        assertNull(
            AppUpdateManager.selectBestApkAsset(
                "v2.4.3",
                listOf(GitHubAssetDto("SHA256SUMS.txt", "https://example.com/s.txt", 100)),
                listOf("arm64-v8a"),
            ),
        )
    }

    // -------------------------------------------------------------------------
    // 5-6. Changelog extraction tests
    // -------------------------------------------------------------------------

    @Test
    fun extractChangelogStripsReleaseYmlBoilerplateAndCondensesPrLinks() {
        val rawBody = """
            ## Aether v2.4.3 (versionName `2.4.3`, versionCode `15`)

            ### Multi-Platform / Multi-ABI Artifacts (Android 15+ 16 KB Aligned)

            | Artifact | Package | Architecture | Target Devices |
            | --- | --- | --- | --- |
            | `Aether-v2.4.3-arm64-v8a*.apk` | `com.midrive.gallery` | `arm64-v8a` | Modern 64-bit ARM phones |

            > Release APKs are **16 KB aligned and signed** via repository release secrets.

            ### SHA-256 Checksums
            ```text
            e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855  Aether-v2.4.3-arm64-v8a.apk
            ```

            ---

            ## What's Changed
            * feat: add **in-app updater** with `SHA-256` verification by @MarshuMax in https://github.com/MarshuMax/aether-gallery/pull/42
            - fix: handle [HyperOS installer](https://example.com/doc) permission by @alice-dev in https://github.com/MarshuMax/aether-gallery/pull/43

            **Full Changelog**: https://github.com/MarshuMax/aether-gallery/compare/v2.4.2...v2.4.3
        """.trimIndent()

        val extracted = AppUpdateManager.extractChangelog(rawBody)

        assertEquals(
            "• feat: add in-app updater with SHA-256 verification (#42)\n" +
                "• fix: handle HyperOS installer permission (#43)",
            extracted,
        )
        assertFalse(extracted.contains("SHA-256 Checksums"))
        assertFalse(extracted.contains("e3b0c442"))
        assertFalse(extracted.contains("Multi-ABI"))
        assertFalse(extracted.contains("Full Changelog"))
        assertFalse(extracted.contains("**"))
        assertFalse(extracted.contains("`"))
    }

    @Test
    fun extractChangelogEnforcesCapsAndFallsBackWhenEmpty() {
        assertEquals(AppUpdateManager.DEFAULT_CHANGELOG_FALLBACK, AppUpdateManager.extractChangelog(null))
        assertEquals(AppUpdateManager.DEFAULT_CHANGELOG_FALLBACK, AppUpdateManager.extractChangelog("   "))

        val boilerplateOnly = """
            ## Aether v2.4.3 (versionName `2.4.3`, versionCode `15`)
            > Signed artifact
            ### SHA-256 Checksums
            ```text
            0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef  Aether.apk
            ```
            **Full Changelog**: https://github.com/MarshuMax/aether-gallery/compare/v2.4.2...v2.4.3
        """.trimIndent()
        assertEquals(AppUpdateManager.DEFAULT_CHANGELOG_FALLBACK, AppUpdateManager.extractChangelog(boilerplateOnly))

        val twentyLines = (1..20).joinToString("\n") { idx -> "- Update item #$idx with description" }
        val cappedLines = AppUpdateManager.extractChangelog(twentyLines)
        assertEquals(12, cappedLines.lines().size)
        assertTrue(cappedLines.length <= 600)

        val hugeLines = (1..10).joinToString("\n") { idx -> "- Item $idx: " + "x".repeat(90) }
        val cappedChars = AppUpdateManager.extractChangelog(hugeLines)
        assertTrue("Expected <= 600 chars, got ${cappedChars.length}", cappedChars.length <= 600)
        assertTrue(cappedChars.endsWith("…"))
    }

    // -------------------------------------------------------------------------
    // 7-8. SHA256SUMS parsing & filename sanitization tests
    // -------------------------------------------------------------------------

    @Test
    fun parseSha256SumsHandlesGnuFormatsCrlfAndInvalidLines() {
        val hashA = "A".repeat(64)
        val hashB = "0123456789abcdef".repeat(4)
        val hashC = "fedcba9876543210".repeat(4)
        val content = buildString {
            append("# comment line\r\n")
            append("$hashA  Aether-v2.4.3-arm64-v8a.apk\r\n")
            append("$hashB *Aether-v2.4.3-armeabi-v7a.apk\r\n")
            append("$hashC  ./release-dist/Aether-v2.4.3-universal.apk\n")
            append("short_hash  broken.apk\n")
            append("\n")
        }

        val parsed = AppUpdateManager.parseSha256Sums(content)

        assertEquals(3, parsed.size)
        assertEquals("a".repeat(64), parsed["Aether-v2.4.3-arm64-v8a.apk"])
        assertEquals(hashB, parsed["Aether-v2.4.3-armeabi-v7a.apk"])
        assertEquals(hashC, parsed["Aether-v2.4.3-universal.apk"])
    }

    @Test
    fun sanitizeApkFileNameBlocksPathTraversalAndNormalizesUnsafeNames() {
        assertEquals("Aether-v2.4.3-arm64-v8a.apk", AppUpdateManager.sanitizeApkFileName("Aether-v2.4.3-arm64-v8a.apk"))
        assertEquals("evil.apk", AppUpdateManager.sanitizeApkFileName("../../etc/evil.apk"))
        assertEquals("evil.apk", AppUpdateManager.sanitizeApkFileName("..\\..\\evil.apk"))
        assertEquals("aether-update.apk", AppUpdateManager.sanitizeApkFileName("../.."))
        assertEquals("aether-update.apk", AppUpdateManager.sanitizeApkFileName(".....apk"))
        assertEquals("aether-update.apk", AppUpdateManager.sanitizeApkFileName("   "))
        assertEquals("a.b.apk", AppUpdateManager.sanitizeApkFileName("a..b.apk"))
        assertFalse(AppUpdateManager.sanitizeApkFileName("a/b/../c.apk").contains(".."))
        assertFalse(AppUpdateManager.sanitizeApkFileName("a/b/../c.apk").contains("/"))
    }

    // -------------------------------------------------------------------------
    // 9-12. MockWebServer release check tests
    // -------------------------------------------------------------------------

    @Test
    fun manualCheckFindsNewerReleaseAndSendsRequiredGitHubHeaders() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson(tagName = "v2.4.3")))

        val manager = newManager(currentVersionName = "2.4.2", supportedAbis = listOf("arm64-v8a"))
        manager.checkForUpdateManually()

        awaitCondition { manager.uiState.value.phase is UpdatePhase.Available }

        val recorded = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull(recorded)
        assertEquals("application/vnd.github+json", recorded!!.getHeader("Accept"))
        assertEquals("2022-11-28", recorded.getHeader("X-GitHub-Api-Version"))
        assertEquals("Aether-Android/2.4.2", recorded.getHeader("User-Agent"))

        val state = manager.uiState.value
        assertTrue(state.showDialog)
        assertEquals(ManualCheckFeedback.UpdateFound("v2.4.3"), state.manualFeedback)
        val available = state.phase as UpdatePhase.Available
        assertEquals("v2.4.3", available.info.tagName)
        assertEquals("2.4.3", available.info.versionName)
        assertEquals("Aether-v2.4.3-arm64-v8a.apk", available.info.apkAsset?.name)
        assertNotNull(available.info.checksumsUrl)
    }

    @Test
    fun manualCheckWhenUpToDateCleansStaleCachedApksAndTemps() = runBlocking {
        val staleApk = File(updatesDir, "Aether-v2.4.1-arm64-v8a.apk").apply { writeText("old") }
        val staleTmp = File(updatesDir, "Aether-v2.4.2-arm64-v8a.apk.tmp").apply { writeText("partial") }
        server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson(tagName = "v2.4.2")))

        val manager = newManager(currentVersionName = "2.4.2")
        manager.checkForUpdateManually()

        awaitCondition { manager.uiState.value.manualFeedback is ManualCheckFeedback.UpToDate }

        val state = manager.uiState.value
        assertEquals(UpdatePhase.Idle, state.phase)
        assertFalse(state.showDialog)
        assertEquals(ManualCheckFeedback.UpToDate("2.4.2"), state.manualFeedback)
        assertFalse(staleApk.exists())
        assertFalse(staleTmp.exists())
    }

    @Test
    fun manualCheckIgnoresDraftAndPrereleaseVersions() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson(tagName = "v3.0.0", draft = true)))
        val manager1 = newManager(currentVersionName = "2.4.2")
        manager1.checkForUpdateManually()
        awaitCondition { manager1.uiState.value.manualFeedback is ManualCheckFeedback.UpToDate }
        assertEquals(UpdatePhase.Idle, manager1.uiState.value.phase)
        assertFalse(manager1.uiState.value.showDialog)

        server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson(tagName = "v3.0.0-beta.1", prerelease = true)))
        val manager2 = newManager(currentVersionName = "2.4.2")
        manager2.checkForUpdateManually()
        awaitCondition { manager2.uiState.value.manualFeedback is ManualCheckFeedback.UpToDate }
        assertEquals(UpdatePhase.Idle, manager2.uiState.value.phase)
        assertFalse(manager2.uiState.value.showDialog)
    }

    @Test
    fun manualCheckHandlesRateLimit404AndServerErrorsGracefully() = runBlocking {
        // 403 Rate limit
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .addHeader("X-RateLimit-Remaining", "0")
                .setBody("""{"message":"API rate limit exceeded"}"""),
        )
        val mRateLimit = newManager()
        mRateLimit.checkForUpdateManually()
        awaitCondition { mRateLimit.uiState.value.manualFeedback is ManualCheckFeedback.Failed }
        val rateMsg = (mRateLimit.uiState.value.manualFeedback as ManualCheckFeedback.Failed).message
        assertTrue("Expected rate-limit message, got: $rateMsg", rateMsg.contains("频率受限"))
        assertFalse(mRateLimit.uiState.value.showDialog)

        // 404 Not Found
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
        val m404 = newManager()
        m404.checkForUpdateManually()
        awaitCondition { m404.uiState.value.manualFeedback is ManualCheckFeedback.Failed }
        val msg404 = (m404.uiState.value.manualFeedback as ManualCheckFeedback.Failed).message
        assertTrue(msg404.isNotBlank())
        assertFalse(m404.uiState.value.showDialog)

        // 500 Server error
        server.enqueue(MockResponse().setResponseCode(500).setBody("Internal Server Error"))
        val m500 = newManager()
        m500.checkForUpdateManually()
        awaitCondition { m500.uiState.value.manualFeedback is ManualCheckFeedback.Failed }
        val msg500 = (m500.uiState.value.manualFeedback as ManualCheckFeedback.Failed).message
        assertTrue("Expected HTTP 500 mention, got: $msg500", msg500.contains("500"))
    }

    // -------------------------------------------------------------------------
    // 13-18. Streaming download, SHA-256 verification, caching, cancellation
    // -------------------------------------------------------------------------

    @Test
    fun downloadStreamsProgressVerifiesSha256AndEmitsInstallRequest() = runBlocking {
        val apkBytes = ByteArray(256 * 1024) { idx -> (idx % 251).toByte() }
        val expectedHash = sha256Hex(apkBytes)
        val apkName = "Aether-v2.4.3-arm64-v8a.apk"

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(
                        Triple(apkName, server.url("/dl/$apkName").toString(), apkBytes.size.toLong()),
                        Triple("SHA256SUMS.txt", server.url("/dl/SHA256SUMS.txt").toString(), 128L),
                    ),
                ),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("$expectedHash  $apkName\n"))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(apkBytes))
                .throttleBody(64L * 1024L, 25L, TimeUnit.MILLISECONDS),
        )

        val manager = newManager(currentVersionName = "2.4.2", supportedAbis = listOf("arm64-v8a"))
        val observedPhases = CopyOnWriteArrayList<UpdatePhase>()
        val phaseCollector = launch(Dispatchers.Default) {
            manager.uiState.collect { observedPhases += it.phase }
        }
        val installDeferred = async(Dispatchers.Default) {
            withTimeout(5_000L) { manager.installRequests.first() }
        }

        try {
            manager.checkForUpdateManually()
            awaitCondition { manager.uiState.value.phase is UpdatePhase.Available }

            manager.startDownload()
            awaitCondition { manager.uiState.value.phase is UpdatePhase.ReadyToInstall }

            val emittedFile = installDeferred.await()
            val ready = manager.uiState.value.phase as UpdatePhase.ReadyToInstall
            assertTrue(ready.sha256Verified)
            assertEquals(ready.apkFile, emittedFile)
            assertTrue(emittedFile.isFile)
            assertArrayEquals(apkBytes, emittedFile.readBytes())
            assertFalse(File(updatesDir, "$apkName.tmp").exists())

            val downloadPhases = observedPhases.filterIsInstance<UpdatePhase.Downloading>()
            assertTrue("Expected Downloading progress emissions", downloadPhases.any { it.progress.downloadedBytes > 0L })
            assertTrue(downloadPhases.any { it.progress.totalBytes == apkBytes.size.toLong() })
        } finally {
            phaseCollector.cancel()
        }
    }

    @Test
    fun downloadFailsAndDeletesTempFileOnSha256Mismatch() = runBlocking {
        val apkBytes = ByteArray(64 * 1024) { 0x42 }
        val wrongHash = "f".repeat(64)
        val apkName = "Aether-v2.4.3-arm64-v8a.apk"

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(
                        Triple(apkName, server.url("/dl/$apkName").toString(), apkBytes.size.toLong()),
                        Triple("SHA256SUMS.txt", server.url("/dl/SHA256SUMS.txt").toString(), 128L),
                    ),
                ),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("$wrongHash  $apkName\n"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(apkBytes)))

        val manager = newManager()
        manager.checkForUpdateManually()
        awaitCondition { manager.uiState.value.phase is UpdatePhase.Available }

        manager.startDownload()
        awaitCondition { manager.uiState.value.phase is UpdatePhase.Error }

        val err = manager.uiState.value.phase as UpdatePhase.Error
        assertTrue(err.canRetryDownload)
        assertTrue("Expected SHA-256 mismatch message, got: ${err.message}", err.message.contains("SHA-256"))
        assertFalse(File(updatesDir, "$apkName.tmp").exists())
        assertFalse(File(updatesDir, apkName).exists())
    }

    @Test
    fun downloadFailsClosedWhenChecksumsFetchFailsOrOmitsAsset() = runBlocking {
        val apkName = "Aether-v2.4.3-arm64-v8a.apk"

        // Case A: SHA256SUMS.txt returns 500 -> fails closed BEFORE hitting APK URL
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(
                        Triple(apkName, server.url("/dl/$apkName").toString(), 4096L),
                        Triple("SHA256SUMS.txt", server.url("/dl/SHA256SUMS.txt").toString(), 128L),
                    ),
                ),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(500).setBody("Checksum service error"))

        val managerA = newManager()
        managerA.checkForUpdateManually()
        awaitCondition { managerA.uiState.value.phase is UpdatePhase.Available }

        managerA.startDownload()
        awaitCondition { managerA.uiState.value.phase is UpdatePhase.Error }
        assertTrue((managerA.uiState.value.phase as UpdatePhase.Error).canRetryDownload)
        assertEquals(2, server.requestCount) // Only release JSON + SHA256SUMS.txt

        // Case B: SHA256SUMS.txt succeeds but omits selected APK entry -> fails closed BEFORE hitting APK URL
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(
                        Triple(apkName, server.url("/dl/$apkName").toString(), 4096L),
                        Triple("SHA256SUMS.txt", server.url("/dl/SHA256SUMS.txt").toString(), 128L),
                    ),
                ),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("${"a".repeat(64)}  Aether-v2.4.3-other.apk\n"))

        val managerB = newManager()
        managerB.checkForUpdateManually()
        awaitCondition { managerB.uiState.value.phase is UpdatePhase.Available }

        managerB.startDownload()
        awaitCondition { managerB.uiState.value.phase is UpdatePhase.Error }
        assertTrue((managerB.uiState.value.phase as UpdatePhase.Error).canRetryDownload)
        assertEquals(4, server.requestCount) // +2 requests only, APK download never attempted
    }

    @Test
    fun downloadSucceedsWithoutChecksumsAssetAsUnverified() = runBlocking {
        val apkBytes = ByteArray(32 * 1024) { 0x19 }
        val apkName = "Aether-v2.4.3-arm64-v8a.apk"

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(
                        Triple(apkName, server.url("/dl/$apkName").toString(), apkBytes.size.toLong()),
                    ),
                ),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(apkBytes)))

        val manager = newManager()
        val installDeferred = async(Dispatchers.Default) {
            withTimeout(5_000L) { manager.installRequests.first() }
        }
        manager.checkForUpdateManually()
        awaitCondition { manager.uiState.value.phase is UpdatePhase.Available }

        manager.startDownload()
        awaitCondition { manager.uiState.value.phase is UpdatePhase.ReadyToInstall }

        val ready = manager.uiState.value.phase as UpdatePhase.ReadyToInstall
        assertFalse(ready.sha256Verified)
        assertEquals(ready.apkFile, installDeferred.await())
        assertArrayEquals(apkBytes, ready.apkFile.readBytes())
    }

    @Test
    fun downloadReusesValidCachedApkWithoutRedownloading() = runBlocking {
        val apkBytes = ByteArray(48 * 1024) { idx -> (idx * 7).toByte() }
        val expectedHash = sha256Hex(apkBytes)
        val apkName = "Aether-v2.4.3-arm64-v8a.apk"

        val cachedApk = File(updatesDir, apkName).apply { writeBytes(apkBytes) }
        val staleOldApk = File(updatesDir, "Aether-v2.4.1-arm64-v8a.apk").apply { writeText("stale") }

        // Only enqueue metadata + checksums; NO APK response!
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(
                        Triple(apkName, server.url("/dl/$apkName").toString(), apkBytes.size.toLong()),
                        Triple("SHA256SUMS.txt", server.url("/dl/SHA256SUMS.txt").toString(), 128L),
                    ),
                ),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("$expectedHash  $apkName\n"))

        val manager = newManager()
        val installDeferred = async(Dispatchers.Default) {
            withTimeout(5_000L) { manager.installRequests.first() }
        }
        manager.checkForUpdateManually()
        awaitCondition { manager.uiState.value.phase is UpdatePhase.Available }

        manager.startDownload()
        awaitCondition { manager.uiState.value.phase is UpdatePhase.ReadyToInstall }

        val ready = manager.uiState.value.phase as UpdatePhase.ReadyToInstall
        assertTrue(ready.sha256Verified)
        assertEquals(cachedApk.canonicalPath, ready.apkFile.canonicalPath)
        assertEquals(cachedApk.canonicalPath, installDeferred.await().canonicalPath)
        assertFalse(staleOldApk.exists())
        assertEquals(2, server.requestCount) // Proves APK was NOT re-downloaded
    }

    @Test
    fun cancelDownloadAbortsInFlightStreamDeletesTmpAndReturnsToAvailable() = runBlocking {
        val largeApk = ByteArray(512 * 1024) { 0x5A }
        val apkName = "Aether-v2.4.3-arm64-v8a.apk"

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(
                        Triple(apkName, server.url("/dl/$apkName").toString(), largeApk.size.toLong()),
                    ),
                ),
            ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(largeApk))
                .throttleBody(16_384L, 200L, TimeUnit.MILLISECONDS),
        )

        val manager = newManager()
        manager.checkForUpdateManually()
        awaitCondition { manager.uiState.value.phase is UpdatePhase.Available }

        manager.startDownload()
        awaitCondition {
            val phase = manager.uiState.value.phase
            phase is UpdatePhase.Downloading && phase.progress.downloadedBytes > 0L
        }

        manager.cancelDownload()

        assertTrue(manager.uiState.value.phase is UpdatePhase.Available)
        awaitCondition {
            updatesDir.listFiles().orEmpty().none {
                it.name.endsWith(".tmp") || it.name.endsWith(".apk")
            }
        }
        // Ensure cancellation IOException never flips state to Error after settling
        delay(100L)
        assertTrue(manager.uiState.value.phase is UpdatePhase.Available)
        assertFalse(File(updatesDir, "$apkName.tmp").exists())
        assertFalse(File(updatesDir, apkName).exists())
    }

    // -------------------------------------------------------------------------
    // 19-20. Launch auto-check, single-flight coalescing & install permission
    // -------------------------------------------------------------------------

    @Test
    fun launchCheckRespectsAutoToggleRunsOnceAndSwallowsErrorsSilently() = runBlocking {
        // 1. Auto-check disabled -> 0 HTTP requests
        val disabledManager = newManager(autoCheckEnabled = { false }, launchDelayMs = 0L)
        disabledManager.checkForUpdateOnLaunch()
        delay(80L)
        assertEquals(0, server.requestCount)
        assertEquals(UpdatePhase.Idle, disabledManager.uiState.value.phase)
        assertFalse(disabledManager.uiState.value.showDialog)

        // 2. Auto-check enabled, called twice -> strictly 1 request; HTTP 500 swallowed silently
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val failingLaunchManager = newManager(autoCheckEnabled = { true }, launchDelayMs = 0L)
        failingLaunchManager.checkForUpdateOnLaunch()
        failingLaunchManager.checkForUpdateOnLaunch()
        awaitCondition { server.requestCount == 1 }
        delay(80L)
        assertEquals(1, server.requestCount)
        assertEquals(UpdatePhase.Idle, failingLaunchManager.uiState.value.phase)
        assertFalse(failingLaunchManager.uiState.value.showDialog)
        assertEquals(ManualCheckFeedback.None, failingLaunchManager.uiState.value.manualFeedback)

        // 3. Auto-check enabled, newer release -> opens dialog automatically
        server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson(tagName = "v2.4.4")))
        val successLaunchManager = newManager(autoCheckEnabled = { true }, launchDelayMs = 0L)
        successLaunchManager.checkForUpdateOnLaunch()
        awaitCondition { successLaunchManager.uiState.value.phase is UpdatePhase.Available }
        assertTrue(successLaunchManager.uiState.value.showDialog)
        assertEquals("v2.4.4", (successLaunchManager.uiState.value.phase as UpdatePhase.Available).info.tagName)
    }

    @Test
    fun singleFlightCoalescingPromotesLaunchCheckAndInstallPermissionFlowWorks() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson(tagName = "v2.4.5")))

        val manager = newManager(
            currentVersionName = "2.4.2",
            autoCheckEnabled = { true },
            launchDelayMs = 5_000L,
            scope = backgroundScope,
        )

        // Launch check sleeps on 5s delay -> no request yet
        manager.checkForUpdateOnLaunch()
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(0, server.requestCount)

        // Manual check coalesces with & wakes up the pending launch check immediately
        manager.checkForUpdateManually()
        runCurrent()

        awaitCondition { manager.uiState.value.phase is UpdatePhase.Available }
        assertEquals(1, server.requestCount)
        assertEquals(ManualCheckFeedback.UpdateFound("v2.4.5"), manager.uiState.value.manualFeedback)
        assertTrue(manager.uiState.value.showDialog)

        // Permission flow + manual check re-opening dialog without hitting network
        val info = (manager.uiState.value.phase as UpdatePhase.Available).info
        val dummyApk = File(updatesDir, "Aether-v2.4.5-arm64-v8a.apk").apply { writeBytes(ByteArray(1024) { 1 }) }

        manager.onInstallPermissionRequired(info, dummyApk, sha256Verified = true)
        val awaiting = manager.uiState.value.phase as UpdatePhase.AwaitingInstallPermission
        assertFalse(awaiting.permissionDenied)
        assertTrue(manager.uiState.value.showDialog)

        manager.onInstallPermissionResult(granted = false)
        assertTrue((manager.uiState.value.phase as UpdatePhase.AwaitingInstallPermission).permissionDenied)

        manager.dismissDialog()
        assertFalse(manager.uiState.value.showDialog)
        manager.checkForUpdateManually()
        assertTrue(manager.uiState.value.showDialog)
        assertEquals(1, server.requestCount) // Did not send a duplicate check while awaiting install permission

        val installDeferred = async(Dispatchers.Default) {
            withTimeout(5_000L) { manager.installRequests.first() }
        }
        manager.onInstallPermissionResult(granted = true)
        val ready = manager.uiState.value.phase as UpdatePhase.ReadyToInstall
        assertTrue(ready.sha256Verified)
        assertEquals(dummyApk, installDeferred.await())
    }

    // -------------------------------------------------------------------------
    // 21-26. QA hardening tests
    // -------------------------------------------------------------------------

    @Test
    fun cancelThenImmediateRestartDownloadCompletesCleanly() = runBlocking {
        val throttledApk = ByteArray(512 * 1024) { 0x11 }
        val finalApk = ByteArray(64 * 1024) { idx -> (idx % 199).toByte() }
        val finalHash = sha256Hex(finalApk)
        val apkName = "Aether-v2.4.3-arm64-v8a.apk"

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(
                        Triple(apkName, server.url("/dl/$apkName").toString(), finalApk.size.toLong()),
                        Triple("SHA256SUMS.txt", server.url("/dl/SHA256SUMS.txt").toString(), 128L),
                    ),
                ),
            ),
        )
        // Download #1: checksums + slow throttled stream that will be cancelled
        server.enqueue(MockResponse().setResponseCode(200).setBody("$finalHash  $apkName\n"))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(throttledApk))
                .throttleBody(16_384L, 200L, TimeUnit.MILLISECONDS),
        )
        // Download #2: checksums + complete valid APK
        server.enqueue(MockResponse().setResponseCode(200).setBody("$finalHash  $apkName\n"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(finalApk)))

        val manager = newManager()
        manager.checkForUpdateManually()
        awaitCondition { manager.uiState.value.phase is UpdatePhase.Available }

        manager.startDownload()
        awaitCondition {
            val phase = manager.uiState.value.phase
            phase is UpdatePhase.Downloading && phase.progress.downloadedBytes > 0L
        }

        // Cancel and immediately restart without waiting
        manager.cancelDownload()
        manager.startDownload()

        awaitCondition { manager.uiState.value.phase is UpdatePhase.ReadyToInstall }
        val ready = manager.uiState.value.phase as UpdatePhase.ReadyToInstall
        assertTrue(ready.sha256Verified)
        assertTrue(manager.uiState.value.showDialog)
        assertArrayEquals(finalApk, ready.apkFile.readBytes())
        assertFalse(File(updatesDir, "$apkName.tmp").exists())
    }

    @Test
    fun dismissDialogDuringActiveDownloadCompletesAndReopensDialogOnReady() = runBlocking {
        val apkBytes = ByteArray(128 * 1024) { idx -> (idx % 233).toByte() }
        val expectedHash = sha256Hex(apkBytes)
        val apkName = "Aether-v2.4.3-arm64-v8a.apk"

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(
                        Triple(apkName, server.url("/dl/$apkName").toString(), apkBytes.size.toLong()),
                        Triple("SHA256SUMS.txt", server.url("/dl/SHA256SUMS.txt").toString(), 128L),
                    ),
                ),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("$expectedHash  $apkName\n"))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(apkBytes))
                .throttleBody(32L * 1024L, 50L, TimeUnit.MILLISECONDS),
        )

        val manager = newManager()
        manager.checkForUpdateManually()
        awaitCondition { manager.uiState.value.phase is UpdatePhase.Available }

        manager.startDownload()
        awaitCondition {
            val phase = manager.uiState.value.phase
            phase is UpdatePhase.Downloading && phase.progress.downloadedBytes > 0L
        }

        // User chooses "后台继续"
        manager.dismissDialog()
        assertFalse(manager.uiState.value.showDialog)

        // Download finishes in background -> ReadyToInstall + showDialog == true + buffered install request
        awaitCondition { manager.uiState.value.phase is UpdatePhase.ReadyToInstall }
        val state = manager.uiState.value
        val ready = state.phase as UpdatePhase.ReadyToInstall
        assertTrue("Dialog should re-open when background download becomes ready", state.showDialog)
        assertTrue(ready.sha256Verified)

        val emittedFile = withContext(Dispatchers.Default) {
            withTimeout(2_000L) { manager.installRequests.first() }
        }
        assertEquals(ready.apkFile, emittedFile)
        assertArrayEquals(apkBytes, emittedFile.readBytes())
    }

    @Test
    fun downloadRejectsZeroByteAndTruncatedContentLengthResponses() = runBlocking {
        val apkName = "Aether-v2.4.3-arm64-v8a.apk"

        // Case A: 0-byte APK response
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(Triple(apkName, server.url("/dl/empty.apk").toString(), 1024L)),
                ),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(""))

        val managerEmpty = newManager()
        managerEmpty.checkForUpdateManually()
        awaitCondition { managerEmpty.uiState.value.phase is UpdatePhase.Available }

        managerEmpty.startDownload()
        awaitCondition { managerEmpty.uiState.value.phase is UpdatePhase.Error }
        assertTrue((managerEmpty.uiState.value.phase as UpdatePhase.Error).canRetryDownload)
        assertFalse(File(updatesDir, apkName).exists())
        assertFalse(File(updatesDir, "$apkName.tmp").exists())

        // Case B: Truncated Content-Length response (header declares 65536 bytes, body cuts off at 4096 bytes)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(Triple(apkName, server.url("/dl/truncated.apk").toString(), 65_536L)),
                ),
            ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(ByteArray(4096) { 0x33 }))
                .setHeader("Content-Length", "65536")
                .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END),
        )

        val managerTrunc = newManager()
        managerTrunc.checkForUpdateManually()
        awaitCondition { managerTrunc.uiState.value.phase is UpdatePhase.Available }

        managerTrunc.startDownload()
        awaitCondition { managerTrunc.uiState.value.phase is UpdatePhase.Error }
        assertTrue((managerTrunc.uiState.value.phase as UpdatePhase.Error).canRetryDownload)
        assertFalse(File(updatesDir, apkName).exists())
        assertFalse(File(updatesDir, "$apkName.tmp").exists())
    }

    @Test
    fun manualCheckWithMalformedReleaseUrlFailsGracefullyWithoutThrowing() = runBlocking {
        val manager = newManager(latestReleaseUrl = "not a valid url://???")
        manager.checkForUpdateManually()

        awaitCondition { manager.uiState.value.manualFeedback is ManualCheckFeedback.Failed }
        val state = manager.uiState.value
        assertEquals(UpdatePhase.Idle, state.phase)
        assertFalse(state.showDialog)
        val msg = (state.manualFeedback as ManualCheckFeedback.Failed).message
        assertTrue(msg.isNotBlank())
    }

    @Test
    fun incompatibleAbiOnlyAndUnsignedOnlyReleasesBlockDirectDownload() = runBlocking {
        // Pure unit check: only x86_64 and armeabi-v7a on an arm64-v8a-only device -> null (no wrong-ABI download)
        val wrongAbiAssets = listOf(
            GitHubAssetDto(name = "Aether-v2.4.3-x86_64.apk", browserDownloadUrl = "https://example.com/x64.apk", size = 9_000_000),
            GitHubAssetDto(name = "Aether-v2.4.3-armeabi-v7a.apk", browserDownloadUrl = "https://example.com/v7a.apk", size = 8_000_000),
        )
        assertNull(
            AppUpdateManager.selectBestApkAsset(
                tagName = "v2.4.3",
                assets = wrongAbiAssets,
                supportedAbis = listOf("arm64-v8a"),
            ),
        )

        // End-to-end check: incompatible-ABI-only release -> apkAsset == null & startDownload refuses
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(
                        Triple("Aether-v2.4.3-x86_64.apk", server.url("/dl/x64.apk").toString(), 9_000_000L),
                    ),
                ),
            ),
        )
        val managerWrongAbi = newManager(supportedAbis = listOf("arm64-v8a"))
        managerWrongAbi.checkForUpdateManually()
        awaitCondition { managerWrongAbi.uiState.value.phase is UpdatePhase.Available }
        assertNull((managerWrongAbi.uiState.value.phase as UpdatePhase.Available).info.apkAsset)

        managerWrongAbi.startDownload()
        val wrongAbiErr = managerWrongAbi.uiState.value.phase as UpdatePhase.Error
        assertFalse(wrongAbiErr.canRetryDownload)
        assertEquals(1, server.requestCount)

        // End-to-end check: unsigned-only release -> isUnsigned == true & startDownload refuses with canRetryDownload = false
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(
                        Triple("Aether-v2.4.3-arm64-v8a-unsigned.apk", server.url("/dl/unsigned.apk").toString(), 9_000_000L),
                    ),
                ),
            ),
        )
        val managerUnsigned = newManager(supportedAbis = listOf("arm64-v8a"))
        managerUnsigned.checkForUpdateManually()
        awaitCondition { managerUnsigned.uiState.value.phase is UpdatePhase.Available }
        assertEquals(true, (managerUnsigned.uiState.value.phase as UpdatePhase.Available).info.apkAsset?.isUnsigned)

        managerUnsigned.startDownload()
        val unsignedErr = managerUnsigned.uiState.value.phase as UpdatePhase.Error
        assertFalse(unsignedErr.canRetryDownload)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun downloadRejectsOversizedChunkedChecksumsFile() = runBlocking {
        val apkName = "Aether-v2.4.3-arm64-v8a.apk"
        val oversizedBody = ByteArray(300 * 1024) { 'a'.code.toByte() } // > 256 KiB cap

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                releaseJson(
                    tagName = "v2.4.3",
                    assets = listOf(
                        Triple(apkName, server.url("/dl/$apkName").toString(), 4096L),
                        Triple("SHA256SUMS.txt", server.url("/dl/SHA256SUMS.txt").toString(), 128L),
                    ),
                ),
            ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setChunkedBody(Buffer().write(oversizedBody), 8192),
        )

        val manager = newManager()
        manager.checkForUpdateManually()
        awaitCondition { manager.uiState.value.phase is UpdatePhase.Available }

        manager.startDownload()
        awaitCondition { manager.uiState.value.phase is UpdatePhase.Error }
        assertTrue((manager.uiState.value.phase as UpdatePhase.Error).canRetryDownload)
        assertEquals(2, server.requestCount) // Failed closed before downloading APK
    }
}
