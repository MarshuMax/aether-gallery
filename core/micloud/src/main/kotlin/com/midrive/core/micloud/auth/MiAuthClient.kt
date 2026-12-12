package com.midrive.core.micloud.auth

import com.midrive.core.micloud.internal.MiJson
import com.midrive.core.micloud.internal.buildUrl
import com.midrive.core.micloud.internal.executeCancellable
import com.midrive.core.micloud.internal.executeWithRetry
import com.midrive.core.micloud.internal.executeWithSafeRedirects
import com.midrive.core.micloud.internal.idOrNull
import com.midrive.core.micloud.internal.intOrNull
import com.midrive.core.micloud.internal.isTrustedAccountUrl
import com.midrive.core.micloud.internal.objectOrNull
import com.midrive.core.micloud.internal.parseSafeHttpUrl
import com.midrive.core.micloud.internal.parseValidSetCookies
import com.midrive.core.micloud.internal.shouldAttachMiCookies
import com.midrive.core.micloud.internal.stringOrNull
import com.midrive.core.micloud.model.CloudException
import com.midrive.core.micloud.model.LoginBootstrapParams
import com.midrive.core.micloud.model.MiAuthSession
import com.midrive.core.micloud.model.QrLoginChallenge
import com.midrive.core.micloud.model.SmsChallengeResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Handles Xiaomi Account & MiCloud authentication flows per live-verified API spec §2:
 * - QR code login (primary recommended flow)
 * - SMS ticket login (with AES-128-CBC + RSA PKCS1v1.5 EUI encryption)
 * - Silent session recovery via long-lived `passToken` (~30-day rolling TTL)
 * - 5-minute `serviceToken` keep-alive renewal via `/status/lite/setting`
 *
 * Security invariant: never logs or embeds `passToken` or `serviceToken` in error messages.
 */
class MiAuthClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val iMiBaseUrl: String = "https://i.mi.com",
    private val accountBaseUrl: String = "https://account.xiaomi.com",
) {

    private companion object {
        const val QR_LONG_POLL_READ_TIMEOUT_SEC = 320L
        const val DEFAULT_SID = "i.mi.com"
        const val LOCALE_ZH_CN = "zh_CN"
        const val FOLLOW_UP_URL = "https://i.mi.com/"
        const val CODE_QR_EXPIRED = 70031
    }

    private data class RefreshKey(
        val op: String,
        val userId: String,
        val token: String,
    )

    private val refreshLock = Any()
    private val inFlightRefreshes = HashMap<RefreshKey, kotlinx.coroutines.CompletableDeferred<MiAuthSession>>()

    private suspend fun singleFlightRefresh(
        key: RefreshKey,
        block: suspend () -> MiAuthSession,
    ): MiAuthSession {
        var isOwner = false
        val deferred = synchronized(refreshLock) {
            val existing = inFlightRefreshes[key]
            if (existing != null) {
                existing
            } else {
                isOwner = true
                kotlinx.coroutines.CompletableDeferred<MiAuthSession>().also {
                    inFlightRefreshes[key] = it
                }
            }
        }
        if (!isOwner) {
            return deferred.await()
        }
        return try {
            val res = block()
            deferred.complete(res)
            res
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            synchronized(refreshLock) {
                if (inFlightRefreshes[key] === deferred) {
                    inFlightRefreshes.remove(key)
                }
            }
        }
    }

    private val noRedirectClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val longPollClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .readTimeout(QR_LONG_POLL_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Initiates a Xiaomi Account QR code login challenge (spec §2.4 + §2.5 steps 1-2).
     */
    suspend fun createQrLoginChallenge(
        deviceId: String,
        deviceFingerprint: String,
    ): QrLoginChallenge {
        val bootstrap = fetchBootstrapParams()
        val url = buildUrl(accountBaseUrl, "longPolling/loginUrl")
            .addQueryParameter("_locale", LOCALE_ZH_CN)
            .addQueryParameter("_group", "DEFAULT")
            .addQueryParameter("sid", bootstrap.sid)
            .addQueryParameter("qs", bootstrap.qs)
            .addQueryParameter("callback", bootstrap.callback)
            .addQueryParameter("_sign", bootstrap.sign)
            .addQueryParameter("serviceParam", bootstrap.serviceParam)
            .addQueryParameter("showActiveX", "false")
            .addQueryParameter("theme", "")
            .addQueryParameter("needTheme", "false")
            .addQueryParameter("bizDeviceType", "")
            .addQueryParameter("_hasLogo", "false")
            .addQueryParameter("_qrsize", "240")
            .addQueryParameter("_dc", System.currentTimeMillis().toString())
            .addQueryParameter("deviceFingerprint", deviceFingerprint)
            .build()

        val request = Request.Builder()
            .url(url)
            .header("Cookie", deviceCookieHeader(deviceId))
            .header("X-Requested-With", "XMLHttpRequest")
            .get()
            .build()

        val json = executeWithRetry(maxAttempts = 3, isIdempotent = true) { attempt ->
            val req = if (attempt > 0) request.newBuilder().header("Connection", "close").build() else request
            noRedirectClient.newCall(req).executeCancellable { response ->
                if (!response.isSuccessful) {
                    throw CloudException.ApiError(response.code, "获取登录二维码失败 (HTTP ${response.code})")
                }
                MiJson.parseObject(response.body?.string().orEmpty())
            }
        }

        val code = json.intOrNull("code") ?: -1
        if (code != 0) {
            val desc = json.stringOrNull("desc")
                ?: json.stringOrNull("description")
                ?: "获取登录二维码失败 (code=$code)"
            throw CloudException.ApiError(code, desc)
        }

        val qrContentUrl = json.stringOrNull("loginUrl")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.ApiError(-1, "二维码响应缺少 loginUrl")
        val longPollUrl = json.stringOrNull("lp")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.ApiError(-1, "二维码响应缺少 lp 长轮询地址")
        val parsedLp = parseSafeHttpUrl(longPollUrl, "二维码长轮询地址")
        if (!isTrustedAccountUrl(parsedLp, accountBaseUrl) && !shouldAttachMiCookies(parsedLp, iMiBaseUrl)) {
            throw CloudException.ApiError(-1, "二维码长轮询地址不受信任，已拦截")
        }
        val timeoutSec = json.intOrNull("timeout") ?: 300

        return QrLoginChallenge(
            qrContentUrl = qrContentUrl,
            longPollUrl = longPollUrl,
            timeoutSec = timeoutSec,
        )
    }

    /**
     * Long-polls [challenge.longPollUrl] (up to 320s read timeout) until the user confirms on mobile,
     * then exchanges the returned STS `location` for `serviceToken` + `userId` (spec §2.5 steps 4-5).
     */
    suspend fun pollQrLogin(
        challenge: QrLoginChallenge,
        deviceId: String,
        deviceFingerprint: String,
    ): MiAuthSession {
        val safeLpUrl = parseSafeHttpUrl(challenge.longPollUrl, "二维码长轮询地址")
        if (!isTrustedAccountUrl(safeLpUrl, accountBaseUrl) && !shouldAttachMiCookies(safeLpUrl, iMiBaseUrl)) {
            throw CloudException.Unauthorized("二维码长轮询地址不受信任，已拦截")
        }

        val request = Request.Builder()
            .url(safeLpUrl)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Origin", "https://account.xiaomi.com")
            .header("Cookie", deviceCookieHeader(deviceId))
            .get()
            .build()

        val (json, cookies) = longPollClient.newCall(request).executeCancellable { response ->
            if (!response.isSuccessful) {
                throw CloudException.ApiError(response.code, "二维码轮询失败 (HTTP ${response.code})")
            }
            val parsed = MiJson.parseObject(response.body?.string().orEmpty())
            parsed to parseValidSetCookies(response.headers("Set-Cookie"))
        }

        val code = json.intOrNull("code") ?: -1
        if (code == CODE_QR_EXPIRED) {
            throw CloudException.ApiError(CODE_QR_EXPIRED, "二维码已过期，请刷新重试")
        }
        if (code != 0) {
            val desc = json.stringOrNull("desc")
                ?: json.stringOrNull("description")
                ?: "二维码登录失败 (code=$code)"
            throw CloudException.ApiError(code, desc)
        }

        val securityStatus = json.intOrNull("securityStatus") ?: -1
        if (securityStatus != 0) {
            val notificationUrl = json.stringOrNull("notificationUrl")?.takeIf { it.isNotBlank() }
            if (notificationUrl != null) {
                throw CloudException.VerificationRequired(notificationUrl)
            }
            throw CloudException.ApiError(securityStatus, "登录安全校验未通过 (securityStatus=$securityStatus)")
        }

        val location = json.stringOrNull("location")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.ApiError(-1, "二维码登录响应缺少 STS 跳转地址")
        val passToken = json.stringOrNull("passToken")?.takeIf { it.isNotBlank() }
            ?: cookies["passToken"]
        val userId = json.idOrNull("userId")?.takeIf { it.isNotBlank() }
            ?: cookies["userId"]

        return exchangeStsLocation(
            location = location,
            passToken = passToken,
            fallbackUserId = userId,
            deviceId = deviceId,
            deviceFingerprint = deviceFingerprint,
        )
    }

    /**
     * Fetches login bootstrap parameters and sends a Xiaomi SMS verification ticket
     * using AES-128-CBC encrypted phone + RSA-PKCS1v1.5 `eui` header (spec §2.6 steps 1-2 & §2.7).
     */
    suspend fun sendSmsCode(
        phone11: String,
        deviceId: String,
        deviceFingerprint: String,
    ): Pair<LoginBootstrapParams, SmsChallengeResult> {
        if (phone11.isBlank()) {
            throw CloudException.InvalidParams("手机号不能为空", 10008)
        }

        val bootstrap = fetchBootstrapParams()
        val (encryptedUser, euiHeader) = MiAuthCrypto.encryptPhoneForSms(phone11)

        val formBody = FormBody.Builder(Charsets.UTF_8)
            .add("sid", bootstrap.sid)
            .add("user", encryptedUser)
            .add("captCode", "")
            .build()

        val url = buildUrl(accountBaseUrl, "pass/sendServiceLoginTicket").build()
        val request = Request.Builder()
            .url(url)
            .header("eui", euiHeader)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Cookie", deviceCookieHeader(deviceId))
            .post(formBody)
            .build()

        val json = noRedirectClient.newCall(request).executeCancellable { response ->
            if (!response.isSuccessful) {
                throw CloudException.ApiError(response.code, "发送短信验证码失败 (HTTP ${response.code})")
            }
            MiJson.parseObject(response.body?.string().orEmpty())
        }

        val code = json.intOrNull("code") ?: -1
        val captchaUrl = json.stringOrNull("captchaUrl")?.takeIf { it.isNotBlank() }
        val data = json.objectOrNull("data")

        if (code != 0) {
            if (captchaUrl != null) {
                return bootstrap to SmsChallengeResult(
                    codeLength = data?.intOrNull("vCodeLen") ?: 6,
                    cooldownSec = data?.intOrNull("wt") ?: 0,
                    captchaUrl = captchaUrl,
                )
            }
            val desc = json.stringOrNull("desc")
                ?: json.stringOrNull("description")
                ?: "发送短信验证码失败 (code=$code)"
            throw CloudException.ApiError(code, desc)
        }

        val codeLength = data?.intOrNull("vCodeLen") ?: 6
        val cooldownSec = data?.intOrNull("wt") ?: 60
        return bootstrap to SmsChallengeResult(
            codeLength = codeLength,
            cooldownSec = cooldownSec,
            captchaUrl = captchaUrl,
        )
    }

    /**
     * Completes SMS ticket login: pre-checks `/pass/phoneInfo` (`data.status == 2`),
     * authenticates via `/pass/serviceLoginTicketAuth` with plaintext phone (no `eui`),
     * and exchanges STS `location` for `MiAuthSession` (spec §2.6 steps 3-5).
     */
    suspend fun verifySmsCode(
        phone11: String,
        code: String,
        bootstrap: LoginBootstrapParams,
        deviceId: String,
        deviceFingerprint: String,
    ): MiAuthSession {
        if (phone11.isBlank() || code.isBlank()) {
            throw CloudException.InvalidParams("手机号和验证码不能为空", 10008)
        }

        // Step 3: Pre-check via /pass/phoneInfo (plaintext phone, no eui)
        val phoneInfoForm = FormBody.Builder(Charsets.UTF_8)
            .add("sid", bootstrap.sid)
            .add("user", phone11)
            .add("ticket", code)
            .add("policyName", "miaccount")
            .build()

        val phoneInfoRequest = Request.Builder()
            .url(buildUrl(accountBaseUrl, "pass/phoneInfo").build())
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Cookie", deviceCookieHeader(deviceId))
            .post(phoneInfoForm)
            .build()

        val phoneInfoJson = noRedirectClient.newCall(phoneInfoRequest).executeCancellable { response ->
            if (!response.isSuccessful) {
                throw CloudException.ApiError(response.code, "验证码预检失败 (HTTP ${response.code})")
            }
            MiJson.parseObject(response.body?.string().orEmpty())
        }

        val phoneInfoCode = phoneInfoJson.intOrNull("code") ?: -1
        if (phoneInfoCode != 0) {
            val notificationUrl = phoneInfoJson.stringOrNull("notificationUrl")?.takeIf { it.isNotBlank() }
            if (notificationUrl != null) {
                throw CloudException.VerificationRequired(notificationUrl)
            }
            val desc = phoneInfoJson.stringOrNull("desc")
                ?: phoneInfoJson.stringOrNull("description")
                ?: "短信验证码校验失败 (code=$phoneInfoCode)"
            throw CloudException.ApiError(phoneInfoCode, desc)
        }

        val phoneInfoData = phoneInfoJson.objectOrNull("data")
        val accountStatus = phoneInfoData?.intOrNull("status")
        if (accountStatus != 2) {
            val notificationUrl = phoneInfoJson.stringOrNull("notificationUrl")?.takeIf { it.isNotBlank() }
                ?: phoneInfoData?.stringOrNull("notificationUrl")?.takeIf { it.isNotBlank() }
            if (notificationUrl != null) {
                throw CloudException.VerificationRequired(notificationUrl)
            }
            throw CloudException.ApiError(
                accountStatus ?: -1,
                "手机号未绑定有效小米账号或验证码无效 (status=${accountStatus ?: "unknown"})",
            )
        }

        // Step 4: Ticket auth via /pass/serviceLoginTicketAuth (plaintext phone, no eui/policyName/captCode)
        val authForm = FormBody.Builder(Charsets.UTF_8)
            .add("user", phone11)
            .add("ticket", code)
            .add("_json", "true")
            .add("_locale", LOCALE_ZH_CN)
            .add("callback", bootstrap.callback)
            .add("sid", bootstrap.sid)
            .add("deviceFingerprint", deviceFingerprint)
            .add("qs", bootstrap.qs)
            .add("_sign", bootstrap.sign)
            .add("serviceParam", bootstrap.serviceParam)
            .build()

        val authRequest = Request.Builder()
            .url(buildUrl(accountBaseUrl, "pass/serviceLoginTicketAuth").build())
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Cookie", deviceCookieHeader(deviceId))
            .post(authForm)
            .build()

        val (authJson, authCookies) = noRedirectClient.newCall(authRequest).executeCancellable { response ->
            if (!response.isSuccessful) {
                throw CloudException.ApiError(response.code, "短信登录请求失败 (HTTP ${response.code})")
            }
            val parsed = MiJson.parseObject(response.body?.string().orEmpty())
            parsed to parseValidSetCookies(response.headers("Set-Cookie"))
        }

        val authCode = authJson.intOrNull("code") ?: -1
        val securityStatus = authJson.intOrNull("securityStatus") ?: -1
        if (authCode != 0 || securityStatus != 0) {
            val notificationUrl = authJson.stringOrNull("notificationUrl")?.takeIf { it.isNotBlank() }
            if (notificationUrl != null) {
                throw CloudException.VerificationRequired(notificationUrl)
            }
            val desc = authJson.stringOrNull("desc")
                ?: authJson.stringOrNull("description")
                ?: "短信登录失败 (code=$authCode, securityStatus=$securityStatus)"
            throw CloudException.ApiError(authCode, desc)
        }

        val location = authJson.stringOrNull("location")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.ApiError(-1, "短信登录响应缺少 STS 跳转地址")
        val passToken = authCookies["passToken"]
            ?: authJson.stringOrNull("passToken")?.takeIf { it.isNotBlank() }
        val userId = authCookies["userId"]
            ?: authJson.idOrNull("userId")?.takeIf { it.isNotBlank() }

        // Step 5: Exchange STS location for i.mi.com cookies
        return exchangeStsLocation(
            location = location,
            passToken = passToken,
            fallbackUserId = userId,
            deviceId = deviceId,
            deviceFingerprint = deviceFingerprint,
        )
    }

    /**
     * Silently recovers a fresh `serviceToken` using the long-lived `passToken` + `userId` (spec §2.3).
     * Serialized via [refreshMutex] so concurrent Rust + OkHttp fallback callers share one refresh.
     */
    suspend fun refreshSessionWithPassToken(session: MiAuthSession): MiAuthSession =
        singleFlightRefresh(RefreshKey("passToken", session.userId, session.serviceToken)) {
            val passToken = session.passToken?.takeIf { it.isNotBlank() }
                ?: throw CloudException.Unauthorized("缺少长期凭据 passToken，请重新登录")
            if (session.userId.isBlank()) {
                throw CloudException.Unauthorized("缺少 userId，无法恢复会话")
            }

            val loginUrl = fetchLoginUrl()
            val jsonLoginUrl = parseSafeHttpUrl(loginUrl, "小米账号登录刷新地址").newBuilder()
                .addQueryParameter("_json", "true")
                .build()
            if (!isTrustedAccountUrl(jsonLoginUrl, accountBaseUrl) &&
                !shouldAttachMiCookies(jsonLoginUrl, iMiBaseUrl)
            ) {
                throw CloudException.Unauthorized("登录刷新地址不受信任，已拦截 passToken 传输")
            }

            val cookieHeader = buildString {
                append("passToken=").append(passToken)
                append("; userId=").append(session.userId)
                if (session.deviceId.isNotBlank()) {
                    append("; deviceId=").append(session.deviceId)
                }
                append("; pass_ua=web")
            }

            val request = Request.Builder()
                .url(jsonLoginUrl)
                .header("Cookie", cookieHeader)
                .get()
                .build()

            // Strictly never follow cross-host redirects while passToken Cookie is attached.
            val (json, step2Cookies) = executeWithRetry(maxAttempts = 3, isIdempotent = true) { attempt ->
                val req = if (attempt > 0) request.newBuilder().header("Connection", "close").build() else request
                noRedirectClient.newCall(req).executeCancellable { response ->
                    if (!response.isSuccessful) {
                        throw CloudException.Unauthorized("passToken 刷新失败 (HTTP ${response.code})")
                    }
                    val parsed = MiJson.parseObject(response.body?.string().orEmpty())
                    parsed to parseValidSetCookies(response.headers("Set-Cookie"))
                }
            }

            val code = json.intOrNull("code") ?: -1
            val securityStatus = json.intOrNull("securityStatus") ?: -1
            if (code != 0 || securityStatus != 0) {
                val notificationUrl = json.stringOrNull("notificationUrl")?.takeIf { it.isNotBlank() }
                if (code == 0 && notificationUrl != null) {
                    throw CloudException.VerificationRequired(notificationUrl)
                }
                throw CloudException.Unauthorized(
                    "passToken 会话恢复失败 (code=$code, securityStatus=$securityStatus)，请重新登录",
                )
            }

            val location = json.stringOrNull("location")?.takeIf { it.isNotBlank() }
                ?: throw CloudException.Unauthorized("passToken 恢复响应缺少 STS 跳转地址")

            val resolvedPassToken = step2Cookies["passToken"] ?: passToken
            val fallbackUserId = json.idOrNull("userId")?.takeIf { it.isNotBlank() } ?: session.userId

            exchangeStsLocation(
                location = location,
                passToken = resolvedPassToken,
                fallbackUserId = fallbackUserId,
                deviceId = session.deviceId,
                deviceFingerprint = session.deviceFingerprint,
            )
        }

    /**
     * Renews `serviceToken` (~15-min TTL) via `GET /status/lite/setting?type=AutoRenewal&inactiveTime=10`
     * and extracts the refreshed token from `Set-Cookie` headers (spec §2.2).
     */
    suspend fun keepAliveServiceToken(session: MiAuthSession): MiAuthSession =
        singleFlightRefresh(RefreshKey("keepAlive", session.userId, session.serviceToken)) {
            if (session.serviceToken.isBlank() || session.userId.isBlank()) {
                throw CloudException.Unauthorized()
            }

            val url = buildUrl(iMiBaseUrl, "status/lite/setting")
                .addQueryParameter("type", "AutoRenewal")
                .addQueryParameter("inactiveTime", "10")
                .build()

            val request = Request.Builder()
                .url(url)
                .header("Cookie", "serviceToken=${session.serviceToken}; userId=${session.userId}")
                .get()
                .build()

            httpClient.executeWithSafeRedirects(
                initialRequest = request,
                allowedCookiePredicate = { nextUrl -> shouldAttachMiCookies(nextUrl, iMiBaseUrl) },
            ) { response ->
                // If session expired and redirected off i.mi.com (e.g. to account.xiaomi.com HTML login page),
                // treat as Unauthorized so passToken recovery runs instead of returning a fake renewed session!
                if (!shouldAttachMiCookies(response.request.url, iMiBaseUrl)) {
                    throw CloudException.Unauthorized()
                }
                if (response.code == 401) {
                    throw CloudException.Unauthorized()
                }
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw CloudException.ApiError(response.code, "会话保活失败 (HTTP ${response.code})")
                }

                if (rawBody.isNotBlank()) {
                    val parsed = runCatching { MiJson.parseObject(rawBody) }.getOrNull()
                    if (parsed != null && (parsed.intOrNull("R") == 401 || parsed.intOrNull("code") == 401)) {
                        throw CloudException.Unauthorized()
                    }
                }

                val cookies = parseValidSetCookies(response.headers("Set-Cookie"))
                val refreshedToken = cookies["serviceToken"]
                val refreshedSlh = cookies["i.mi.com_slh"]
                val refreshedPh = cookies["i.mi.com_ph"]

                session.copy(
                    serviceToken = refreshedToken ?: session.serviceToken,
                    slh = refreshedSlh ?: session.slh,
                    ph = refreshedPh ?: session.ph,
                    serviceTokenIssuedAtMs = System.currentTimeMillis(),
                )
            }
        }

    /**
     * Fetches shared login bootstrap parameters (`_sign`, `qs`, `callback`, `serviceParam`, `sid`)
     * without requiring any existing cookies or credentials (spec §2.4).
     */
    internal suspend fun fetchBootstrapParams(): LoginBootstrapParams {
        val loginUrl = fetchLoginUrl()
        val jsonLoginUrl = parseSafeHttpUrl(loginUrl, "登录引导地址").newBuilder()
            .addQueryParameter("_json", "true")
            .build()
        if (!isTrustedAccountUrl(jsonLoginUrl, accountBaseUrl) &&
            !shouldAttachMiCookies(jsonLoginUrl, iMiBaseUrl)
        ) {
            throw CloudException.ApiError(-1, "登录引导地址不受信任，已拦截")
        }

        val request = Request.Builder()
            .url(jsonLoginUrl)
            .get()
            .build()

        val json = executeWithRetry(maxAttempts = 3, isIdempotent = true) { attempt ->
            val req = if (attempt > 0) request.newBuilder().header("Connection", "close").build() else request
            noRedirectClient.newCall(req).executeCancellable { response ->
                if (!response.isSuccessful) {
                    throw CloudException.ApiError(response.code, "获取登录引导参数失败 (HTTP ${response.code})")
                }
                MiJson.parseObject(response.body?.string().orEmpty())
            }
        }

        // Note: code == 70016 here simply indicates "not logged in yet" and is NOT an error.
        val sign = json.stringOrNull("_sign")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.ApiError(-1, "登录引导响应缺少 _sign")
        val qs = json.stringOrNull("qs")
            ?: throw CloudException.ApiError(-1, "登录引导响应缺少 qs")
        val callback = json.stringOrNull("callback")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.ApiError(-1, "登录引导响应缺少 callback")
        val serviceParam = json.stringOrNull("serviceParam")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.ApiError(-1, "登录引导响应缺少 serviceParam")
        val sid = json.stringOrNull("sid")?.takeIf { it.isNotBlank() } ?: DEFAULT_SID

        return LoginBootstrapParams(
            sign = sign,
            qs = qs,
            callback = callback,
            serviceParam = serviceParam,
            sid = sid,
        )
    }

    private suspend fun fetchLoginUrl(): String {
        val url = buildUrl(iMiBaseUrl, "api/user/login")
            .addQueryParameter("followUp", FOLLOW_UP_URL)
            .addQueryParameter("_locale", LOCALE_ZH_CN)
            .build()

        val request = Request.Builder()
            .url(url)
            .get()
            .build()

        val json = executeWithRetry(maxAttempts = 3, isIdempotent = true) { attempt ->
            val req = if (attempt > 0) request.newBuilder().header("Connection", "close").build() else request
            noRedirectClient.newCall(req).executeCancellable { response ->
                if (!response.isSuccessful) {
                    throw CloudException.ApiError(response.code, "获取小米云登录入口失败 (HTTP ${response.code})")
                }
                MiJson.parseObject(response.body?.string().orEmpty())
            }
        }

        val code = json.intOrNull("code")
        if (code != null && code != 0) {
            throw CloudException.ApiError(code, "获取小米云登录入口失败 (code=$code)")
        }

        val data = json.objectOrNull("data")
        return data?.stringOrNull("loginUrl")?.takeIf { it.isNotBlank() }
            ?: throw CloudException.ApiError(-1, "登录入口响应缺少 data.loginUrl")
    }

    private suspend fun exchangeStsLocation(
        location: String,
        passToken: String?,
        fallbackUserId: String?,
        deviceId: String,
        deviceFingerprint: String,
    ): MiAuthSession {
        val safeLocationUrl = parseSafeHttpUrl(location, "STS 回调地址")
        if (!shouldAttachMiCookies(safeLocationUrl, iMiBaseUrl)) {
            throw CloudException.Unauthorized("STS 回调地址不受信任，已拦截会话交换")
        }

        val request = Request.Builder()
            .url(safeLocationUrl)
            .get()
            .build()

        return executeWithRetry(maxAttempts = 3, isIdempotent = true) { attempt ->
            val req = if (attempt > 0) request.newBuilder().header("Connection", "close").build() else request
            noRedirectClient.newCall(req).executeCancellable { response ->
                val cookies = parseValidSetCookies(response.headers("Set-Cookie"))
                val serviceToken = cookies["serviceToken"]
                val userId = cookies["userId"] ?: fallbackUserId
                val slh = cookies["i.mi.com_slh"]
                val ph = cookies["i.mi.com_ph"]

                if (serviceToken.isNullOrBlank() || userId.isNullOrBlank()) {
                    throw CloudException.Unauthorized(
                        "STS 换取会话令牌失败 (HTTP ${response.code})，未收到有效 serviceToken",
                    )
                }

                MiAuthSession(
                    userId = userId,
                    serviceToken = serviceToken,
                    passToken = passToken,
                    deviceId = deviceId,
                    deviceFingerprint = deviceFingerprint,
                    slh = slh,
                    ph = ph,
                    serviceTokenIssuedAtMs = System.currentTimeMillis(),
                )
            }
        }
    }

    private fun deviceCookieHeader(deviceId: String): String =
        "deviceId=$deviceId; pass_ua=web"
}
