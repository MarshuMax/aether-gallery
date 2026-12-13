package com.midrive.gallery.ui.components

import android.os.Build
import android.os.Environment
import com.midrive.gallery.domain.LocalDeleteRoute
import com.midrive.gallery.domain.localDeleteRoute
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.gallery.domain.permitsProtectedDeletion
import com.midrive.gallery.domain.DeleteMode
import com.midrive.gallery.domain.DeletePlan
import com.midrive.gallery.domain.DeleteProgressPhase
import com.midrive.gallery.domain.DeleteProgressSnapshot
import com.midrive.gallery.ui.theme.LocalGallerySemantics
import com.midrive.gallery.ui.util.formatBytes
import com.midrive.gallery.ui.util.toCloudServiceName
import com.midrive.gallery.ui.util.toShortEngineLabel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeleteConfirmSheet(
    plan: DeletePlan,
    directEnabled: Boolean,
    protectCloudOriginals: Boolean,
    isDeleting: Boolean,
    blockedReason: String? = null,
    engineMode: CloudEngineMode = CloudEngineMode.XIAOMI_GALLERY,
    deleteProgress: DeleteProgressSnapshot? = null,
    focusedReleaseOnly: Boolean = false,
    onCancelDeleting: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    onConfirmDelete: (mode: DeleteMode, directReleaseConfirmed: Boolean) -> Unit,
) {
    val semantics = LocalGallerySemantics.current
    val latestIsDeleting by androidx.compose.runtime.rememberUpdatedState(isDeleting)
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = remember {
            { target ->
                target != androidx.compose.material3.SheetValue.Hidden || !latestIsDeleting
            }
        },
    )
    var confirmingBothStep by remember(plan) { mutableStateOf(false) }
    val supportsTrash = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val localRoute = localDeleteRoute(
        engineMode == CloudEngineMode.XIAOMI_GALLERY, plan.bothCount > 0, plan.hasUnbackedLocalItems,
        supportsTrash, directEnabled, supportsTrash && Environment.isExternalStorageManager(),
    )
    val direct = localRoute == LocalDeleteRoute.DIRECT
    val confirmLocal = plan.hasUnbackedLocalItems || direct
    var confirmingLocalStep by remember(plan, localRoute, engineMode) { mutableStateOf(false) }
    var confirmingCloudOnlyStep by remember(plan) { mutableStateOf(false) }
    var showAllThreeWayOptions by remember(plan, focusedReleaseOnly) { mutableStateOf(!focusedReleaseOnly) }
    var cancelRequested by remember(plan, isDeleting) { mutableStateOf(false) }
    val isGalleryMode = engineMode == CloudEngineMode.XIAOMI_GALLERY
    val cloudServiceName = engineMode.toCloudServiceName()

    ModalBottomSheet(
        onDismissRequest = { if (!isDeleting) onDismiss() },
        sheetState = sheetState,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !isDeleting),
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(
                            if (!showAllThreeWayOptions) semantics.bothContainer
                            else MaterialTheme.colorScheme.primaryContainer,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (!showAllThreeWayOptions) {
                            Icons.Rounded.CleaningServices
                        } else {
                            Icons.Rounded.DeleteOutline
                        },
                        contentDescription = null,
                        tint = if (!showAllThreeWayOptions) semantics.both else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (!showAllThreeWayOptions) "安全释放手机空间" else "三选一安全删除",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        StatusBadgeChip(
                            text = engineMode.toShortEngineLabel(),
                            containerColor = if (isGalleryMode) {
                                semantics.cloudOnlyContainer
                            } else {
                                semantics.bothContainer
                            },
                            contentColor = if (isGalleryMode) {
                                semantics.onCloudOnlyContainer
                            } else {
                                semantics.onBothContainer
                            },
                        )
                    }
                    Text(
                        text = if (!showAllThreeWayOptions) {
                            "共 ${plan.bothCount} 项已同步至${cloudServiceName} · 预计释放 ${formatBytes(plan.releasableLocalBytes)}"
                        } else {
                            "共 ${plan.totalCount} 项：云端+本地 ${plan.bothCount} · 仅本地 ${plan.localOnlyCount} · 仅云端 ${plan.cloudOnlyCount}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Breakdown color pills
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (plan.bothCount > 0) {
                    StatusBadgeChip(
                        text = "云端+本地 ${plan.bothCount}",
                        containerColor = semantics.bothContainer,
                        contentColor = semantics.onBothContainer,
                    )
                }
                if (plan.localOnlyCount > 0) {
                    StatusBadgeChip(
                        text = "仅本地 ${plan.localOnlyCount}",
                        containerColor = semantics.localOnlyContainer,
                        contentColor = semantics.onLocalOnlyContainer,
                    )
                }
                if (plan.cloudOnlyCount > 0) {
                    StatusBadgeChip(
                        text = "仅云端 ${plan.cloudOnlyCount}",
                        containerColor = semantics.cloudOnlyContainer,
                        contentColor = semantics.onCloudOnlyContainer,
                    )
                }
            }

            // Live determinate progress card when deleting/releasing
            if (isDeleting) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, semantics.subtleDivider),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val phaseLabel = when (deleteProgress?.phase) {
                            DeleteProgressPhase.VERIFYING_CLOUD -> "正在并发核验云端原件完整性…"
                            DeleteProgressPhase.RELEASING_LOCAL -> "正在安全释放手机本地文件…"
                            DeleteProgressPhase.DELETING_CLOUD -> "正在移除云端副本…"
                            DeleteProgressPhase.FINALIZING -> "正在刷新相册索引…"
                            null -> "正在执行安全校验与删除操作…"
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = phaseLabel,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                            )
                            if (deleteProgress != null && deleteProgress.total > 0) {
                                Text(
                                    text = "${deleteProgress.completed} / ${deleteProgress.total}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }

                        if (deleteProgress != null && deleteProgress.total > 0) {
                            val fraction = (deleteProgress.completed.toFloat() / deleteProgress.total.toFloat())
                                .coerceIn(0f, 1f)
                            LinearProgressIndicator(
                                progress = { fraction },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(CircleShape),
                                color = semantics.both,
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(CircleShape),
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = deleteProgress?.currentFileName?.takeIf { it.isNotBlank() } ?: "请保持页面在前台，已完成项将实时保存",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if ((deleteProgress?.freedBytes ?: 0L) > 0L) {
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "已腾出 ${formatBytes(deleteProgress!!.freedBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = semantics.both,
                                )
                            }
                        }

                        if (onCancelDeleting != null) {
                            OutlinedButton(
                                onClick = {
                                    cancelRequested = true
                                    onCancelDeleting()
                                },
                                enabled = !cancelRequested,
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, semantics.localOnly.copy(alpha = 0.55f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.StopCircle,
                                    contentDescription = null,
                                    tint = semantics.localOnly,
                                    modifier = Modifier.size(17.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (cancelRequested) "正在安全收尾当前文件…" else "停止剩余项（已释放项不受影响）",
                                    color = semantics.localOnly,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }

            // Safety-blocked feedback banner
            if (!blockedReason.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = semantics.dangerContainer,
                    border = BorderStroke(1.dp, semantics.danger.copy(alpha = 0.4f)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = semantics.danger,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "安全机制已拦截：$blockedReason",
                            style = MaterialTheme.typography.bodySmall,
                            color = semantics.onDangerContainer,
                        )
                    }
                }
            }

            val localAllowed = permitsProtectedDeletion(
                protectCloudOriginals, DeleteMode.LOCAL_ONLY, localRoute, plan.hasUnbackedLocalItems,
            )
            if (protectCloudOriginals) {
                Text(
                    text = when {
                        plan.hasUnbackedLocalItems -> "云端原件保护已开启。为防止系统回收站联动删除，请只选择已备份的项目释放。"
                        plan.bothCount > 0 && !localAllowed -> "云端原件保护已开启。请在设置中授予所有文件访问权限并开启直接释放。"
                        else -> "云端原件保护已开启。若需删除云端文件，可在设置中临时关闭保护。"
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (plan.canDeleteLocalOnly && localAllowed) {
                DeleteOptionCard(
                    icon = Icons.Rounded.CleaningServices,
                    accentColor = semantics.both,
                    containerColor = semantics.bothContainer.copy(alpha = 0.55f),
                    title = when {
                        direct -> "仅删本地原件 · 不进系统回收站"
                        localRoute == LocalDeleteRoute.BLOCKED -> "暂不能释放本地原件"
                        else -> "将本地文件移入系统回收站"
                    },
                    highlight = "本地文件共 ${formatBytes(plan.releasableLocalBytes)}",
                    description = when {
                        !supportsTrash -> "当前系统不支持回收站确认，已停用本地删除。"
                        localRoute == LocalDeleteRoute.BLOCKED ->
                            "为避免系统回收站联动删除云端，已保留原件。需在设置中授予所有文件访问权限并开启直接释放。"
                        direct && isGalleryMode ->
                            "逐项回读完整云端原件并核对本地指纹，建议使用 Wi-Fi。系统相册回显取决于系统版本和同步状态。"
                        direct -> "逐项核对原件后直接删除本地副本，云盘副本保留。"
                        else -> "系统将请求移入回收站。已备份项会先核对云端副本。"
                    },
                    enabled = !isDeleting && localRoute != LocalDeleteRoute.BLOCKED,
                    onClick = {
                        confirmingBothStep = false
                        confirmingCloudOnlyStep = false
                        if (confirmLocal) {
                            confirmingLocalStep = !confirmingLocalStep
                        } else {
                            onConfirmDelete(DeleteMode.LOCAL_ONLY, direct)
                        }
                    },
                    extraContent = {
                        if (!showAllThreeWayOptions && !confirmLocal && localRoute == LocalDeleteRoute.TRASH) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Button(
                                onClick = { onConfirmDelete(DeleteMode.LOCAL_ONLY, direct) },
                                enabled = !isDeleting,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = semantics.both,
                                    contentColor = Color.White,
                                ),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "立即释放 ${formatBytes(plan.releasableLocalBytes)}（保留云端原件）",
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        if (confirmLocal && localRoute != LocalDeleteRoute.BLOCKED) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = semantics.localOnlyContainer,
                                border = BorderStroke(1.dp, semantics.localOnly.copy(alpha = 0.4f)),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.WarningAmber,
                                        contentDescription = null,
                                        tint = semantics.localOnly,
                                        modifier = Modifier.size(16.dp).padding(top = 1.dp),
                                    )
                                    Text(
                                        text = buildString {
                                            if (direct) append("${plan.bothCount} 项已同步文件将直接释放，无法从手机回收站恢复。")
                                            if (plan.hasUnbackedLocalItems) append("另有 ${plan.localOnlyCount} 项未备份，需单独确认移入系统回收站。")
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = semantics.onLocalOnlyContainer,
                                    )
                                }
                            }

                            AnimatedVisibility(visible = confirmingLocalStep) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 10.dp),
                                    horizontalArrangement = Arrangement.End,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    TextButton(
                                        onClick = { confirmingLocalStep = false },
                                        enabled = !isDeleting,
                                    ) {
                                        Text("先不删")
                                    }
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Button(
                                        onClick = { onConfirmDelete(DeleteMode.LOCAL_ONLY, direct) },
                                        enabled = !isDeleting,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = semantics.localOnly,
                                            contentColor = Color.White,
                                        ),
                                        shape = RoundedCornerShape(10.dp),
                                    ) {
                                        Text(if (direct) "确认直接释放" else "确认移入回收站")
                                    }
                                }
                            }
                        }
                    },
                )
            }

            // Option 2: Delete Cloud Only (mandatory 2-step confirmation for ALL cloud deletions!)
            if (!protectCloudOriginals && showAllThreeWayOptions && plan.canDeleteCloudOnly) {
                val isUnbackedCloudRisk = plan.hasUnbackedCloudOnlyItems
                DeleteOptionCard(
                    icon = Icons.Rounded.CloudOff,
                    accentColor = if (isUnbackedCloudRisk) semantics.danger else semantics.cloudOnly,
                    containerColor = if (isUnbackedCloudRisk) {
                        semantics.dangerContainer.copy(alpha = 0.6f)
                    } else {
                        semantics.cloudOnlyContainer.copy(alpha = 0.55f)
                    },
                    title = when {
                        isUnbackedCloudRisk && plan.bothCount == 0 ->
                            "删除云端唯一原件（手机无本地副本）"
                        isUnbackedCloudRisk ->
                            "仅删除$cloudServiceName（含 ${plan.cloudOnlyCount} 项仅云端原件）"
                        else ->
                            "仅删除$cloudServiceName（保留手机本地）"
                    },
                    highlight = "预计释放云端空间 ${formatBytes(plan.releasableCloudBytes)}",
                    description = when {
                        isUnbackedCloudRisk && plan.bothCount == 0 ->
                            "高危操作：所选 ${plan.cloudOnlyCount} 项仅存在于$cloudServiceName，本机并无原件副本！继续将从云端移除唯一原片。"
                        isUnbackedCloudRisk && isGalleryMode ->
                            "含 ${plan.cloudOnlyCount} 项仅云端原件（本机无原图）！其余 ${plan.bothCount} 项本地原图会先保存至 Pictures 或 Movies 下的「云翼本地保留」。其他应用仍可能同步该目录。"
                        isUnbackedCloudRisk ->
                            "含 ${plan.cloudOnlyCount} 项仅云盘原件（本机无副本）！其余 ${plan.bothCount} 项本地保留并加入防自动上传列表。"
                        isGalleryMode ->
                            "将先把同步目录中的本地原件保存至 Pictures 或 Movies 下的「云翼本地保留」，再删除云相册副本。其他应用仍可能同步该目录。"
                        else ->
                            "仅移入小米云盘回收站，本地完整保留 · 自动加入「防自动上传列表」，不会被后台重复传回云盘。"
                    },
                    enabled = !isDeleting,
                    onClick = {
                        confirmingBothStep = false
                        confirmingLocalStep = false
                        confirmingCloudOnlyStep = !confirmingCloudOnlyStep
                    },
                    extraContent = {
                        if (isUnbackedCloudRisk) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = semantics.danger.copy(alpha = 0.14f),
                                border = BorderStroke(1.dp, semantics.danger.copy(alpha = 0.4f)),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.WarningAmber,
                                        contentDescription = null,
                                        tint = semantics.danger,
                                        modifier = Modifier.size(16.dp).padding(top = 1.dp),
                                    )
                                    Text(
                                        text = "警告：其中 ${plan.cloudOnlyCount} 项为「仅云端」文件，本机没有原图副本！删除云端将导致您失去唯一原件（请先「下载原图」或确认后再删除）。",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        color = semantics.onDangerContainer,
                                    )
                                }
                            }
                        }

                        AnimatedVisibility(visible = confirmingCloudOnlyStep) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (!isUnbackedCloudRisk) {
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = semantics.cloudOnly.copy(alpha = 0.12f),
                                        border = BorderStroke(1.dp, semantics.cloudOnly.copy(alpha = 0.35f)),
                                    ) {
                                        Text(
                                            text = "二次确认：即将从${cloudServiceName}删除这 ${plan.bothCount} 项云端副本（本地原件将保留并加入防自动上传列表）。",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                            color = semantics.onCloudOnlyContainer,
                                            modifier = Modifier.padding(10.dp),
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    TextButton(
                                        onClick = { confirmingCloudOnlyStep = false },
                                        enabled = !isDeleting,
                                    ) {
                                        Text("先不删")
                                    }
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Button(
                                        onClick = { onConfirmDelete(DeleteMode.CLOUD_ONLY, false) },
                                        enabled = !isDeleting,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = if (isUnbackedCloudRisk) semantics.danger else semantics.cloudOnly,
                                            contentColor = Color.White,
                                        ),
                                        shape = RoundedCornerShape(10.dp),
                                    ) {
                                        Text(
                                            text = if (isUnbackedCloudRisk) "确认删除云端原件" else "确认仅删云端",
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                }
                            }
                        }
                    },
                )
            }

            // Option 3: Delete Both Local and Cloud (with mandatory 2-step confirmation)
            if (!protectCloudOriginals && showAllThreeWayOptions && supportsTrash && plan.canDeleteBoth) {
                DeleteOptionCard(
                    icon = Icons.Rounded.DeleteForever,
                    accentColor = semantics.danger,
                    containerColor = semantics.dangerContainer.copy(alpha = 0.65f),
                    title = "本地与${cloudServiceName}一起删除",
                    highlight = "同时移除本地与云端副本（共 ${plan.totalCount} 项）",
                    description = if (isGalleryMode) {
                        "高危操作：本地文件移入手机系统回收站，云端副本将从小米云相册移除。"
                    } else {
                        "高危操作：本地文件移入手机系统回收站，云盘文件移入云盘回收站。"
                    },
                    enabled = !isDeleting,
                    onClick = {
                        confirmingLocalStep = false
                        confirmingCloudOnlyStep = false
                        confirmingBothStep = !confirmingBothStep
                    },
                    extraContent = {
                        AnimatedVisibility(visible = confirmingBothStep) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = semantics.danger.copy(alpha = 0.14f),
                                ) {
                                    Text(
                                        text = "二次确认：请确认要同时删除这 ${plan.totalCount} 项的本地和${cloudServiceName}文件，避免误删珍贵回忆。",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        color = semantics.onDangerContainer,
                                        modifier = Modifier.padding(10.dp),
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    OutlinedButton(
                                        onClick = { confirmingBothStep = false },
                                        enabled = !isDeleting,
                                        shape = RoundedCornerShape(10.dp),
                                    ) {
                                        Text("取消")
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Button(
                                        onClick = { onConfirmDelete(DeleteMode.BOTH, false) },
                                        enabled = !isDeleting,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = semantics.danger,
                                            contentColor = Color.White,
                                        ),
                                        shape = RoundedCornerShape(10.dp),
                                    ) {
                                        Text("确认双向删除", fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                    },
                )
            }

            if (!protectCloudOriginals && !showAllThreeWayOptions && !isDeleting && (plan.canDeleteCloudOnly || plan.canDeleteBoth)) {
                TextButton(
                    onClick = { showAllThreeWayOptions = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "查看其他删除选项",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            OutlinedButton(
                onClick = onDismiss,
                enabled = !isDeleting,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text("取消")
            }
        }
    }
}

@Composable
private fun DeleteOptionCard(
    icon: ImageVector,
    accentColor: Color,
    containerColor: Color,
    title: String,
    highlight: String,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
    extraContent: (@Composable () -> Unit)? = null,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = containerColor,
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.35f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = highlight,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = accentColor,
                    )
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp).size(20.dp),
                )
            }
            extraContent?.invoke()
        }
    }
}
