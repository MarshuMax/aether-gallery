package com.midrive.gallery.ui.screens

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.midrive.gallery.BuildConfig
import com.midrive.gallery.R
import com.midrive.gallery.domain.AppUpdateUiState
import com.midrive.gallery.domain.ManualCheckFeedback
import com.midrive.gallery.domain.UpdatePhase
import com.midrive.gallery.rust.AetherNative
import com.midrive.gallery.ui.theme.HyperOsBlue
import com.midrive.gallery.ui.theme.LocalGallerySemantics
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val GITHUB_REPO_URL = "https://github.com/MarshuMax/aether-gallery"
private const val GITHUB_RELEASES_URL = "https://github.com/MarshuMax/aether-gallery/releases"
private const val GITHUB_ISSUES_URL = "https://github.com/MarshuMax/aether-gallery/issues"
private const val ANALYSIS_ARTICLE_URL = "https://notes.marshu.dpdns.org/hyperos4-gallery-cloud-slim-analysis/"

private const val SHARE_SUBJECT = "Aether · 小米 / HyperOS 独立开源云相册"
private const val SHARE_TEXT =
    "推荐一个给小米 / HyperOS 手机用的免费开源相册工具 Aether：原图原样存云端，手机空间随时释，不卡 14–30 天瘦身门槛，也不会触发双向联动误删云端。\n" +
        "GitHub 开源地址：$GITHUB_REPO_URL"

private data class ProjectLinkItem(
    val icon: ImageVector,
    val title: String,
    val subtitle: String,
    val url: String,
)

private val ProjectLinks = listOf(
    ProjectLinkItem(
        icon = Icons.Rounded.Code,
        title = "GitHub 开源仓库",
        subtitle = "MarshuMax/aether-gallery · 查看源码与提交记录",
        url = GITHUB_REPO_URL,
    ),
    ProjectLinkItem(
        icon = Icons.AutoMirrored.Rounded.Article,
        title = "HyperOS 4 相册瘦身与云同步深度拆解",
        subtitle = "了解小米原相册 14–30 天门槛、静默黑名单与双向删除机制",
        url = ANALYSIS_ARTICLE_URL,
    ),
    ProjectLinkItem(
        icon = Icons.Rounded.History,
        title = "历史版本与更新日志",
        subtitle = "查看 GitHub Releases 全部版本与各架构安装包",
        url = GITHUB_RELEASES_URL,
    ),
    ProjectLinkItem(
        icon = Icons.Rounded.BugReport,
        title = "问题反馈与功能建议",
        subtitle = "遇到机型适配问题或有好点子，欢迎提 Issue",
        url = GITHUB_ISSUES_URL,
    ),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    onNavigateBack: () -> Unit,
    updateState: AppUpdateUiState,
    onCheckForUpdate: () -> Unit,
    onOpenUpdateDialog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val showToast: (String) -> Unit = { message ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    val openUrl: (String) -> Unit = { url ->
        openExternalUrlSafely(
            context = context,
            uriHandler = uriHandler,
            url = url,
            onFallbackCopied = {
                showToast("未找到可用浏览器，链接已复制到剪贴板")
            },
        )
    }

    val shareApp: () -> Unit = {
        shareAppTextSafely(
            context = context,
            onFallbackCopied = {
                showToast("未找到可用分享应用，推荐文案已复制到剪贴板")
            },
        )
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.navigationBarsPadding(),
            )
        },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.background,
                ),
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                title = {
                    Text("关于 Aether", style = MaterialTheme.typography.titleLarge)
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 8.dp,
                bottom = 32.dp + innerPadding.calculateBottomPadding(),
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(top = innerPadding.calculateTopPadding()),
        ) {
            item(key = "about_hero") {
                HeroIdentityCard()
            }

            item(key = "about_update") {
                AboutSectionCard(title = "版本更新") {
                    AboutUpdateCheckRow(
                        updateState = updateState,
                        onCheckForUpdate = onCheckForUpdate,
                        onOpenUpdateDialog = onOpenUpdateDialog,
                    )
                }
            }

            item(key = "about_support") {
                OpenSourceSupportCard(
                    onStarClick = { openUrl(GITHUB_REPO_URL) },
                    onShareClick = shareApp,
                )
            }

            item(key = "about_links") {
                val semantics = LocalGallerySemantics.current
                AboutSectionCard(title = "项目与文档") {
                    ProjectLinks.forEachIndexed { index, item ->
                        ProjectLinkRow(
                            item = item,
                            onClick = { openUrl(item.url) },
                        )
                        if (index < ProjectLinks.lastIndex) {
                            HorizontalDivider(
                                color = semantics.subtleDivider,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                        }
                    }
                }
            }

            item(key = "about_footer") {
                DisclaimerFooter()
            }
        }
    }
}

@Composable
private fun HeroIdentityCard() {
    val semantics = LocalGallerySemantics.current
    val rustActive = remember { AetherNative.isAvailable }

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = semantics.cardSurface,
        border = BorderStroke(1.dp, semantics.subtleDivider),
        shadowElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = HyperOsBlue,
                shadowElevation = 6.dp,
                modifier = Modifier.size(76.dp),
            ) {
                Image(
                    painter = painterResource(id = R.mipmap.ic_launcher_foreground),
                    contentDescription = "Aether 应用图标",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(scaleX = 1.30f, scaleY = 1.30f),
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Text(
                text = "Aether",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )

            Spacer(modifier = Modifier.height(2.dp))

            Text(
                text = "v${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(10.dp))

            Surface(
                shape = CircleShape,
                color = if (rustActive) semantics.bothContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(
                                if (rustActive) {
                                    semantics.both
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                                },
                            ),
                    )
                    Text(
                        text = if (rustActive) "Rust 原生内核 · 16 KB 对齐" else "JVM 兼容模式",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (rustActive) {
                            semantics.onBothContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            HorizontalDivider(color = semantics.subtleDivider)

            Spacer(modifier = Modifier.height(16.dp))

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "原图原样存云端，手机空间随时释——不卡 14–30 天瘦身延迟，不触发双向联动误删云端。",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "支持小米云相册与小米云盘双引擎，每次上传与释放都经云端原件逐字节回读校验。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun AboutUpdateCheckRow(
    updateState: AppUpdateUiState,
    onCheckForUpdate: () -> Unit,
    onOpenUpdateDialog: () -> Unit,
) {
    val semantics = LocalGallerySemantics.current
    val rawVersion = updateState.currentVersionName
        .ifBlank { BuildConfig.VERSION_NAME }
        .removePrefix("v")
        .removePrefix("V")
    val versionLabel = "v$rawVersion"
    val phase = updateState.phase
    val feedback = updateState.manualFeedback

    val hasActiveDialogPhase = when (phase) {
        is UpdatePhase.Available,
        is UpdatePhase.PreparingDownload,
        is UpdatePhase.Downloading,
        is UpdatePhase.Verifying,
        is UpdatePhase.ReadyToInstall,
        is UpdatePhase.AwaitingInstallPermission -> true
        is UpdatePhase.Error -> phase.info != null
        UpdatePhase.Idle -> false
    }
    val isChecking = feedback is ManualCheckFeedback.Checking && !hasActiveDialogPhase

    val leadingIconTint = when {
        phase is UpdatePhase.ReadyToInstall -> semantics.both
        phase is UpdatePhase.AwaitingInstallPermission -> semantics.localOnly
        phase is UpdatePhase.Error || (phase is UpdatePhase.Idle && feedback is ManualCheckFeedback.Failed) -> semantics.danger
        else -> MaterialTheme.colorScheme.primary
    }

    val title = when {
        isChecking -> "检查更新"
        phase is UpdatePhase.Downloading -> "正在下载更新"
        phase is UpdatePhase.PreparingDownload -> "准备下载更新"
        phase is UpdatePhase.Verifying -> "正在校验安装包"
        phase is UpdatePhase.ReadyToInstall -> "安装包已就绪"
        phase is UpdatePhase.AwaitingInstallPermission -> "等待安装权限"
        phase is UpdatePhase.Available -> "发现新版本"
        phase is UpdatePhase.Error -> if (phase.info != null) "更新未完成" else "检查更新"
        feedback is ManualCheckFeedback.UpdateFound -> "发现新版本"
        else -> "检查更新"
    }

    val subtitle = when {
        isChecking -> "当前版本 $versionLabel · 正在连接 GitHub Releases…"
        phase is UpdatePhase.Downloading -> {
            val percentLabel = phase.progress.fraction?.let { "${(it * 100f).roundToInt()}%" } ?: "下载中"
            "目标版本 ${phase.info.tagName}（$percentLabel）· 点击查看详情"
        }
        phase is UpdatePhase.PreparingDownload -> "目标版本 ${phase.info.tagName} · 正在建立下载连接"
        phase is UpdatePhase.Verifying -> "正在核对 ${phase.info.tagName} SHA-256 摘要…"
        phase is UpdatePhase.ReadyToInstall -> {
            val verifiedSuffix = if (phase.sha256Verified) "并通过校验" else ""
            "${phase.info.tagName} 已下载完成$verifiedSuffix，点击立即安装"
        }
        phase is UpdatePhase.AwaitingInstallPermission -> "${phase.info.tagName} 已就绪，点击授予安装权限"
        phase is UpdatePhase.Available -> "当前 $versionLabel · 最新 ${phase.info.tagName}，点击查看更新内容"
        phase is UpdatePhase.Error -> {
            val reason = phase.message.ifBlank { "更新过程出现异常" }
            val actionHint = if (phase.info != null) "点击查看或重试" else "点击重试"
            "$reason · $actionHint"
        }
        feedback is ManualCheckFeedback.UpdateFound -> "当前 $versionLabel · 最新 ${feedback.tagName}，点击查看更新"
        feedback is ManualCheckFeedback.UpToDate -> "当前版本 $versionLabel · 已是最新版本"
        feedback is ManualCheckFeedback.Failed -> {
            val reason = feedback.message.ifBlank { "检查失败，请检查网络连接" }
            "$reason · 点击重试"
        }
        else -> "当前版本 $versionLabel · 点击检查 GitHub 最新版本"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !isChecking) {
                if (hasActiveDialogPhase) {
                    onOpenUpdateDialog()
                } else {
                    onCheckForUpdate()
                }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.SystemUpdate,
                contentDescription = null,
                tint = leadingIconTint,
                modifier = Modifier.size(22.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                when {
                    isChecking || phase is UpdatePhase.PreparingDownload || phase is UpdatePhase.Verifying -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    phase is UpdatePhase.Downloading -> {
                        val badgeText = phase.progress.fraction
                            ?.let { "${(it * 100f).roundToInt()}%" }
                            ?: "下载中"
                        AboutStatusPill(
                            text = badgeText,
                            containerColor = semantics.cloudOnlyContainer,
                            contentColor = semantics.onCloudOnlyContainer,
                        )
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    phase is UpdatePhase.ReadyToInstall -> {
                        AboutStatusPill(
                            text = "待安装",
                            containerColor = semantics.bothContainer,
                            contentColor = semantics.onBothContainer,
                        )
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    phase is UpdatePhase.AwaitingInstallPermission -> {
                        AboutStatusPill(
                            text = "去授权",
                            containerColor = semantics.localOnlyContainer,
                            contentColor = semantics.onLocalOnlyContainer,
                        )
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    phase is UpdatePhase.Available -> {
                        AboutStatusPill(
                            text = phase.info.tagName,
                            containerColor = semantics.cloudOnlyContainer,
                            contentColor = semantics.onCloudOnlyContainer,
                        )
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    phase is UpdatePhase.Error || feedback is ManualCheckFeedback.Failed -> {
                        AboutStatusPill(
                            text = "重试",
                            containerColor = semantics.dangerContainer,
                            contentColor = semantics.onDangerContainer,
                        )
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    feedback is ManualCheckFeedback.UpdateFound -> {
                        AboutStatusPill(
                            text = feedback.tagName,
                            containerColor = semantics.cloudOnlyContainer,
                            contentColor = semantics.onCloudOnlyContainer,
                        )
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    feedback is ManualCheckFeedback.UpToDate -> {
                        AboutStatusPill(
                            text = "已是最新",
                            containerColor = semantics.bothContainer,
                            contentColor = semantics.onBothContainer,
                        )
                    }
                    else -> {
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }

        if (phase is UpdatePhase.Downloading) {
            val fraction = phase.progress.fraction
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 50.dp, end = 16.dp, bottom = 12.dp),
            ) {
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(CircleShape),
                        color = semantics.cloudOnly,
                        trackColor = semantics.cloudOnlyContainer,
                        strokeCap = StrokeCap.Round,
                        gapSize = 0.dp,
                        drawStopIndicator = {},
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(CircleShape),
                        color = semantics.cloudOnly,
                        trackColor = semantics.cloudOnlyContainer,
                        strokeCap = StrokeCap.Round,
                        gapSize = 0.dp,
                    )
                }
            }
        }
    }
}

@Composable
private fun OpenSourceSupportCard(
    onStarClick: () -> Unit,
    onShareClick: () -> Unit,
) {
    val semantics = LocalGallerySemantics.current

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = semantics.cloudOnlyContainer.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, semantics.cloudOnly.copy(alpha = 0.25f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Star,
                    contentDescription = null,
                    tint = semantics.localOnly,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = "如果 Aether 帮你省出了手机空间",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = semantics.onCloudOnlyContainer,
                )
            }

            Text(
                text = "Aether 免费开源、无广告也不收集任何隐私数据。如果它解决了你小米手机相册瘦身或清理空间的痛点，欢迎去 GitHub 点个 Star 支持一下，或者分享给同样在用小米手机的朋友。",
                style = MaterialTheme.typography.bodySmall,
                color = semantics.onCloudOnlyContainer.copy(alpha = 0.88f),
            )

            Spacer(modifier = Modifier.height(2.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onStarClick,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HyperOsBlue,
                        contentColor = Color.White,
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.StarOutline,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "去 GitHub 点 Star",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                OutlinedButton(
                    onClick = onShareClick,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, semantics.cloudOnly.copy(alpha = 0.35f)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = semantics.onCloudOnlyContainer,
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "分享给朋友",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun ProjectLinkRow(
    item: ProjectLinkItem,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = item.icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(22.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = item.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun DisclaimerFooter() {
    val engineTelemetry = remember { AetherNative.engineVersionOrFallback() }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = "非官方第三方开源客户端 · 独立于小米公司",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Text(
            text = "Aether 与小米科技有限责任公司（Xiaomi Inc.）无任何关联或背书关系。仅用于个人学习与设备空间管理，清理文件前请为重要原件留好独立备份。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
            textAlign = TextAlign.Center,
        )
        Text(
            text = engineTelemetry,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.58f),
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun AboutSectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    val semantics = LocalGallerySemantics.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 6.dp),
        )
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = semantics.cardSurface,
            border = BorderStroke(1.dp, semantics.subtleDivider),
            shadowElevation = 1.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                content()
            }
        }
    }
}

@Composable
private fun AboutStatusPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = CircleShape,
        color = containerColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

private fun openExternalUrlSafely(
    context: Context,
    uriHandler: UriHandler,
    url: String,
    onFallbackCopied: () -> Unit,
) {
    val openedWithHandler = runCatching {
        uriHandler.openUri(url)
    }.isSuccess
    if (openedWithHandler) return

    val openedWithIntent = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }.isSuccess
    if (openedWithIntent) return

    copyTextToClipboard(context = context, label = "Aether Link", text = url)
    onFallbackCopied()
}

private fun shareAppTextSafely(
    context: Context,
    onFallbackCopied: () -> Unit,
) {
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, SHARE_SUBJECT)
        putExtra(Intent.EXTRA_TEXT, SHARE_TEXT)
    }
    val chooser = Intent.createChooser(sendIntent, "分享 Aether").apply {
        if (context !is Activity) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    val launched = runCatching {
        context.startActivity(chooser)
    }.isSuccess
    if (!launched) {
        copyTextToClipboard(context = context, label = "Aether Share", text = SHARE_TEXT)
        onFallbackCopied()
    }
}

private fun copyTextToClipboard(
    context: Context,
    label: String,
    text: String,
) {
    runCatching {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}
