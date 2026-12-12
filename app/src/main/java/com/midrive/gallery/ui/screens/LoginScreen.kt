package com.midrive.gallery.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.midrive.gallery.ui.LocalAppContainer
import com.midrive.gallery.ui.state.LoginUiState
import com.midrive.gallery.ui.state.LoginViewModel
import com.midrive.gallery.ui.state.singleViewModelFactory
import com.midrive.gallery.ui.theme.HyperOsBlue
import com.midrive.gallery.ui.theme.LocalGallerySemantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class ExtractedMiCookies(
    val userId: String?,
    val serviceToken: String?,
    val passToken: String?,
    val slh: String?,
    val ph: String?,
)

private fun clearWebViewSessionData(webView: WebView? = null) {
    runCatching {
        val cm = CookieManager.getInstance()
        cm.removeAllCookies(null)
        cm.flush()
    }
    runCatching {
        WebStorage.getInstance().deleteAllData()
    }
    webView?.let { wv ->
        runCatching {
            wv.stopLoading()
            wv.clearHistory()
            wv.clearCache(true)
            wv.clearFormData()
            wv.loadUrl("about:blank")
            wv.destroy()
        }
    }
}

private fun isTrustedMiCloudHttpsUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return false
    if (!parsed.scheme.equals("https", ignoreCase = true)) return false
    val host = parsed.host?.lowercase() ?: return false
    return host == "i.mi.com" || host.endsWith(".i.mi.com")
}

private fun parseCookieHeader(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    val result = LinkedHashMap<String, String>()
    raw.split(';').forEach { segment ->
        val idx = segment.indexOf('=')
        if (idx > 0) {
            val k = segment.substring(0, idx).trim()
            val v = segment.substring(idx + 1).trim().removeSurrounding("\"")
            if (k.isNotEmpty() && v.isNotEmpty()) {
                result[k] = v
            }
        }
    }
    return result
}

private fun extractMiCloudCookiesFromManager(): ExtractedMiCookies {
    val cm = CookieManager.getInstance()
    runCatching { cm.flush() }

    val imiCookies = parseCookieHeader(cm.getCookie("https://i.mi.com"))
    val driveCookies = parseCookieHeader(cm.getCookie("https://i.mi.com/drive"))
    val accountCookies = parseCookieHeader(cm.getCookie("https://account.xiaomi.com"))

    val mergedImi = LinkedHashMap<String, String>().apply {
        putAll(imiCookies)
        putAll(driveCookies)
    }

    val userId = mergedImi["userId"]
        ?: accountCookies["userId"]
    val serviceToken = mergedImi["serviceToken"]
    val passToken = accountCookies["passToken"]
        ?: mergedImi["passToken"]
    val slh = mergedImi["i.mi.com_slh"] ?: mergedImi["slh"]
    val ph = mergedImi["i.mi.com_ph"] ?: mergedImi["ph"]

    return ExtractedMiCookies(
        userId = userId,
        serviceToken = serviceToken,
        passToken = passToken,
        slh = slh,
        ph = ph,
    )
}

private fun generateQrBitmap(content: String, sizePx: Int = 640): Bitmap? {
    return runCatching {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 2,
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height) { index ->
            val x = index % width
            val y = index / width
            if (matrix.get(x, y)) AndroidColor.BLACK else AndroidColor.WHITE
        }
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
    }.getOrNull()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoginScreen(
    onNavigateBack: () -> Unit,
    onLoginSuccess: () -> Unit,
) {
    val container = LocalAppContainer.current
    val viewModel: LoginViewModel = viewModel(
        factory = singleViewModelFactory { LoginViewModel(container.repository) },
    )
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    var selectedTab by remember { mutableIntStateOf(0) }
    var showManualCookieSheet by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            clearWebViewSessionData(null)
        }
    }

    LaunchedEffect(uiState.loginSuccess) {
        if (uiState.loginSuccess) {
            clearWebViewSessionData(null)
            onLoginSuccess()
        }
    }

    LaunchedEffect(selectedTab) {
        viewModel.clearError()
        if (selectedTab == 2) {
            if (uiState.qrUrl == null && !uiState.isQrLoading) {
                viewModel.startQrLogin()
            }
        } else {
            viewModel.cancelQrPolling()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                title = {
                    Text("登录小米账号", style = MaterialTheme.typography.titleLarge)
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
        ) {
            PrimaryTabRow(
                selectedTabIndex = selectedTab,
                containerColor = MaterialTheme.colorScheme.background,
            ) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text("短信登录") },
                    icon = { Icon(Icons.Rounded.Sms, contentDescription = null, modifier = Modifier.size(18.dp)) },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = { Text("网页登录") },
                    icon = { Icon(Icons.Rounded.Language, contentDescription = null, modifier = Modifier.size(18.dp)) },
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    text = { Text("扫码登录") },
                    icon = { Icon(Icons.Rounded.QrCode2, contentDescription = null, modifier = Modifier.size(18.dp)) },
                )
            }

            // Shared error / info strip
            FeedbackBanner(
                errorMessage = uiState.errorMessage,
                infoMessage = uiState.infoMessage,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (selectedTab) {
                    0 -> SmsLoginTab(
                        uiState = uiState,
                        onPhoneChange = viewModel::updatePhone,
                        onCodeChange = viewModel::updateSmsCode,
                        onSendCode = viewModel::sendSmsCode,
                        onVerifyLogin = viewModel::verifySmsLogin,
                    )
                    1 -> WebViewLoginTab(
                        isVerifying = uiState.isVerifying,
                        onCookiesExtracted = { cookies ->
                            if (!cookies.userId.isNullOrBlank() && !cookies.serviceToken.isNullOrBlank()) {
                                viewModel.loginWithWebCookies(
                                    userId = cookies.userId,
                                    serviceToken = cookies.serviceToken,
                                    passToken = cookies.passToken,
                                    slh = cookies.slh,
                                    ph = cookies.ph,
                                )
                            } else {
                                viewModel.reportError("未检测到完整的 userId / serviceToken，请确认已在页面中成功进入小米云主页后再点击读取")
                            }
                        },
                        onAutoDetected = { cookies ->
                            if (!cookies.userId.isNullOrBlank() && !cookies.serviceToken.isNullOrBlank()) {
                                viewModel.loginWithWebCookies(
                                    userId = cookies.userId,
                                    serviceToken = cookies.serviceToken,
                                    passToken = cookies.passToken,
                                    slh = cookies.slh,
                                    ph = cookies.ph,
                                )
                            }
                        },
                    )
                    2 -> QrLoginTab(
                        uiState = uiState,
                        onRefreshQr = viewModel::startQrLogin,
                    )
                }
            }

            // Bottom advanced link: manual Cookie import
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = { showManualCookieSheet = true }) {
                        Icon(
                            imageVector = Icons.Rounded.Key,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("高级：手动导入 Cookie")
                    }
                }
            }
        }
    }

    if (showManualCookieSheet) {
        ManualCookieBottomSheet(
            uiState = uiState,
            onDismiss = { showManualCookieSheet = false },
            onUserIdChange = viewModel::updateManualUserId,
            onServiceTokenChange = viewModel::updateManualServiceToken,
            onPassTokenChange = viewModel::updateManualPassToken,
            onSlhChange = viewModel::updateManualSlh,
            onPhChange = viewModel::updateManualPh,
            onSubmit = viewModel::submitManualCookies,
        )
    }
}

@Composable
private fun FeedbackBanner(
    errorMessage: String?,
    infoMessage: String?,
    modifier: Modifier = Modifier,
) {
    val semantics = LocalGallerySemantics.current
    Column(modifier = modifier.fillMaxWidth()) {
        AnimatedVisibility(visible = !errorMessage.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = semantics.dangerContainer,
                border = BorderStroke(1.dp, semantics.danger.copy(alpha = 0.35f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = semantics.danger,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = semantics.onDangerContainer,
                    )
                }
            }
        }

        AnimatedVisibility(visible = errorMessage.isNullOrBlank() && !infoMessage.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = semantics.bothContainer,
                border = BorderStroke(1.dp, semantics.both.copy(alpha = 0.35f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = semantics.both,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = infoMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = semantics.onBothContainer,
                    )
                }
            }
        }
    }
}

@Composable
private fun SmsLoginTab(
    uiState: LoginUiState,
    onPhoneChange: (String) -> Unit,
    onCodeChange: (String) -> Unit,
    onSendCode: () -> Unit,
    onVerifyLogin: () -> Unit,
) {
    val semantics = LocalGallerySemantics.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = semantics.cloudOnlyContainer,
            border = BorderStroke(1.dp, semantics.cloudOnly.copy(alpha = 0.3f)),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "推荐方式 · 30 天免登自动续期",
                    style = MaterialTheme.typography.titleSmall,
                    color = semantics.onCloudOnlyContainer,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "使用绑定的 11 位中国大陆手机号短信登录，将安全获取长效 passToken，凭证仅加密保存在您的本机，绝不上传第三方服务器。",
                    style = MaterialTheme.typography.bodySmall,
                    color = semantics.onCloudOnlyContainer.copy(alpha = 0.9f),
                )
            }
        }

        OutlinedTextField(
            value = uiState.phone,
            onValueChange = onPhoneChange,
            label = { Text("小米账号绑定手机号") },
            placeholder = { Text("请输入 11 位手机号") },
            prefix = { Text("+86 ") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = uiState.smsCode,
                onValueChange = onCodeChange,
                label = { Text("短信验证码") },
                placeholder = { Text("6 位数字") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f),
            )
            FilledTonalButton(
                onClick = onSendCode,
                enabled = uiState.phone.length == 11 && !uiState.isSendingSms && uiState.smsCooldownSec == 0,
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 16.dp),
            ) {
                when {
                    uiState.isSendingSms -> {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    }
                    uiState.smsCooldownSec > 0 -> {
                        Text("${uiState.smsCooldownSec}s")
                    }
                    else -> {
                        Text(if (uiState.smsSent) "重新发送" else "获取验证码")
                    }
                }
            }
        }

        Button(
            onClick = onVerifyLogin,
            enabled = uiState.phone.length == 11 && uiState.smsCode.length >= 4 && !uiState.isVerifying,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = HyperOsBlue),
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
        ) {
            if (uiState.isVerifying) {
                CircularProgressIndicator(
                    color = Color.White,
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("正在登录小米云盘…")
            } else {
                Text("登录小米云盘", style = MaterialTheme.typography.titleSmall)
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebViewLoginTab(
    isVerifying: Boolean,
    onCookiesExtracted: (ExtractedMiCookies) -> Unit,
    onAutoDetected: (ExtractedMiCookies) -> Unit,
) {
    val semantics = LocalGallerySemantics.current
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var lastAutoSubmittedToken by remember { mutableStateOf<String?>(null) }
    var currentUrl by remember { mutableStateOf("https://i.mi.com") }

    DisposableEffect(Unit) {
        onDispose {
            clearWebViewSessionData(webViewRef)
            webViewRef = null
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "在下方小米云官方页完成登录后将自动捕获凭证",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = currentUrl,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                    )
                }
                IconButton(
                    onClick = { webViewRef?.reload() },
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新网页",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(this, true)

                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.loadsImagesAutomatically = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        @Suppress("DEPRECATION")
                        settings.saveFormData = false
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

                        webChromeClient = WebChromeClient()
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean {
                                val scheme = request?.url?.scheme?.lowercase()
                                // Block cleartext http://, file://, content://, intent://, javascript:
                                return scheme != "https"
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (!url.isNullOrBlank()) {
                                    currentUrl = url.substringBefore('?').substringBefore('#')
                                }
                                if (isTrustedMiCloudHttpsUrl(url)) {
                                    val cookies = extractMiCloudCookiesFromManager()
                                    val token = cookies.serviceToken
                                    if (!cookies.userId.isNullOrBlank() &&
                                        !token.isNullOrBlank() &&
                                        token != lastAutoSubmittedToken
                                    ) {
                                        lastAutoSubmittedToken = token
                                        onAutoDetected(cookies)
                                    }
                                }
                            }
                        }

                        loadUrl("https://i.mi.com")
                        webViewRef = this
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )

            if (isVerifying) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.45f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = semantics.cardSurface,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.4.dp)
                            Text("正在校验云盘凭证…", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }

        // Manual fallback button
        Surface(
            color = semantics.cardSurface,
            border = BorderStroke(1.dp, semantics.subtleDivider),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Button(
                    onClick = {
                        val extracted = extractMiCloudCookiesFromManager()
                        onCookiesExtracted(extracted)
                    },
                    enabled = !isVerifying,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = HyperOsBlue),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("我已完成登录，立即读取凭证")
                }
            }
        }
    }
}

@Composable
private fun QrLoginTab(
    uiState: LoginUiState,
    onRefreshQr: () -> Unit,
) {
    val semantics = LocalGallerySemantics.current
    val qrBitmap by produceState<Bitmap?>(initialValue = null, uiState.qrUrl) {
        val url = uiState.qrUrl
        value = if (url.isNullOrBlank()) {
            null
        } else {
            withContext(Dispatchers.Default) {
                generateQrBitmap(url, sizePx = 640)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = Color.White,
            shadowElevation = 2.dp,
            border = BorderStroke(1.dp, semantics.subtleDivider),
        ) {
            Box(
                modifier = Modifier
                    .size(248.dp)
                    .padding(16.dp),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    uiState.isQrLoading -> {
                        CircularProgressIndicator(color = HyperOsBlue)
                    }
                    qrBitmap != null -> {
                        Image(
                            bitmap = qrBitmap!!.asImageBitmap(),
                            contentDescription = "小米账号扫码登录二维码",
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    else -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.QrCode2,
                                contentDescription = null,
                                tint = Color.Gray,
                                modifier = Modifier.size(48.dp),
                            )
                            Text(
                                text = "暂未生成二维码",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.DarkGray,
                            )
                        }
                    }
                }
            }
        }

        Text(
            text = uiState.qrStatusMessage,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )

        if (uiState.qrRemainingSec > 0) {
            Text(
                text = "有效期剩余 ${uiState.qrRemainingSec} 秒 · 等待手机端确认…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        Text(
            text = "打开另一台已登录小米账号的手机：设置 → 小米账号 → 右上角扫一扫，或使用小米商城 / 米家 App 扫码确认登录。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        OutlinedButton(
            onClick = onRefreshQr,
            enabled = !uiState.isQrLoading,
            shape = RoundedCornerShape(12.dp),
        ) {
            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("刷新二维码")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManualCookieBottomSheet(
    uiState: LoginUiState,
    onDismiss: () -> Unit,
    onUserIdChange: (String) -> Unit,
    onServiceTokenChange: (String) -> Unit,
    onPassTokenChange: (String) -> Unit,
    onSlhChange: (String) -> Unit,
    onPhChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = { if (!uiState.isVerifying) onDismiss() },
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "手动导入小米云 Cookie",
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = "可从浏览器登录 i.mi.com 后在开发者工具中复制 userId 与 serviceToken；如提供 account.xiaomi.com 下的 passToken，将支持约 30 天静默续期。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = uiState.manualUserId,
                onValueChange = onUserIdChange,
                label = { Text("userId（必填，数字小米 ID）") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = uiState.manualServiceToken,
                onValueChange = onServiceTokenChange,
                label = { Text("serviceToken（必填）") },
                maxLines = 3,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = uiState.manualPassToken,
                onValueChange = onPassTokenChange,
                label = { Text("passToken（选填，支持 30 天免登续期）") },
                maxLines = 2,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = uiState.manualSlh,
                    onValueChange = onSlhChange,
                    label = { Text("i.mi.com_slh（选填）") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = uiState.manualPh,
                    onValueChange = onPhChange,
                    label = { Text("i.mi.com_ph（选填）") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    enabled = !uiState.isVerifying,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("取消")
                }
                Button(
                    onClick = onSubmit,
                    enabled = uiState.manualUserId.isNotBlank() &&
                        uiState.manualServiceToken.isNotBlank() &&
                        !uiState.isVerifying,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = HyperOsBlue),
                    modifier = Modifier.weight(1f),
                ) {
                    if (uiState.isVerifying) {
                        CircularProgressIndicator(
                            color = Color.White,
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Text("验证并登录")
                    }
                }
            }
        }
    }
}
