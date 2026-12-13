package com.midrive.gallery.ui.state

import android.content.IntentSender
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.midrive.core.micloud.model.CloudEngineMode
import com.midrive.core.micloud.model.CloudTrashItem
import com.midrive.gallery.domain.AccountUiState
import com.midrive.gallery.domain.AlbumSummary
import com.midrive.gallery.domain.AppSettings
import com.midrive.gallery.domain.DeleteExecutionResult
import com.midrive.gallery.domain.DeleteMode
import com.midrive.gallery.domain.DeletePlan
import com.midrive.gallery.domain.DeleteProgressSnapshot
import com.midrive.gallery.domain.DisplayFilter
import com.midrive.gallery.domain.DisplayState
import com.midrive.gallery.domain.GalleryRepositoryApi
import com.midrive.gallery.domain.MediaCounts
import com.midrive.gallery.domain.SyncProgressSnapshot
import com.midrive.gallery.domain.UnifiedMediaItem
import com.midrive.gallery.domain.UploadExclusionEntry
import com.midrive.gallery.ui.util.formatBytes
import com.midrive.gallery.ui.util.formatDayBucket
import com.midrive.gallery.ui.util.toCloudServiceName
import com.midrive.gallery.ui.util.toEngineDisplayName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

inline fun <reified VM : ViewModel> singleViewModelFactory(
    crossinline creator: () -> VM,
): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(VM::class.java)) {
            return creator() as T
        }
        throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
}

data class TimelineDateGroup(
    val dayBucket: Int,
    val headerLabel: String,
    val items: List<UnifiedMediaItem>,
)

data class SelectionStats(
    val count: Int = 0,
    val totalBytes: Long = 0L,
    val bothCount: Int = 0,
    val localOnlyCount: Int = 0,
)

internal fun formatDeleteCompletedMessage(
    result: DeleteExecutionResult.Completed,
    engineMode: CloudEngineMode = CloudEngineMode.XIAOMI_GALLERY,
): String {
    val isGallery = engineMode == CloudEngineMode.XIAOMI_GALLERY
    val base = when (result.mode) {
        DeleteMode.LOCAL_ONLY -> when {
            result.directlyDeleted -> "已直接删除 ${result.succeededCount} 项本地副本，未移入系统回收站"
            result.usedNativeCloudRelease -> {
                val freedLabel = if (result.freedBytes > 0L) "（腾出 ${formatBytes(result.freedBytes)}）" else ""
                "已处理 ${result.succeededCount} 项本地文件$freedLabel，请在云相册核对原件"
            }
            isGallery -> "已将 ${result.succeededCount} 项移入手机系统回收站，小米云相册副本保留"
            else -> "已将 ${result.succeededCount} 项移入手机系统回收站，小米云盘副本保留"
        }
        DeleteMode.CLOUD_ONLY -> when {
            result.hadUnbackedCloudOnly && isGallery ->
                "已从小米云相册移除 ${result.succeededCount} 项（含仅云端原件，已同步项的本地副本已保留）"
            result.hadUnbackedCloudOnly ->
                "已将 ${result.succeededCount} 项移入云盘回收站（含仅云端原件，可在回收站找回）"
            isGallery ->
                "已从小米云相册删除 ${result.succeededCount} 项，本地原图已安全保留并加入排重列表"
            else ->
                "已将 ${result.succeededCount} 项移入云盘回收站，并加入防自动上传列表"
        }
        DeleteMode.BOTH -> if (isGallery) {
            "已双向删除 ${result.succeededCount} 项（手机本地与小米云相册均已移除）"
        } else {
            "已双向删除 ${result.succeededCount} 项（本地与云盘均已移入回收站）"
        }
    }
    val skippedPart = if (result.skippedCount > 0) "，跳过 ${result.skippedCount} 项" else ""
    val cancelledPart = if (result.cancelledRemainingCount > 0) "，已停止剩余 ${result.cancelledRemainingCount} 项" else ""
    val failPart = if (result.failedReasons.isNotEmpty()) "（失败：${result.failedReasons.first()}）" else ""
    return "$base$skippedPart$cancelledPart$failPart"
}

@OptIn(ExperimentalCoroutinesApi::class)
class TimelineViewModel(
    private val repository: GalleryRepositoryApi,
    val bucketFilter: String? = null,
    initialFilter: DisplayFilter = DisplayFilter.ALL,
) : ViewModel() {

    private val _filter = MutableStateFlow(initialFilter)
    val filter: StateFlow<DisplayFilter> = _filter.asStateFlow()

    private val _selectedIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedIds: StateFlow<Set<String>> = _selectedIds.asStateFlow()

    val isSelectionMode: StateFlow<Boolean> = _selectedIds
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val syncProgress: StateFlow<SyncProgressSnapshot> = repository.syncProgress
    val deleteProgress: StateFlow<DeleteProgressSnapshot?> = repository.deleteProgress
    val accountState: StateFlow<AccountUiState> = repository.accountState
    val settings: StateFlow<AppSettings> = repository.settings

    val pendingOperationCount: StateFlow<Int> = repository.observePendingOperationCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val mediaCounts: StateFlow<MediaCounts> = if (bucketFilter == null) {
        repository.observeMediaCounts()
    } else {
        repository.observeAlbumItems(bucketFilter, DisplayFilter.ALL)
            .map { items ->
                var allCount = 0
                var localOnly = 0
                var cloudOnly = 0
                var both = 0
                var releasableBytes = 0L
                for (item in items) {
                    if (item.displayState == DisplayState.LOCAL_ONLY && item.isSlimThumbnail) continue
                    allCount++
                    when (item.displayState) {
                        DisplayState.LOCAL_ONLY -> if (!item.isSlimThumbnail) localOnly++
                        DisplayState.CLOUD_ONLY -> cloudOnly++
                        DisplayState.BOTH -> {
                            both++
                            releasableBytes += item.sizeBytes.coerceAtLeast(0L)
                        }
                    }
                }
                MediaCounts(
                    allCount = allCount,
                    localOnlyCount = localOnly,
                    cloudOnlyCount = cloudOnly,
                    bothCount = both,
                    releasableLocalBytes = releasableBytes,
                )
            }
            .flowOn(Dispatchers.Default)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MediaCounts())

    val flatItems: StateFlow<List<UnifiedMediaItem>> = _filter
        .flatMapLatest { activeFilter ->
            if (bucketFilter == null) {
                repository.observeTimelineItems(activeFilter)
            } else {
                repository.observeAlbumItems(bucketFilter, activeFilter)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val selectionStats: StateFlow<SelectionStats> = combine(_selectedIds, flatItems) { selected, items ->
        if (selected.isEmpty()) {
            SelectionStats()
        } else {
            var count = 0
            var totalBytes = 0L
            var bothCount = 0
            var localOnlyCount = 0
            for (item in items) {
                if (item.unifiedId in selected) {
                    count++
                    totalBytes += item.sizeBytes.coerceAtLeast(0L)
                    if (item.displayState == DisplayState.BOTH) bothCount++
                    if (item.displayState == DisplayState.LOCAL_ONLY && !item.isSlimThumbnail) localOnlyCount++
                }
            }
            SelectionStats(
                count = count,
                totalBytes = totalBytes,
                bothCount = bothCount,
                localOnlyCount = localOnlyCount,
            )
        }
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SelectionStats())

    val timelineItems: StateFlow<List<TimelineDateGroup>> = flatItems
        .map { items ->
            items.groupBy { it.dayBucket }
                .map { (bucket, groupItems) ->
                    TimelineDateGroup(
                        dayBucket = bucket,
                        headerLabel = formatDayBucket(bucket),
                        items = groupItems,
                    )
                }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _activeDeletePlan = MutableStateFlow<DeletePlan?>(null)
    val activeDeletePlan: StateFlow<DeletePlan?> = _activeDeletePlan.asStateFlow()

    private val _focusedReleaseMode = MutableStateFlow(false)
    val focusedReleaseMode: StateFlow<Boolean> = _focusedReleaseMode.asStateFlow()

    private val _deleteBlockedMessage = MutableStateFlow<String?>(null)
    val deleteBlockedMessage: StateFlow<String?> = _deleteBlockedMessage.asStateFlow()

    private val _isDeleting = MutableStateFlow(false)
    val isDeleting: StateFlow<Boolean> = _isDeleting.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    var hasTriggeredInitialLocalScan: Boolean = false
        private set

    private var currentRefreshIncludesCloud = false
    private var currentRefreshForcesCloud = false
    private var pendingCloudRefresh = false
    private var pendingForceCloudSync = false

    private val _pendingLocalIntentSender = Channel<Pair<String, IntentSender>>(Channel.BUFFERED)
    val pendingLocalIntentSender: Flow<Pair<String, IntentSender>> = _pendingLocalIntentSender.receiveAsFlow()

    private val _snackbarMessage = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val snackbarMessage: SharedFlow<String> = _snackbarMessage.asSharedFlow()

    init {
        // Automatically pull fresh cloud index whenever user transitions from logged out -> logged in.
        if (bucketFilter == null) {
            viewModelScope.launch {
                var previousLoggedIn = accountState.value.isLoggedIn
                accountState.map { it.isLoggedIn }.distinctUntilChanged().collect { loggedIn ->
                    if (loggedIn && !previousLoggedIn) {
                        refresh(includeCloud = true)
                    }
                    previousLoggedIn = loggedIn
                }
            }
        }
    }

    fun triggerInitialLocalScanIfNeeded(includeCloud: Boolean) {
        if (hasTriggeredInitialLocalScan) return
        hasTriggeredInitialLocalScan = true
        refresh(includeCloud = includeCloud, forceCloudSync = false)
    }

    fun setFilter(newFilter: DisplayFilter) {
        _filter.value = newFilter
        // Drop selected IDs that are no longer visible under the new filter
        _selectedIds.value = emptySet()
    }

    fun toggleSelect(unifiedId: String) {
        _selectedIds.update { current ->
            if (unifiedId in current) current - unifiedId else current + unifiedId
        }
    }

    fun toggleSelectGroup(group: TimelineDateGroup) {
        val groupIds = group.items.map { it.unifiedId }.toSet()
        _selectedIds.update { current ->
            if (groupIds.all { it in current }) current - groupIds else current + groupIds
        }
    }

    fun selectAllVisible() {
        val allVisible = flatItems.value.map { it.unifiedId }.toSet()
        _selectedIds.value = if (_selectedIds.value.size == allVisible.size && allVisible.isNotEmpty()) {
            emptySet()
        } else {
            allVisible
        }
    }

    fun clearSelection() {
        _selectedIds.value = emptySet()
    }

    fun requestDelete(items: List<UnifiedMediaItem>, focusedReleaseOnly: Boolean = false) {
        if (items.isEmpty()) return
        _focusedReleaseMode.value = focusedReleaseOnly
        _deleteBlockedMessage.value = null
        _activeDeletePlan.value = repository.buildDeletePlan(items)
    }

    fun requestDeleteSelected() {
        val selected = _selectedIds.value
        if (selected.isEmpty()) return
        val items = flatItems.value.filter { it.unifiedId in selected }
        requestDelete(items, focusedReleaseOnly = false)
    }

    fun requestReleaseLocalOnlySelected() {
        val selected = _selectedIds.value
        if (selected.isEmpty()) return
        val bothItems = flatItems.value.filter {
            it.unifiedId in selected && it.displayState == DisplayState.BOTH
        }
        if (bothItems.isEmpty()) {
            _snackbarMessage.tryEmit("所选项目中暂无「云端+本地」可释放文件，请先备份或点「删除」")
            return
        }
        requestDelete(bothItems, focusedReleaseOnly = true)
    }

    fun requestSmartReclaim(
        videosOnly: Boolean = false,
        olderThanDays: Int? = null,
        bucketName: String? = bucketFilter,
        limit: Int = 500,
    ) {
        if (_isDeleting.value) return
        viewModelScope.launch {
            val candidates = repository.queryReclaimableItems(
                videosOnly = videosOnly,
                olderThanDays = olderThanDays,
                bucketName = bucketName,
                limit = limit,
            )
            if (candidates.isEmpty()) {
                _snackbarMessage.tryEmit("当前筛选条件下没有可安全释放的已同步文件")
            } else {
                requestDelete(candidates, focusedReleaseOnly = true)
            }
        }
    }

    fun cancelActiveDelete() {
        repository.cancelActiveDelete()
    }

    fun dismissDeleteSheet() {
        if (!_isDeleting.value) {
            _activeDeletePlan.value = null
            _focusedReleaseMode.value = false
            _deleteBlockedMessage.value = null
        }
    }

    fun confirmDelete(mode: DeleteMode, directReleaseConfirmed: Boolean = false) {
        val plan = _activeDeletePlan.value ?: return
        if (_isDeleting.value) return
        viewModelScope.launch {
            _isDeleting.value = true
            _deleteBlockedMessage.value = null
            try {
                val result = repository.executeDelete(
                    items = plan.items,
                    mode = mode,
                    directReleaseConfirmed = directReleaseConfirmed,
                )
                handleDeleteResult(result)
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("删除失败：${e.message ?: "未知错误"}")
            } finally {
                _isDeleting.value = false
            }
        }
    }

    fun onLocalDeleteApproval(batchId: String, approved: Boolean) {
        viewModelScope.launch {
            _isDeleting.value = true
            try {
                val result = repository.continueAfterLocalApproval(batchId, approved)
                handleDeleteResult(result)
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("本地删除确认处理失败：${e.message ?: "未知错误"}")
            } finally {
                _isDeleting.value = false
            }
        }
    }

    private suspend fun handleDeleteResult(result: DeleteExecutionResult) {
        when (result) {
            is DeleteExecutionResult.Completed -> {
                _activeDeletePlan.value = null
                _focusedReleaseMode.value = false
                _selectedIds.value = emptySet()
                _snackbarMessage.tryEmit(
                    formatDeleteCompletedMessage(result, settings.value.cloudEngineMode),
                )
            }
            is DeleteExecutionResult.NeedsLocalPermission -> {
                _activeDeletePlan.value = null
                _focusedReleaseMode.value = false
                _pendingLocalIntentSender.trySend(result.pendingBatchId to result.intentSender)
            }
            is DeleteExecutionResult.Blocked -> {
                _deleteBlockedMessage.value = result.reason
                // Refresh plan from live DB in case ghost cloud rows were pruned during verification.
                val prevPlan = _activeDeletePlan.value
                if (prevPlan != null) {
                    val refreshed = prevPlan.items.mapNotNull { repository.getItemById(it.unifiedId) }
                    _activeDeletePlan.value = if (refreshed.isNotEmpty()) {
                        repository.buildDeletePlan(refreshed)
                    } else {
                        null
                    }
                }
                _snackbarMessage.tryEmit("安全拦截：${result.reason}")
            }
        }
    }

    fun backupSelected() {
        val selected = _selectedIds.value
        if (selected.isEmpty()) return
        val cloudName = settings.value.cloudEngineMode.toCloudServiceName()
        if (!accountState.value.isLoggedIn) {
            _snackbarMessage.tryEmit("请先登录小米账号后再备份到$cloudName")
            return
        }
        val selectedLocalItems = flatItems.value.filter {
            it.unifiedId in selected && it.displayState == DisplayState.LOCAL_ONLY
        }
        val localItems = selectedLocalItems.filter { !it.isSlimThumbnail }
        if (localItems.isEmpty()) {
            val msg = if (selectedLocalItems.isNotEmpty()) {
                "所选文件均为小米云端官方缩略图，已拦截防重复上传"
            } else {
                "所选项目均已备份在${cloudName}中"
            }
            _snackbarMessage.tryEmit(msg)
            return
        }
        viewModelScope.launch {
            val result = repository.backupSelectedItems(localItems.map { it.unifiedId })
            result.onSuccess { count ->
                _selectedIds.value = emptySet()
                if (count > 0) {
                    _snackbarMessage.tryEmit("已将 $count 项加入${cloudName}备份队列")
                } else {
                    _snackbarMessage.tryEmit("所选项目已存在或已跳过上传")
                }
            }.onFailure { err ->
                _snackbarMessage.tryEmit("加入备份队列失败：${err.message ?: "未知错误"}")
            }
        }
    }

    fun startPendingBackupNow() {
        val cloudName = settings.value.cloudEngineMode.toCloudServiceName()
        if (!accountState.value.isLoggedIn) {
            _snackbarMessage.tryEmit("请先登录小米账号后再备份到$cloudName")
            return
        }
        viewModelScope.launch {
            val result = repository.backupPendingCandidatesNow()
            result.onSuccess { count ->
                if (count > 0) {
                    _snackbarMessage.tryEmit("已完成上传 $count 项至$cloudName")
                } else {
                    _snackbarMessage.tryEmit("当前暂无需要上传的新照片")
                }
            }.onFailure { err ->
                _snackbarMessage.tryEmit("上传提示：${err.message ?: "未知错误"}")
            }
        }
    }

    fun refresh(includeCloud: Boolean = true, forceCloudSync: Boolean = true) {
        hasTriggeredInitialLocalScan = true
        val shouldIncludeCloud = includeCloud && accountState.value.isLoggedIn
        if (_isRefreshing.value) {
            if (shouldIncludeCloud && (!currentRefreshIncludesCloud || (forceCloudSync && !currentRefreshForcesCloud))) {
                pendingCloudRefresh = true
                if (forceCloudSync) {
                    pendingForceCloudSync = true
                }
            }
            return
        }
        viewModelScope.launch {
            _isRefreshing.value = true
            currentRefreshIncludesCloud = shouldIncludeCloud
            currentRefreshForcesCloud = shouldIncludeCloud && forceCloudSync
            try {
                repository.triggerFullRefresh(
                    includeCloud = shouldIncludeCloud,
                    forceCloudSync = forceCloudSync,
                )
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("刷新失败：${e.message ?: "请检查网络"}")
            } finally {
                val needsCloudFollowUp = pendingCloudRefresh && accountState.value.isLoggedIn
                val followUpForce = pendingForceCloudSync
                pendingCloudRefresh = false
                pendingForceCloudSync = false
                currentRefreshIncludesCloud = false
                currentRefreshForcesCloud = false
                _isRefreshing.value = false
                if (needsCloudFollowUp) {
                    refresh(includeCloud = true, forceCloudSync = followUpForce)
                }
            }
        }
    }

    fun switchCloudEngine(mode: CloudEngineMode) {
        if (settings.value.cloudEngineMode == mode) return
        viewModelScope.launch {
            try {
                repository.switchCloudEngine(mode)
                _snackbarMessage.tryEmit("已切换为${mode.toEngineDisplayName()}，正在同步云端索引")
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("切换云端引擎失败：${e.message ?: "未知错误"}")
            }
        }
    }

    fun refreshQuota() {
        viewModelScope.launch {
            try {
                repository.refreshQuota()
                    .onSuccess { _snackbarMessage.tryEmit("已更新小米云空间容量信息") }
                    .onFailure { _snackbarMessage.tryEmit("获取容量失败：${it.message ?: "请检查登录状态"}") }
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("获取容量失败：${e.message ?: "请检查登录状态"}")
            }
        }
    }

    fun cycleGridColumns() {
        viewModelScope.launch {
            repository.updateSettings { current ->
                val next = when (current.gridColumnCount) {
                    3 -> 4
                    4 -> 5
                    else -> 3
                }
                current.copy(gridColumnCount = next)
            }
        }
    }

    fun dismissHyperOsWarning() {
        viewModelScope.launch {
            repository.updateSettings { it.copy(hyperOsConflictWarningDismissed = true) }
        }
    }
}

class ViewerViewModel(
    private val repository: GalleryRepositoryApi,
    private val initialUnifiedId: String,
    filter: DisplayFilter,
    bucketName: String?,
) : ViewModel() {

    private val _fallbackItem = MutableStateFlow<UnifiedMediaItem?>(null)
    private var hasSeenLiveItems = false

    private val sourceFlow: Flow<List<UnifiedMediaItem>> = if (bucketName == null) {
        repository.observeTimelineItems(filter)
    } else {
        repository.observeAlbumItems(bucketName, filter)
    }

    val items: StateFlow<List<UnifiedMediaItem>> = combine(
        sourceFlow,
        _fallbackItem,
    ) { list, fallback ->
        if (list.isNotEmpty()) {
            if (!hasSeenLiveItems) {
                hasSeenLiveItems = true
                _fallbackItem.value = null
            }
            list
        } else if (hasSeenLiveItems) {
            emptyList()
        } else {
            listOfNotNull(fallback)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val accountState: StateFlow<AccountUiState> = repository.accountState
    val settings: StateFlow<AppSettings> = repository.settings
    val deleteProgress: StateFlow<DeleteProgressSnapshot?> = repository.deleteProgress

    private val _activeDeletePlan = MutableStateFlow<DeletePlan?>(null)
    val activeDeletePlan: StateFlow<DeletePlan?> = _activeDeletePlan.asStateFlow()

    private val _focusedReleaseMode = MutableStateFlow(false)
    val focusedReleaseMode: StateFlow<Boolean> = _focusedReleaseMode.asStateFlow()

    private val _deleteBlockedMessage = MutableStateFlow<String?>(null)
    val deleteBlockedMessage: StateFlow<String?> = _deleteBlockedMessage.asStateFlow()

    private val _isActionBusy = MutableStateFlow(false)
    val isActionBusy: StateFlow<Boolean> = _isActionBusy.asStateFlow()

    private val _downloadingItemId = MutableStateFlow<String?>(null)
    val downloadingItemId: StateFlow<String?> = _downloadingItemId.asStateFlow()

    private val _pendingLocalIntentSender = Channel<Pair<String, IntentSender>>(Channel.BUFFERED)
    val pendingLocalIntentSender: Flow<Pair<String, IntentSender>> = _pendingLocalIntentSender.receiveAsFlow()

    private val _snackbarMessage = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val snackbarMessage: SharedFlow<String> = _snackbarMessage.asSharedFlow()

    init {
        viewModelScope.launch {
            if (!hasSeenLiveItems) {
                _fallbackItem.value = repository.getItemById(initialUnifiedId)
            }
        }
    }

    fun uploadToCloud(item: UnifiedMediaItem) {
        if (!accountState.value.isLoggedIn) {
            _snackbarMessage.tryEmit("请先登录小米账号后再上传")
            return
        }
        if (item.isSlimThumbnail) {
            _snackbarMessage.tryEmit("该文件为小米云端官方缩略图，无需重复上传")
            return
        }
        if (_isActionBusy.value || _downloadingItemId.value != null) return
        val cloudName = settings.value.cloudEngineMode.toCloudServiceName()
        viewModelScope.launch {
            _isActionBusy.value = true
            try {
                repository.backupSelectedItems(listOf(item.unifiedId))
                    .onSuccess { count ->
                        _fallbackItem.value = null
                        if (count > 0) {
                            _snackbarMessage.tryEmit("已上传「${item.displayName}」至$cloudName")
                        } else {
                            _snackbarMessage.tryEmit("「${item.displayName}」已存在或已跳过上传")
                        }
                    }
                    .onFailure { _snackbarMessage.tryEmit("上传失败：${it.message ?: "未知错误"}") }
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("上传失败：${e.message ?: "未知错误"}")
            } finally {
                _isActionBusy.value = false
            }
        }
    }

    fun downloadOriginal(item: UnifiedMediaItem) {
        if (_isActionBusy.value || _downloadingItemId.value != null) return
        viewModelScope.launch {
            _downloadingItemId.value = item.unifiedId
            try {
                repository.downloadCloudItemToLocal(item.unifiedId)
                    .onSuccess {
                        _fallbackItem.value = null
                        _snackbarMessage.tryEmit("原图已保存到本地")
                    }
                    .onFailure { err ->
                        _snackbarMessage.tryEmit("下载失败：${err.message ?: "未知错误"}")
                    }
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("下载失败：${e.message ?: "未知错误"}")
            } finally {
                _downloadingItemId.value = null
            }
        }
    }

    fun downloadOriginalForShare(
        item: UnifiedMediaItem,
        onReadyToShare: (UnifiedMediaItem) -> Unit,
    ) {
        if (_isActionBusy.value || _downloadingItemId.value != null) return
        viewModelScope.launch {
            _downloadingItemId.value = item.unifiedId
            _snackbarMessage.tryEmit("正在下载原文件用于分享…")
            try {
                repository.downloadCloudItemToLocal(item.unifiedId)
                    .onSuccess {
                        _fallbackItem.value = null
                        val refreshed = repository.getItemById(item.unifiedId)
                        if (refreshed != null && !refreshed.localContentUri.isNullOrBlank()) {
                            onReadyToShare(refreshed)
                        } else {
                            _snackbarMessage.tryEmit("原文件已保存，请再次点击发送")
                        }
                    }
                    .onFailure { err ->
                        _snackbarMessage.tryEmit("下载原文件失败：${err.message ?: "未知错误"}")
                    }
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("下载原文件失败：${e.message ?: "未知错误"}")
            } finally {
                _downloadingItemId.value = null
            }
        }
    }

    fun downloadToLocal(item: UnifiedMediaItem) = downloadOriginal(item)

    fun requestDelete(item: UnifiedMediaItem) {
        _focusedReleaseMode.value = false
        _deleteBlockedMessage.value = null
        _activeDeletePlan.value = repository.buildDeletePlan(listOf(item))
    }

    fun requestReleaseLocalOnly(item: UnifiedMediaItem) {
        _focusedReleaseMode.value = true
        _deleteBlockedMessage.value = null
        _activeDeletePlan.value = repository.buildDeletePlan(listOf(item))
    }

    fun cancelActiveDelete() {
        repository.cancelActiveDelete()
    }

    fun dismissDeleteSheet() {
        if (!_isActionBusy.value) {
            _activeDeletePlan.value = null
            _focusedReleaseMode.value = false
            _deleteBlockedMessage.value = null
        }
    }

    fun confirmDelete(mode: DeleteMode, directReleaseConfirmed: Boolean = false) {
        val plan = _activeDeletePlan.value ?: return
        if (_isActionBusy.value) return
        viewModelScope.launch {
            _isActionBusy.value = true
            _deleteBlockedMessage.value = null
            try {
                val result = repository.executeDelete(plan.items, mode, directReleaseConfirmed)
                handleDeleteResult(result)
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("删除失败：${e.message ?: "未知错误"}")
            } finally {
                _isActionBusy.value = false
            }
        }
    }

    fun onLocalDeleteApproval(batchId: String, approved: Boolean) {
        viewModelScope.launch {
            _isActionBusy.value = true
            try {
                val result = repository.continueAfterLocalApproval(batchId, approved)
                handleDeleteResult(result)
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("删除确认失败：${e.message ?: "未知错误"}")
            } finally {
                _isActionBusy.value = false
            }
        }
    }

    private suspend fun handleDeleteResult(result: DeleteExecutionResult) {
        when (result) {
            is DeleteExecutionResult.Completed -> {
                _activeDeletePlan.value = null
                _focusedReleaseMode.value = false
                _fallbackItem.value = null
                _snackbarMessage.tryEmit(
                    formatDeleteCompletedMessage(result, settings.value.cloudEngineMode),
                )
            }
            is DeleteExecutionResult.NeedsLocalPermission -> {
                _activeDeletePlan.value = null
                _focusedReleaseMode.value = false
                _pendingLocalIntentSender.trySend(result.pendingBatchId to result.intentSender)
            }
            is DeleteExecutionResult.Blocked -> {
                _deleteBlockedMessage.value = result.reason
                val prevPlan = _activeDeletePlan.value
                if (prevPlan != null) {
                    val refreshed = prevPlan.items.mapNotNull { repository.getItemById(it.unifiedId) }
                    _activeDeletePlan.value = if (refreshed.isNotEmpty()) {
                        repository.buildDeletePlan(refreshed)
                    } else {
                        null
                    }
                }
                _snackbarMessage.tryEmit("安全拦截：${result.reason}")
            }
        }
    }
}

data class LoginUiState(
    val phone: String = "",
    val smsCode: String = "",
    val smsSent: Boolean = false,
    val smsCooldownSec: Int = 0,
    val isSendingSms: Boolean = false,
    val isVerifying: Boolean = false,
    val qrUrl: String? = null,
    val qrRemainingSec: Int = 0,
    val isQrLoading: Boolean = false,
    val qrStatusMessage: String = "点击生成小米账号登录二维码",
    val manualUserId: String = "",
    val manualServiceToken: String = "",
    val manualPassToken: String = "",
    val manualSlh: String = "",
    val manualPh: String = "",
    val errorMessage: String? = null,
    val infoMessage: String? = null,
    val loginSuccess: Boolean = false,
)

class LoginViewModel(
    private val repository: GalleryRepositoryApi,
) : ViewModel() {

    private val _uiState = MutableStateFlow(LoginUiState())
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

    private var smsTimerJob: Job? = null
    private var qrPollJob: Job? = null
    private var qrTimerJob: Job? = null

    fun updatePhone(value: String) {
        val digits = value.filter { it.isDigit() }.take(11)
        _uiState.update { it.copy(phone = digits, errorMessage = null) }
    }

    fun updateSmsCode(value: String) {
        val digits = value.filter { it.isDigit() }.take(8)
        _uiState.update { it.copy(smsCode = digits, errorMessage = null) }
    }

    fun updateManualUserId(value: String) {
        _uiState.update { it.copy(manualUserId = value.trim(), errorMessage = null) }
    }

    fun updateManualServiceToken(value: String) {
        _uiState.update { it.copy(manualServiceToken = value.trim(), errorMessage = null) }
    }

    fun updateManualPassToken(value: String) {
        _uiState.update { it.copy(manualPassToken = value.trim(), errorMessage = null) }
    }

    fun updateManualSlh(value: String) {
        _uiState.update { it.copy(manualSlh = value.trim(), errorMessage = null) }
    }

    fun updateManualPh(value: String) {
        _uiState.update { it.copy(manualPh = value.trim(), errorMessage = null) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null, infoMessage = null) }
    }

    fun reportError(message: String) {
        _uiState.update { it.copy(errorMessage = message) }
    }

    fun sendSmsCode() {
        val phone = _uiState.value.phone
        if (phone.length != 11 || !phone.startsWith("1")) {
            _uiState.update { it.copy(errorMessage = "请输入正确的 11 位中国大陆手机号") }
            return
        }
        if (_uiState.value.isSendingSms || _uiState.value.smsCooldownSec > 0) return

        viewModelScope.launch {
            _uiState.update { it.copy(isSendingSms = true, errorMessage = null, infoMessage = null) }
            repository.requestSmsCode(phone)
                .onSuccess { cooldown ->
                    val actualCooldown = if (cooldown > 0) cooldown else 60
                    _uiState.update {
                        it.copy(
                            isSendingSms = false,
                            smsSent = true,
                            smsCooldownSec = actualCooldown,
                            infoMessage = "短信验证码已发送至 $phone",
                        )
                    }
                    startSmsCooldown(actualCooldown)
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isSendingSms = false,
                            errorMessage = err.message ?: "发送短信验证码失败，可尝试网页或扫码登录",
                        )
                    }
                }
        }
    }

    private fun startSmsCooldown(seconds: Int) {
        smsTimerJob?.cancel()
        smsTimerJob = viewModelScope.launch {
            var remaining = seconds
            while (remaining > 0) {
                delay(1_000L)
                remaining--
                _uiState.update { it.copy(smsCooldownSec = remaining) }
            }
        }
    }

    fun verifySmsLogin() {
        val state = _uiState.value
        if (state.phone.length != 11) {
            _uiState.update { it.copy(errorMessage = "请输入 11 位手机号") }
            return
        }
        if (state.smsCode.length < 4) {
            _uiState.update { it.copy(errorMessage = "请输入收到的短信验证码") }
            return
        }
        if (state.isVerifying) return

        viewModelScope.launch {
            _uiState.update { it.copy(isVerifying = true, errorMessage = null, infoMessage = null) }
            repository.verifySmsLogin(state.phone, state.smsCode)
                .onSuccess {
                    _uiState.update { it.copy(isVerifying = false, loginSuccess = true) }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isVerifying = false,
                            errorMessage = err.message ?: "验证码校验失败，请重试",
                        )
                    }
                }
        }
    }

    fun loginWithWebCookies(
        userId: String,
        serviceToken: String,
        passToken: String?,
        slh: String?,
        ph: String?,
    ) {
        if (_uiState.value.isVerifying || _uiState.value.loginSuccess) return
        if (userId.isBlank() || serviceToken.isBlank()) {
            _uiState.update {
                it.copy(errorMessage = "尚未检测到完整的登录凭证，请先在网页中完成小米账号登录后再试")
            }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isVerifying = true,
                    errorMessage = null,
                    infoMessage = "正在校验小米云盘登录凭证…",
                )
            }
            repository.loginWithCookies(
                userId = userId.trim(),
                serviceToken = serviceToken.trim(),
                passToken = passToken?.takeIf { it.isNotBlank() }?.trim(),
                slh = slh?.takeIf { it.isNotBlank() }?.trim(),
                ph = ph?.takeIf { it.isNotBlank() }?.trim(),
            ).onSuccess {
                _uiState.update { it.copy(isVerifying = false, loginSuccess = true) }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isVerifying = false,
                        infoMessage = null,
                        errorMessage = "凭证校验失败：${err.message ?: "请重新登录"}",
                    )
                }
            }
        }
    }

    fun submitManualCookies() {
        val state = _uiState.value
        loginWithWebCookies(
            userId = state.manualUserId,
            serviceToken = state.manualServiceToken,
            passToken = state.manualPassToken.takeIf { it.isNotBlank() },
            slh = state.manualSlh.takeIf { it.isNotBlank() },
            ph = state.manualPh.takeIf { it.isNotBlank() },
        )
    }

    fun startQrLogin() {
        cancelQrPolling()
        qrPollJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isQrLoading = true,
                    qrUrl = null,
                    qrRemainingSec = 0,
                    errorMessage = null,
                    qrStatusMessage = "正在获取小米扫码登录二维码…",
                )
            }
            val startResult = repository.startQrLogin()
            startResult.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isQrLoading = false,
                        qrStatusMessage = "二维码获取失败",
                        errorMessage = err.message ?: "无法创建扫码会话，请检查网络或使用短信/网页登录",
                    )
                }
                return@launch
            }

            val (qrUrl, awaitCompletion) = startResult.getOrThrow()
            val timeoutSec = 300
            _uiState.update {
                it.copy(
                    isQrLoading = false,
                    qrUrl = qrUrl,
                    qrRemainingSec = timeoutSec,
                    qrStatusMessage = "请使用小米手机扫码并确认登录",
                )
            }

            qrTimerJob = viewModelScope.launch {
                var remaining = timeoutSec
                while (remaining > 0) {
                    delay(1_000L)
                    remaining--
                    _uiState.update { it.copy(qrRemainingSec = remaining) }
                }
                _uiState.update {
                    it.copy(qrStatusMessage = "二维码已过期，请点击刷新")
                }
            }

            val completionResult = awaitCompletion()
            qrTimerJob?.cancel()
            completionResult.onSuccess {
                _uiState.update {
                    it.copy(
                        loginSuccess = true,
                        qrStatusMessage = "扫码登录成功！",
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        qrRemainingSec = 0,
                        qrStatusMessage = "扫码未完成或已失效",
                        errorMessage = err.message ?: "扫码登录失败，请刷新二维码重试",
                    )
                }
            }
        }
    }

    fun cancelQrPolling() {
        qrPollJob?.cancel()
        qrPollJob = null
        qrTimerJob?.cancel()
        qrTimerJob = null
    }

    override fun onCleared() {
        super.onCleared()
        smsTimerJob?.cancel()
        cancelQrPolling()
    }
}

data class TrashUiState(
    val items: List<CloudTrashItem> = emptyList(),
    val nextCursor: String? = null,
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val operatingItemId: String? = null,
    val errorMessage: String? = null,
    val hasLoadedOnce: Boolean = false,
)

class TrashViewModel(
    private val repository: GalleryRepositoryApi,
) : ViewModel() {

    val accountState: StateFlow<AccountUiState> = repository.accountState
    val settings: StateFlow<AppSettings> = repository.settings

    private val _uiState = MutableStateFlow(TrashUiState())
    val uiState: StateFlow<TrashUiState> = _uiState.asStateFlow()

    private val _snackbarMessage = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val snackbarMessage: SharedFlow<String> = _snackbarMessage.asSharedFlow()

    fun loadInitial() {
        if (!accountState.value.isLoggedIn) {
            _uiState.value = TrashUiState()
            return
        }
        if (_uiState.value.isLoading) return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            repository.listCloudTrash(cursor = null)
                .onSuccess { (items, nextCursor) ->
                    _uiState.update {
                        it.copy(
                            items = items,
                            nextCursor = nextCursor,
                            isLoading = false,
                            hasLoadedOnce = true,
                            errorMessage = null,
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            hasLoadedOnce = true,
                            errorMessage = err.message ?: "加载云盘回收站失败",
                        )
                    }
                }
        }
    }

    fun loadMore() {
        val cursor = _uiState.value.nextCursor ?: return
        if (_uiState.value.isLoadingMore || _uiState.value.isLoading) return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingMore = true) }
            repository.listCloudTrash(cursor = cursor)
                .onSuccess { (moreItems, nextCursor) ->
                    _uiState.update { current ->
                        val existingIds = current.items.map { it.id }.toSet()
                        val merged = current.items + moreItems.filterNot { it.id in existingIds }
                        current.copy(
                            items = merged,
                            nextCursor = nextCursor,
                            isLoadingMore = false,
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(isLoadingMore = false) }
                    _snackbarMessage.tryEmit("加载更多失败：${err.message ?: "请重试"}")
                }
        }
    }

    fun restoreItem(item: CloudTrashItem) {
        if (_uiState.value.operatingItemId != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(operatingItemId = item.id) }
            repository.restoreCloudTrash(item.id)
                .onSuccess {
                    _uiState.update { current ->
                        current.copy(
                            items = current.items.filterNot { it.id == item.id },
                            operatingItemId = null,
                        )
                    }
                    _snackbarMessage.tryEmit("已恢复「${item.name}」至小米云盘原目录")
                }
                .onFailure { err ->
                    _uiState.update { it.copy(operatingItemId = null) }
                    _snackbarMessage.tryEmit("恢复失败：${err.message ?: "未知错误"}")
                }
        }
    }

    fun purgeItem(item: CloudTrashItem) {
        if (_uiState.value.operatingItemId != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(operatingItemId = item.id) }
            repository.purgeCloudTrash(item.id)
                .onSuccess {
                    _uiState.update { current ->
                        current.copy(
                            items = current.items.filterNot { it.id == item.id },
                            operatingItemId = null,
                        )
                    }
                    _snackbarMessage.tryEmit("已彻底删除「${item.name}」")
                }
                .onFailure { err ->
                    _uiState.update { it.copy(operatingItemId = null) }
                    _snackbarMessage.tryEmit("彻底删除失败：${err.message ?: "未知错误"}")
                }
        }
    }
}

class AlbumsViewModel(
    private val repository: GalleryRepositoryApi,
) : ViewModel() {

    val albums: StateFlow<List<AlbumSummary>> = repository.observeAlbumSummaries()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val settings: StateFlow<AppSettings> = repository.settings
    val accountState: StateFlow<AccountUiState> = repository.accountState

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _snackbarMessage = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val snackbarMessage: SharedFlow<String> = _snackbarMessage.asSharedFlow()

    fun toggleAlbumBackup(bucketName: String, enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { current ->
                val updated = if (enabled) {
                    current.selectedBackupBuckets + bucketName
                } else {
                    current.selectedBackupBuckets - bucketName
                }
                current.copy(selectedBackupBuckets = updated)
            }
            val msg = if (enabled) {
                "已开启相册「$bucketName」自动备份"
            } else {
                "已关闭相册「$bucketName」自动备份"
            }
            _snackbarMessage.tryEmit(msg)
        }
    }

    fun refresh() {
        if (_isRefreshing.value) return
        viewModelScope.launch {
            _isRefreshing.value = true
            try {
                repository.triggerFullRefresh(includeCloud = accountState.value.isLoggedIn)
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("刷新失败：${e.message ?: "请检查网络"}")
            } finally {
                _isRefreshing.value = false
            }
        }
    }
}

class SettingsViewModel(
    private val repository: GalleryRepositoryApi,
) : ViewModel() {

    val accountState: StateFlow<AccountUiState> = repository.accountState
    val settings: StateFlow<AppSettings> = repository.settings
    val syncProgress: StateFlow<SyncProgressSnapshot> = repository.syncProgress

    val exclusionList: StateFlow<List<UploadExclusionEntry>> = repository.observeExclusionList()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val pendingOperationCount: StateFlow<Int> = repository.observePendingOperationCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    private val _isRefreshingQuota = MutableStateFlow(false)
    val isRefreshingQuota: StateFlow<Boolean> = _isRefreshingQuota.asStateFlow()

    private val _snackbarMessage = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val snackbarMessage: SharedFlow<String> = _snackbarMessage.asSharedFlow()

    fun switchCloudEngine(mode: CloudEngineMode) {
        if (settings.value.cloudEngineMode == mode) return
        viewModelScope.launch {
            try {
                repository.switchCloudEngine(mode)
                _snackbarMessage.tryEmit("已切换为${mode.toEngineDisplayName()}，正在同步云端索引")
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("切换云端引擎失败：${e.message ?: "未知错误"}")
            }
        }
    }

    fun refreshQuota() {
        if (_isRefreshingQuota.value) return
        viewModelScope.launch {
            _isRefreshingQuota.value = true
            try {
                repository.refreshQuota()
                    .onSuccess { _snackbarMessage.tryEmit("小米云空间容量已刷新") }
                    .onFailure { _snackbarMessage.tryEmit("刷新容量失败：${it.message ?: "请检查网络"}") }
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("刷新容量失败：${e.message ?: "请检查网络"}")
            } finally {
                _isRefreshingQuota.value = false
            }
        }
    }

    fun logout() {
        viewModelScope.launch {
            repository.logout()
            _snackbarMessage.tryEmit("已退出小米账号")
        }
    }

    fun setAutoBackup(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(autoBackupEnabled = enabled) }
            if (enabled && accountState.value.isLoggedIn) {
                repository.enqueueAutoBackupNow()
            }
        }
    }

    fun setWifiOnlyBackup(wifiOnly: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(wifiOnlyBackup = wifiOnly) }
        }
    }

    fun setBackupRootFolderName(rawName: String) {
        val cleaned = rawName.trim()
        val illegalChars = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
        if (cleaned.isEmpty() || cleaned.any { it in illegalChars }) {
            _snackbarMessage.tryEmit("目录名称不能为空且不能包含 / \\ : * ? \" < > | 等字符")
            return
        }
        viewModelScope.launch {
            repository.updateSettings { it.copy(backupRootFolderName = cleaned) }
            _snackbarMessage.tryEmit("云盘备份根目录已更新为「/$cleaned」")
        }
    }

    fun setCloudProtection(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(protectCloudOriginals = enabled) }
            if (!enabled) _snackbarMessage.tryEmit("已临时解锁删除。重启进程、退出账号或切换引擎后自动恢复保护")
        }
    }

    fun setUseDirectDeleteIfGranted(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(useDirectDeleteIfGranted = enabled) }
        }
    }

    fun setAutoCheckUpdateEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(autoCheckUpdateEnabled = enabled) }
        }
    }

    fun triggerIncrementalBackupNow() {
        if (!accountState.value.isLoggedIn) {
            _snackbarMessage.tryEmit("请先登录小米账号后再执行备份")
            return
        }
        repository.enqueueAutoBackupNow()
        _snackbarMessage.tryEmit("已触发后台增量备份任务")
    }

    fun triggerFullRefresh() {
        viewModelScope.launch {
            val cloudName = settings.value.cloudEngineMode.toCloudServiceName()
            _snackbarMessage.tryEmit("开始扫描本地与${cloudName}索引…")
            try {
                repository.triggerFullRefresh(includeCloud = accountState.value.isLoggedIn)
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("扫描失败：${e.message ?: "请检查网络"}")
            }
        }
    }

    fun removeFromExclusionList(entry: UploadExclusionEntry) {
        viewModelScope.launch {
            repository.removeFromExclusionList(entry.sha1)
            _snackbarMessage.tryEmit("已允许「${entry.displayName}」重新自动上传")
        }
    }

    fun clearThumbnailCache() {
        viewModelScope.launch {
            val freed = runCatching { repository.clearThumbnailCache() }.getOrDefault(0L)
            if (freed > 0L) {
                _snackbarMessage.tryEmit("已清理缩略图缓存，释放 ${formatBytes(freed)}")
            } else {
                _snackbarMessage.tryEmit("缩略图缓存已是空的")
            }
        }
    }

    fun clearPendingCloudDeletes() {
        val countBefore = pendingOperationCount.value
        viewModelScope.launch {
            val result = runCatching { repository.clearPendingCloudDeletes() }
            if (result.isSuccess) {
                if (countBefore > 0) {
                    _snackbarMessage.tryEmit("已取消并清空 $countBefore 项待执行的云端删除任务")
                } else {
                    _snackbarMessage.tryEmit("已清空待执行的云端删除任务队列")
                }
            } else {
                _snackbarMessage.tryEmit("清空待执行任务失败：${result.exceptionOrNull()?.message ?: "请重试"}")
            }
        }
    }
}
