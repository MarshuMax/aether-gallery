package com.midrive.core.micloud

import com.midrive.core.micloud.auth.MiAuthClient
import com.midrive.core.micloud.model.CloudException
import com.midrive.core.micloud.model.MiAuthSession
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.URLDecoder

class MiAuthClientTest {

    private lateinit var iMiServer: MockWebServer
    private lateinit var accountServer: MockWebServer
    private lateinit var authClient: MiAuthClient

    private val testDeviceId = "wb_test-device-uuid-001"
    private val testFingerprint = "0123456789abcdef0123456789abcdef"

    @Before
    fun setUp() {
        iMiServer = MockWebServer().apply { start() }
        accountServer = MockWebServer().apply { start() }
        authClient = MiAuthClient(
            httpClient = OkHttpClient(),
            iMiBaseUrl = iMiServer.url("/").toString().trimEnd('/'),
            accountBaseUrl = accountServer.url("/").toString().trimEnd('/'),
        )
    }

    @After
    fun tearDown() {
        iMiServer.shutdown()
        accountServer.shutdown()
    }

    @Test
    fun `QR login challenge and pollQrLogin complete full 5-step flow and strip START prefix`() = runTest {
        val loginUrl = accountServer.url("/pass/serviceLogin?callback=cb_sig&sid=i.mi.com").toString()
        val lpUrl = accountServer.url("/lp/s?k=lp_ticket_123").toString()
        val stsUrl = iMiServer.url("/sts?sign=sig1&ticket=0").toString()

        // Step 1: GET /api/user/login
        iMiServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"code":0,"data":{"loginUrl":"$loginUrl"}}"""),
        )
        // Step 2: GET <loginUrl>&_json=true (code 70016 is normal not-logged-in state)
        accountServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """&&&START&&&{"code":70016,"_sign":"sign_abc","qs":"%3Fsid%3Di.mi.com","callback":"cb_sig","serviceParam":"{\"checkSafePhone\":false}","sid":"i.mi.com"}""",
                ),
        )
        // Step 3: GET /longPolling/loginUrl
        accountServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """&&&START&&&{"code":0,"loginUrl":"https://c3.account.xiaomi.com/longPolling/login?ticket=lp_ticket_123","qr":"https://account.xiaomi.com/pass/qr/login","lp":"$lpUrl","timeout":300}""",
                ),
        )
        // Step 4: GET <lp>
        accountServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """&&&START&&&{"code":0,"result":"ok","securityStatus":0,"userId":987654321,"passToken":"pt_secret_long","location":"$stsUrl"}""",
                ),
        )
        // Step 5: GET <sts> -> 302 with Set-Cookie headers
        iMiServer.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "https://i.mi.com/")
                .addHeader("Set-Cookie", "serviceToken=st_qr_token==; Path=/; Domain=.i.mi.com; Secure")
                .addHeader("Set-Cookie", "userId=987654321; Path=/; Domain=.i.mi.com")
                .addHeader("Set-Cookie", "i.mi.com_slh=slh_val==; Path=/; HttpOnly")
                .addHeader("Set-Cookie", "i.mi.com_ph=ph_val==; Path=/"),
        )

        val challenge = authClient.createQrLoginChallenge(testDeviceId, testFingerprint)
        assertEquals("https://c3.account.xiaomi.com/longPolling/login?ticket=lp_ticket_123", challenge.qrContentUrl)
        assertEquals(lpUrl, challenge.longPollUrl)
        assertEquals(300, challenge.timeoutSec)

        val session = authClient.pollQrLogin(challenge, testDeviceId, testFingerprint)
        assertEquals("987654321", session.userId)
        assertEquals("st_qr_token==", session.serviceToken)
        assertEquals("pt_secret_long", session.passToken)
        assertEquals("slh_val==", session.slh)
        assertEquals("ph_val==", session.ph)
        assertEquals(testDeviceId, session.deviceId)
        assertEquals(testFingerprint, session.deviceFingerprint)
        assertTrue(session.hasLongLivedToken)

        // Verify requests & headers
        val loginEntryReq = iMiServer.takeRequest()
        assertTrue(loginEntryReq.path!!.startsWith("/api/user/login?"))
        val stsReq = iMiServer.takeRequest()
        assertTrue(stsReq.path!!.startsWith("/sts?"))

        val bootstrapReq = accountServer.takeRequest()
        assertTrue(bootstrapReq.path!!.contains("_json=true"))
        val qrReq = accountServer.takeRequest()
        assertTrue(qrReq.path!!.startsWith("/longPolling/loginUrl?"))
        assertEquals("XMLHttpRequest", qrReq.getHeader("X-Requested-With"))
        assertTrue(qrReq.getHeader("Cookie")!!.contains("deviceId=$testDeviceId"))
        assertTrue(qrReq.getHeader("Cookie")!!.contains("pass_ua=web"))
        val pollReq = accountServer.takeRequest()
        assertEquals("/lp/s?k=lp_ticket_123", pollReq.path)
        assertEquals("https://account.xiaomi.com", pollReq.getHeader("Origin"))
    }

    @Test
    fun `pollQrLogin throws ApiError 70031 when QR code expires`() = runTest {
        val lpUrl = accountServer.url("/lp/s?k=expired").toString()
        accountServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""&&&START&&&{"code":70031,"desc":"qr timeout"}"""),
        )

        try {
            authClient.pollQrLogin(
                challenge = com.midrive.core.micloud.model.QrLoginChallenge(
                    qrContentUrl = "https://qr",
                    longPollUrl = lpUrl,
                    timeoutSec = 300,
                ),
                deviceId = testDeviceId,
                deviceFingerprint = testFingerprint,
            )
            fail("Expected ApiError(70031)")
        } catch (e: CloudException.ApiError) {
            assertEquals(70031, e.code)
        }
    }

    @Test
    fun `SMS login encrypts phone only on sendServiceLoginTicket and sends plaintext on phoneInfo and ticketAuth`() = runTest {
        val phone = "13800138000"
        val loginUrl = accountServer.url("/pass/serviceLogin?callback=cb_sms&sid=i.mi.com").toString()
        val stsUrl = iMiServer.url("/sts?sign=sig_sms&ticket=0").toString()

        // Bootstrap
        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"loginUrl":"$loginUrl"}}"""),
        )
        accountServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""&&&START&&&{"code":70016,"_sign":"s1","qs":"q1","callback":"cb_sms","serviceParam":"{}","sid":"i.mi.com"}"""),
        )
        // Step 2: sendServiceLoginTicket
        accountServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""&&&START&&&{"code":0,"result":"ok","data":{"vCodeLen":6,"wt":59},"captchaUrl":null}"""),
        )
        // Step 3: phoneInfo (status == 2)
        accountServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""&&&START&&&{"code":0,"data":{"status":2,"phone":"138****8000"}}"""),
        )
        // Step 4: serviceLoginTicketAuth (passToken in Set-Cookie)
        accountServer.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Set-Cookie", "passToken=pt_from_sms; Domain=.account.xiaomi.com; HttpOnly")
                .addHeader("Set-Cookie", "userId=11223344; Domain=.account.xiaomi.com")
                .setBody("""&&&START&&&{"code":0,"securityStatus":0,"location":"$stsUrl","userId":11223344}"""),
        )
        // Step 5: STS 302
        iMiServer.enqueue(
            MockResponse().setResponseCode(302)
                .addHeader("Location", "https://i.mi.com/")
                .addHeader("Set-Cookie", "serviceToken=st_from_sms==; Path=/; Secure")
                .addHeader("Set-Cookie", "userId=11223344; Path=/")
                .addHeader("Set-Cookie", "i.mi.com_slh=slh_sms; Path=/")
                .addHeader("Set-Cookie", "i.mi.com_ph=ph_sms; Path=/"),
        )

        val (bootstrap, smsResult) = authClient.sendSmsCode(phone, testDeviceId, testFingerprint)
        assertEquals(6, smsResult.codeLength)
        assertEquals(59, smsResult.cooldownSec)
        assertNull(smsResult.captchaUrl)

        val session = authClient.verifySmsCode(phone, "654321", bootstrap, testDeviceId, testFingerprint)
        assertEquals("11223344", session.userId)
        assertEquals("st_from_sms==", session.serviceToken)
        assertEquals("pt_from_sms", session.passToken)
        assertEquals("slh_sms", session.slh)
        assertEquals("ph_sms", session.ph)

        // Verify accountServer requests
        accountServer.takeRequest() // bootstrap

        val sendReq = accountServer.takeRequest()
        assertEquals("/pass/sendServiceLoginTicket", sendReq.path)
        val euiHeader = sendReq.getHeader("eui")
        assertNotNull(euiHeader)
        assertTrue(euiHeader!!.endsWith(".dXNlcg=="))
        val sendParams = parseFormBody(sendReq.body.readUtf8())
        assertEquals("i.mi.com", sendParams["sid"])
        assertEquals("", sendParams["captCode"])
        assertNotNull(sendParams["user"])
        assertFalse("Phone must be encrypted on sendServiceLoginTicket", sendParams["user"] == phone)

        val phoneInfoReq = accountServer.takeRequest()
        assertEquals("/pass/phoneInfo", phoneInfoReq.path)
        assertNull("phoneInfo must NOT include eui header", phoneInfoReq.getHeader("eui"))
        val phoneInfoParams = parseFormBody(phoneInfoReq.body.readUtf8())
        assertEquals(phone, phoneInfoParams["user"])
        assertEquals("654321", phoneInfoParams["ticket"])
        assertEquals("miaccount", phoneInfoParams["policyName"])

        val ticketAuthReq = accountServer.takeRequest()
        assertEquals("/pass/serviceLoginTicketAuth", ticketAuthReq.path)
        assertNull("serviceLoginTicketAuth must NOT include eui header", ticketAuthReq.getHeader("eui"))
        val authParams = parseFormBody(ticketAuthReq.body.readUtf8())
        assertEquals(phone, authParams["user"])
        assertEquals("654321", authParams["ticket"])
        assertEquals("true", authParams["_json"])
        assertEquals(testFingerprint, authParams["deviceFingerprint"])
        assertNull(authParams["policyName"])
        assertNull(authParams["captCode"])
    }

    @Test
    fun `verifySmsCode throws VerificationRequired when securityStatus is non-zero with notificationUrl`() = runTest {
        accountServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""&&&START&&&{"code":0,"data":{"status":2}}"""),
        )
        accountServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""&&&START&&&{"code":0,"securityStatus":16,"notificationUrl":"https://account.xiaomi.com/identity/authStart"}"""),
        )

        val bootstrap = com.midrive.core.micloud.model.LoginBootstrapParams(
            sign = "s",
            qs = "q",
            callback = "c",
            serviceParam = "{}",
            sid = "i.mi.com",
        )

        try {
            authClient.verifySmsCode("13800138000", "123456", bootstrap, testDeviceId, testFingerprint)
            fail("Expected VerificationRequired")
        } catch (e: CloudException.VerificationRequired) {
            assertEquals("https://account.xiaomi.com/identity/authStart", e.notificationUrl)
        }
    }

    @Test
    fun `refreshSessionWithPassToken succeeds when code is 0 and securityStatus is 0`() = runTest {
        val loginUrl = accountServer.url("/pass/serviceLogin?callback=cb&sid=i.mi.com").toString()
        val stsUrl = iMiServer.url("/sts?sign=fresh").toString()

        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"loginUrl":"$loginUrl"}}"""),
        )
        accountServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""&&&START&&&{"code":0,"securityStatus":0,"location":"$stsUrl","userId":555666}"""),
        )
        iMiServer.enqueue(
            MockResponse().setResponseCode(302)
                .addHeader("Location", "https://i.mi.com/")
                .addHeader("Set-Cookie", "serviceToken=st_refreshed==; Path=/; Secure")
                .addHeader("Set-Cookie", "userId=555666; Path=/")
                .addHeader("Set-Cookie", "i.mi.com_slh=slh_new; Path=/")
                .addHeader("Set-Cookie", "i.mi.com_ph=ph_new; Path=/"),
        )

        val oldSession = MiAuthSession(
            userId = "555666",
            serviceToken = "st_expired",
            passToken = "pt_valid",
            deviceId = testDeviceId,
            deviceFingerprint = testFingerprint,
        )

        val refreshed = authClient.refreshSessionWithPassToken(oldSession)
        assertEquals("st_refreshed==", refreshed.serviceToken)
        assertEquals("pt_valid", refreshed.passToken)
        assertEquals("555666", refreshed.userId)
        assertEquals("slh_new", refreshed.slh)
        assertEquals("ph_new", refreshed.ph)

        val passReq = accountServer.takeRequest()
        val cookie = passReq.getHeader("Cookie")!!
        assertTrue(cookie.contains("passToken=pt_valid"))
        assertTrue(cookie.contains("userId=555666"))
    }

    @Test
    fun `refreshSessionWithPassToken rejects code 70016 even when location is present`() = runTest {
        val loginUrl = accountServer.url("/pass/serviceLogin?callback=cb&sid=i.mi.com").toString()
        val fakeLocation = iMiServer.url("/fake-login-page").toString()

        iMiServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"code":0,"data":{"loginUrl":"$loginUrl"}}"""),
        )
        // Spec §2.3 trap: failed passToken response STILL includes a `location` field
        accountServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""&&&START&&&{"code":70016,"securityStatus":0,"location":"$fakeLocation"}"""),
        )

        val session = MiAuthSession(
            userId = "555666",
            serviceToken = "st_old",
            passToken = "pt_invalid",
            deviceId = testDeviceId,
            deviceFingerprint = testFingerprint,
        )

        try {
            authClient.refreshSessionWithPassToken(session)
            fail("Expected CloudException.Unauthorized")
        } catch (_: CloudException.Unauthorized) {
            // Must NOT have requested fakeLocation
            assertEquals(1, iMiServer.requestCount)
        }
    }

    @Test
    fun `keepAliveServiceToken extracts refreshed serviceToken from Set-Cookie`() = runTest {
        iMiServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Set-Cookie", "serviceToken=st_keepalive_new==; Path=/; Domain=.i.mi.com; Secure")
                .addHeader("Set-Cookie", "i.mi.com_slh=slh_keepalive; Path=/")
                .setBody("""{"code":0,"result":"ok"}"""),
        )

        val oldSession = MiAuthSession(
            userId = "999",
            serviceToken = "st_old",
            passToken = "pt_keep",
            deviceId = testDeviceId,
            deviceFingerprint = testFingerprint,
            serviceTokenIssuedAtMs = 1_000L,
        )

        val renewed = authClient.keepAliveServiceToken(oldSession)
        assertEquals("st_keepalive_new==", renewed.serviceToken)
        assertEquals("slh_keepalive", renewed.slh)
        assertEquals("pt_keep", renewed.passToken)
        assertTrue(renewed.serviceTokenIssuedAtMs > oldSession.serviceTokenIssuedAtMs)

        val req = iMiServer.takeRequest()
        assertEquals("/status/lite/setting?type=AutoRenewal&inactiveTime=10", req.path)
        assertEquals("serviceToken=st_old; userId=999", req.getHeader("Cookie"))
    }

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
