package com.midrive.gallery.ui.components

import android.graphics.BlurMaskFilter
import android.graphics.Paint as AndroidPaint
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader as AndroidShader
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.midrive.gallery.ui.theme.HyperOsBlue
import com.midrive.gallery.ui.theme.HyperOsBlueDark
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

// Capsule & Liquid Lens geometry tokens
private val CAPSULE_HEIGHT = 56.dp
private val MAX_CAPSULE_WIDTH = 368.dp
private val PILL_INSET = 4.dp
private val HORIZONTAL_BREATHING_PADDING = 20.dp
private val TOP_BREATHING_PADDING = 12.dp
private val BOTTOM_BREATHING_PADDING = 16.dp
private val CAPSULE_BLUR_RADIUS = 18.dp
private val CAPSULE_BLEED_PADDING = 24.dp
private val LENS_BACKDROP_BLUR_RADIUS = 4.dp
private val LENS_COMPOSITE_PADDING = 12.dp
private val LENS_BACKDROP_BLEED = 10.dp
private val TAB_ICON_SIZE = 22.dp
private val BADGE_DOT_SIZE = 6.dp

// Neutral monochrome ink tokens (light / dark)
private val NeutralTabLight = Color(0xFF1C2026)
private val NeutralTabDark = Color(0xFFE8EDF5)

// Physics & interaction constants
private const val MAX_EDGE_RUBBER_BAND = 0.18f
private const val RETAP_PULSE_PEAK = 0.45f
private const val BAR_PRESS_SCALE = 0.985f

private val INDICATOR_SLIDE_SPRING = spring<Float>(
    dampingRatio = 0.72f,
    stiffness = 380f,
)
private val LENS_INFLATE_SPRING = spring<Float>(
    dampingRatio = 0.78f,
    stiffness = 620f,
)
private val LENS_DEFLATE_SPRING = spring<Float>(
    dampingRatio = 0.85f,
    stiffness = 320f,
)
private val BAR_PRESS_SPRING = spring<Float>(
    dampingRatio = 0.76f,
    stiffness = 680f,
)

@Immutable
data class GlassNavTab(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val showBadge: Boolean = false,
)

@Stable
class BackdropState(val sourceLayer: GraphicsLayer) {
    internal var sourcePositionInRoot: Offset = Offset.Zero
        private set

    internal var sourceSize: IntSize = IntSize.Zero
        private set

    internal var isCapturing: Boolean = false
        private set

    internal var hasRecordedContent: Boolean = false
        private set

    private val observers = LinkedHashSet<BackdropObserverNode>()
    private var isNotifying: Boolean = false

    internal val isReady: Boolean
        get() = isCapturing &&
            hasRecordedContent &&
            !sourceLayer.isReleased &&
            sourceSize.width > 0 &&
            sourceSize.height > 0

    internal fun attachObserver(node: BackdropObserverNode) {
        observers.add(node)
    }

    internal fun detachObserver(node: BackdropObserverNode) {
        observers.remove(node)
    }

    /**
     * Requests registered sibling backdrop observers (e.g. [FrostedGlassBottomBar]) to redraw so
     * frosted glass and refractive lens surfaces pick up the latest recorded backdrop frame.
     */
    fun invalidateBackdrop() {
        notifyObservers()
    }

    internal fun updateSourceEnabled(enabled: Boolean) {
        val capturing = enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        if (isCapturing != capturing) {
            isCapturing = capturing
            if (!capturing) {
                hasRecordedContent = false
            }
            notifyObservers()
        }
    }

    internal fun updateSourceGeometry(positionInRoot: Offset, size: IntSize) {
        if (sourcePositionInRoot != positionInRoot || sourceSize != size) {
            sourcePositionInRoot = positionInRoot
            sourceSize = size
            if (isCapturing) {
                notifyObservers()
            }
        }
    }

    internal fun markSourceRecorded(recordedSize: IntSize) {
        hasRecordedContent = true
        sourceSize = recordedSize
        // Notify sibling observers on every freshly recorded source frame (scroll, Coil image load,
        // NavHost crossfade). Because NavHost and FrostedGlassBottomBar live in separate sibling
        // OwnedLayers, invalidating the bar's observer never re-dirties NavHost — zero idle loop.
        notifyObservers()
    }

    internal fun clearSource() {
        if (isCapturing || hasRecordedContent) {
            isCapturing = false
            hasRecordedContent = false
            notifyObservers()
        }
    }

    private fun notifyObservers() {
        if (isNotifying || observers.isEmpty()) return
        isNotifying = true
        try {
            for (observer in observers) {
                if (observer.isAttached) {
                    observer.invalidateDraw()
                }
            }
        } finally {
            isNotifying = false
        }
    }
}

@Composable
fun rememberBackdropState(): BackdropState {
    val sourceLayer = rememberGraphicsLayer()
    return remember(sourceLayer) { BackdropState(sourceLayer) }
}

/**
 * Records the decorated content into [state].sourceLayer on API 31+ when [enabled] is true so a
 * sibling [FrostedGlassBottomBar] can blur and optically refract live content behind it.
 *
 * When [enabled] is false (for example on ViewerScreen) or below API 31, this modifier performs a
 * direct `drawContent()` pass with zero extra layer overhead.
 */
fun Modifier.backdropSource(
    state: BackdropState,
    enabled: Boolean = true,
): Modifier = this then BackdropSourceElement(state = state, enabled = enabled)

private data class BackdropSourceElement(
    val state: BackdropState,
    val enabled: Boolean,
) : ModifierNodeElement<BackdropSourceNode>() {
    override fun create(): BackdropSourceNode = BackdropSourceNode(state, enabled)

    override fun update(node: BackdropSourceNode) {
        node.update(state, enabled)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "backdropSource"
        properties["state"] = state
        properties["enabled"] = enabled
    }
}

private class BackdropSourceNode(
    private var state: BackdropState,
    private var enabled: Boolean,
) : Modifier.Node(), DrawModifierNode, GlobalPositionAwareModifierNode {

    override fun onAttach() {
        state.updateSourceEnabled(enabled)
    }

    override fun onDetach() {
        state.clearSource()
    }

    fun update(newState: BackdropState, newEnabled: Boolean) {
        val stateChanged = state !== newState
        val enabledChanged = enabled != newEnabled
        if (stateChanged) {
            state.clearSource()
            state = newState
        }
        enabled = newEnabled
        if (stateChanged || enabledChanged) {
            state.updateSourceEnabled(enabled)
            invalidateDraw()
        }
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (!coordinates.isAttached) return
        state.updateSourceGeometry(
            positionInRoot = coordinates.positionInRoot(),
            size = coordinates.size,
        )
    }

    override fun ContentDrawScope.draw() {
        if (!enabled ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            state.sourceLayer.isReleased ||
            size.width <= 0f ||
            size.height <= 0f
        ) {
            drawContent()
            return
        }

        val layerSize = IntSize(
            width = size.width.roundToInt().coerceAtLeast(1),
            height = size.height.roundToInt().coerceAtLeast(1),
        )
        state.sourceLayer.record(size = layerSize) {
            this@draw.drawContent()
        }
        drawLayer(state.sourceLayer)
        state.markSourceRecorded(layerSize)
    }
}

private fun Modifier.backdropObserver(state: BackdropState): Modifier =
    this then BackdropObserverElement(state)

private data class BackdropObserverElement(
    val state: BackdropState,
) : ModifierNodeElement<BackdropObserverNode>() {
    override fun create(): BackdropObserverNode = BackdropObserverNode(state)

    override fun update(node: BackdropObserverNode) {
        node.update(state)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "backdropObserver"
        properties["state"] = state
    }
}

internal class BackdropObserverNode(
    private var state: BackdropState,
) : Modifier.Node(), DrawModifierNode {

    override fun onAttach() {
        state.attachObserver(this)
    }

    override fun onDetach() {
        state.detachObserver(this)
    }

    fun update(newState: BackdropState) {
        if (state !== newState) {
            state.detachObserver(this)
            state = newState
            if (isAttached) {
                state.attachObserver(this)
                invalidateDraw()
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
    }
}

private class CapsuleRenderEffectCache {
    var widthPx: Int = -1
    var heightPx: Int = -1
    var isDark: Boolean = false
    var density: Float = -1f
    var usedShader: Boolean = false
    var renderEffect: androidx.compose.ui.graphics.RenderEffect? = null
}

private class LensBlurEffectCache {
    var density: Float = -1f
    var renderEffect: androidx.compose.ui.graphics.RenderEffect? = null
}

private class ReusableShadowPaint {
    val paint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
        style = AndroidPaint.Style.FILL
    }
    private var lastRadiusPx: Float = -1f

    fun configure(color: Color, blurRadiusPx: Float): AndroidPaint {
        paint.color = color.toArgb()
        val safeRadius = blurRadiusPx.coerceAtLeast(1f)
        if (abs(lastRadiusPx - safeRadius) > 0.25f) {
            paint.maskFilter = BlurMaskFilter(safeRadius, BlurMaskFilter.Blur.NORMAL)
            lastRadiusPx = safeRadius
        }
        return paint
    }
}

@Composable
fun FrostedGlassBottomBar(
    tabs: List<GlassNavTab>,
    selectedIndex: Int,
    backdropState: BackdropState,
    onSelectTab: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (tabs.isEmpty()) return

    val safeSelectedIndex = selectedIndex.coerceIn(0, tabs.lastIndex)
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val density = LocalDensity.current
    val view = LocalView.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val scope = rememberCoroutineScope()

    val latestTabs by rememberUpdatedState(tabs)
    val latestSelectedIndex by rememberUpdatedState(safeSelectedIndex)
    val latestOnSelectTab by rememberUpdatedState(onSelectTab)

    // Motion & physics animatables
    val indicatorPos = remember { Animatable(safeSelectedIndex.toFloat()) }
    val lensProgress = remember { Animatable(0f) }
    val barPressScale = remember { Animatable(1f) }

    var isDragging by remember { mutableStateOf(false) }
    var dragVelocityTabsPerSec by remember { mutableFloatStateOf(0f) }
    var lastCommittedIndex by remember { mutableIntStateOf(safeSelectedIndex) }
    var activeTransitionJob by remember { mutableStateOf<Job?>(null) }

    // Live root coordinates for pixel-accurate backdrop alignment (read only in draw phase)
    var capsulePositionInRoot by remember { mutableStateOf(Offset.Zero) }

    // Dedicated GraphicsLayers
    val backdropBlurLayer = rememberGraphicsLayer()
    val lensBackdropLayer = rememberGraphicsLayer()
    val accentTabsLayer = rememberGraphicsLayer()
    val lensCompositeLayer = rememberGraphicsLayer()

    // Compiled AGSL RuntimeShaders (API 33+, gracefully null if unsupported or driver rejects)
    val capsuleShader = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            createRuntimeShaderSafe(CAPSULE_GLASS_AGSL)
        } else {
            null
        }
    }
    val liquidLensShader = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            createRuntimeShaderSafe(LIQUID_LENS_AGSL)
        } else {
            null
        }
    }

    // Zero-allocation draw caches
    val capsuleEffectCache = remember { CapsuleRenderEffectCache() }
    val lensBlurCache = remember { LensBlurEffectCache() }
    val capsuleShadowPaint = remember { ReusableShadowPaint() }
    val lensShadowPaint = remember { ReusableShadowPaint() }
    val capsulePath = remember { Path() }
    val lensMaskPath = remember { Path() }
    val lensDrawPath = remember { Path() }

    // External route changes (e.g. navigating from SettingsScreen or system Back)
    LaunchedEffect(safeSelectedIndex, tabs.size) {
        if (isDragging) return@LaunchedEffect
        val alreadyTargeting = safeSelectedIndex == lastCommittedIndex &&
            (activeTransitionJob?.isActive == true ||
                abs(indicatorPos.targetValue - safeSelectedIndex.toFloat()) < 0.01f)
        if (alreadyTargeting) return@LaunchedEffect

        lastCommittedIndex = safeSelectedIndex
        activeTransitionJob?.cancel()
        activeTransitionJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            animateLiquidTapSlide(
                targetIndex = safeSelectedIndex,
                indicatorPos = indicatorPos,
                lensProgress = lensProgress,
            )
        }
    }

    // Unclipped outer wrapper with generous horizontal & vertical shadow/droplet clearance so
    // the ambient drop shadow and inflated ~62-64.dp liquid lens are never clipped during
    // AnimatedVisibility fades or landscape/tablet centering.
    Box(
        modifier = modifier
            .widthIn(max = MAX_CAPSULE_WIDTH + HORIZONTAL_BREATHING_PADDING * 2)
            .fillMaxWidth()
            .padding(
                start = HORIZONTAL_BREATHING_PADDING,
                end = HORIZONTAL_BREATHING_PADDING,
                top = TOP_BREATHING_PADDING,
                bottom = BOTTOM_BREATHING_PADDING,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = MAX_CAPSULE_WIDTH)
                .fillMaxWidth()
                .height(CAPSULE_HEIGHT)
                .onGloballyPositioned { coordinates ->
                    if (coordinates.isAttached) {
                        capsulePositionInRoot = coordinates.positionInRoot()
                    }
                }
                .graphicsLayer {
                    val scale = barPressScale.value
                    scaleX = scale
                    scaleY = scale
                    clip = false
                }
                .backdropObserver(backdropState)
                .pointerInput(tabs.size) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val currentTabs = latestTabs
                        if (currentTabs.isEmpty()) return@awaitEachGesture

                        val insetPx = PILL_INSET.toPx()
                        val slotWidth = ((size.width.toFloat() - 2f * insetPx) / currentTabs.size)
                            .coerceAtLeast(1f)
                        val downIndex = ((down.position.x - insetPx) / slotWidth)
                            .toInt()
                            .coerceIn(0, currentTabs.lastIndex)

                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            barPressScale.animateTo(BAR_PRESS_SCALE, BAR_PRESS_SPRING)
                        }

                        val pointerId = down.id
                        var dragging = false
                        var slopExceeded = false
                        var verticalCancelled = false
                        var lastPos = indicatorPos.value
                        var lastTimeMs = down.uptimeMillis
                        var lastHoveredTab = downIndex
                        var releasePos = down.position
                        var releaseTimeMs = down.uptimeMillis
                        var cancelled = false
                        var finishedNormally = false

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == pointerId }
                                if (change == null) {
                                    cancelled = true
                                    break
                                }
                                releasePos = change.position
                                releaseTimeMs = change.uptimeMillis

                                if (!change.pressed) {
                                    // Synthetic ACTION_CANCEL or already-consumed release must never
                                    // commit a tab switch.
                                    if (event.type != PointerEventType.Release || change.isConsumed) {
                                        cancelled = true
                                    }
                                    break
                                }

                                if (change.isConsumed) {
                                    cancelled = true
                                    break
                                }

                                val dx = change.position.x - down.position.x
                                val dy = change.position.y - down.position.y

                                if (!dragging) {
                                    if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                                        verticalCancelled = true
                                        slopExceeded = true
                                        break
                                    }
                                    if (abs(dx) > touchSlop * 0.65f && abs(dx) >= abs(dy) * 0.75f) {
                                        slopExceeded = true
                                        dragging = true
                                        isDragging = true
                                        activeTransitionJob?.cancel()
                                        activeTransitionJob = null

                                        val initialPos = rawTabPositionWithRubberBand(
                                            xPx = change.position.x,
                                            insetPx = insetPx,
                                            slotWidth = slotWidth,
                                            tabCount = currentTabs.size,
                                        )
                                        lastPos = initialPos
                                        lastTimeMs = change.uptimeMillis
                                        lastHoveredTab = initialPos.roundToInt()
                                            .coerceIn(0, currentTabs.lastIndex)
                                        performDetentHaptic(view)

                                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                            indicatorPos.snapTo(initialPos)
                                        }
                                        activeTransitionJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                            lensProgress.animateTo(1f, LENS_INFLATE_SPRING)
                                        }
                                        change.consume()
                                    } else if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                                        slopExceeded = true
                                    }
                                } else {
                                    change.consume()
                                    val newPos = rawTabPositionWithRubberBand(
                                        xPx = change.position.x,
                                        insetPx = insetPx,
                                        slotWidth = slotWidth,
                                        tabCount = currentTabs.size,
                                    )
                                    val dtSec = ((change.uptimeMillis - lastTimeMs).coerceAtLeast(1L)) / 1000f
                                    val instVel = ((newPos - lastPos) / dtSec).coerceIn(-24f, 24f)
                                    dragVelocityTabsPerSec = dragVelocityTabsPerSec * 0.55f + instVel * 0.45f
                                    lastPos = newPos
                                    lastTimeMs = change.uptimeMillis

                                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                        indicatorPos.snapTo(newPos)
                                    }

                                    val hoveredTab = newPos.roundToInt()
                                        .coerceIn(0, currentTabs.lastIndex)
                                    if (hoveredTab != lastHoveredTab) {
                                        lastHoveredTab = hoveredTab
                                        performDetentHaptic(view)
                                    }
                                }
                            }

                            if (dragging && !cancelled) {
                                val stalePause = (releaseTimeMs - lastTimeMs) > 80L
                                val releaseVel = if (stalePause) 0f else dragVelocityTabsPerSec
                                isDragging = false
                                dragVelocityTabsPerSec = 0f

                                val projected = indicatorPos.value +
                                    (releaseVel * 0.045f).coerceIn(-0.42f, 0.42f)
                                val targetIndex = projected.roundToInt()
                                    .coerceIn(0, currentTabs.lastIndex)
                                if (targetIndex != lastHoveredTab) {
                                    performDetentHaptic(view)
                                }
                                // Commit index and launch settle UNDISPATCHED before notifying nav
                                // so LaunchedEffect sees the active settle and never re-inflates.
                                lastCommittedIndex = targetIndex
                                activeTransitionJob?.cancel()
                                activeTransitionJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    val settleJob = launch(start = CoroutineStart.UNDISPATCHED) {
                                        indicatorPos.animateTo(
                                            targetValue = targetIndex.toFloat(),
                                            animationSpec = INDICATOR_SLIDE_SPRING,
                                            initialVelocity = releaseVel.coerceIn(-10f, 10f),
                                        )
                                    }
                                    lensProgress.animateTo(0f, LENS_DEFLATE_SPRING)
                                    settleJob.join()
                                }
                                if (targetIndex != latestSelectedIndex) {
                                    latestOnSelectTab(currentTabs[targetIndex].route)
                                }
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    barPressScale.animateTo(1f, BAR_PRESS_SPRING)
                                }
                                finishedNormally = true
                            } else if (!dragging && !cancelled && !verticalCancelled && !slopExceeded) {
                                val releasedNearBar = releasePos.y in
                                    (-size.height * 0.6f)..(size.height * 1.6f)
                                if (releasedNearBar) {
                                    val tapIndex = ((releasePos.x - insetPx) / slotWidth)
                                        .toInt()
                                        .coerceIn(0, currentTabs.lastIndex)
                                    val currentSelected = latestSelectedIndex
                                        .coerceIn(0, currentTabs.lastIndex)
                                    performDetentHaptic(view)
                                    if (tapIndex != currentSelected) {
                                        lastCommittedIndex = tapIndex
                                        activeTransitionJob?.cancel()
                                        activeTransitionJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                            animateLiquidTapSlide(
                                                targetIndex = tapIndex,
                                                indicatorPos = indicatorPos,
                                                lensProgress = lensProgress,
                                            )
                                        }
                                        latestOnSelectTab(currentTabs[tapIndex].route)
                                    } else {
                                        // Re-tap on active tab: subtle liquid micro-pulse (0 -> 0.45 -> 0)
                                        lastCommittedIndex = tapIndex
                                        activeTransitionJob?.cancel()
                                        activeTransitionJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                            val anchorJob = if (abs(indicatorPos.value - tapIndex.toFloat()) > 0.005f) {
                                                launch(start = CoroutineStart.UNDISPATCHED) {
                                                    indicatorPos.animateTo(
                                                        targetValue = tapIndex.toFloat(),
                                                        animationSpec = INDICATOR_SLIDE_SPRING,
                                                    )
                                                }
                                            } else {
                                                null
                                            }
                                            lensProgress.animateTo(RETAP_PULSE_PEAK, LENS_INFLATE_SPRING)
                                            lensProgress.animateTo(0f, LENS_DEFLATE_SPRING)
                                            anchorJob?.join()
                                        }
                                    }
                                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                        barPressScale.animateTo(1f, BAR_PRESS_SPRING)
                                    }
                                    finishedNormally = true
                                }
                            }
                        } finally {
                            if (!finishedNormally) {
                                isDragging = false
                                dragVelocityTabsPerSec = 0f
                                activeTransitionJob?.cancel()
                                val restoreIndex = latestSelectedIndex.coerceIn(0, currentTabs.lastIndex)
                                lastCommittedIndex = restoreIndex
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    barPressScale.animateTo(1f, BAR_PRESS_SPRING)
                                }
                                activeTransitionJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    val restoreJob = launch(start = CoroutineStart.UNDISPATCHED) {
                                        indicatorPos.animateTo(
                                            targetValue = restoreIndex.toFloat(),
                                            animationSpec = INDICATOR_SLIDE_SPRING,
                                        )
                                    }
                                    lensProgress.animateTo(0f, LENS_DEFLATE_SPRING)
                                    restoreJob.join()
                                }
                            }
                        }
                    }
                },
        ) {
            // ── LAYER 1 & LAYER 2: Outer Frosted Capsule + Resting Active Pill ───────────────
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .drawBehind {
                        if (size.width <= 0f || size.height <= 0f) return@drawBehind

                        val capsuleRadius = size.height * 0.5f
                        capsulePath.rewind()
                        capsulePath.addRoundRect(
                            RoundRect(
                                left = 0f,
                                top = 0f,
                                right = size.width,
                                bottom = size.height,
                                cornerRadius = CornerRadius(capsuleRadius, capsuleRadius),
                            ),
                        )

                        // Layer 1a: Exterior ambient floating shadow (clipped outside capsule so
                        // translucent light frosted glass stays crisp and luminous)
                        clipPath(capsulePath, clipOp = ClipOp.Difference) {
                            val shadowColor = if (isDark) {
                                Color.Black.copy(alpha = 0.46f)
                            } else {
                                Color(0xFF0F172A).copy(alpha = 0.11f)
                            }
                            val shadowOffsetY = if (isDark) 5.dp.toPx() else 4.dp.toPx()
                            val shadowBlur = if (isDark) 15.dp.toPx() else 12.dp.toPx()
                            val nativePaint = capsuleShadowPaint.configure(shadowColor, shadowBlur)
                            drawIntoCanvas { canvas ->
                                canvas.nativeCanvas.drawRoundRect(
                                    0f,
                                    shadowOffsetY,
                                    size.width,
                                    size.height + shadowOffsetY,
                                    capsuleRadius,
                                    capsuleRadius,
                                    nativePaint,
                                )
                            }
                        }

                        // Layer 1b: Live Frosted Backdrop (API 33+ AGSL, API 31-32 blur, API 29-30 gradient)
                        clipPath(capsulePath) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                backdropState.isReady &&
                                !backdropBlurLayer.isReleased
                            ) {
                                val bleedPx = CAPSULE_BLEED_PADDING.toPx()
                                val blurRadiusPx = CAPSULE_BLUR_RADIUS.toPx()
                                val paddedW = ceil(size.width + 2f * bleedPx).toInt().coerceAtLeast(1)
                                val paddedH = ceil(size.height + 2f * bleedPx).toInt().coerceAtLeast(1)

                                // Rebuild cached RenderEffect only on size/theme/density change
                                val curDensity = density.density
                                if (capsuleEffectCache.widthPx != paddedW ||
                                    capsuleEffectCache.heightPx != paddedH ||
                                    capsuleEffectCache.isDark != isDark ||
                                    capsuleEffectCache.density != curDensity
                                ) {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        val (effect, usedShader) = buildCapsuleGlassEffect(
                                            shader = capsuleShader,
                                            blurRadiusPx = blurRadiusPx,
                                            capsuleWidth = size.width,
                                            capsuleHeight = size.height,
                                            bleedPx = bleedPx,
                                            bevelWidthPx = 10.dp.toPx(),
                                            refractPx = 4.2.dp.toPx(),
                                            isDark = isDark,
                                        )
                                        capsuleEffectCache.renderEffect = effect.asComposeRenderEffect()
                                        capsuleEffectCache.usedShader = usedShader
                                    } else {
                                        capsuleEffectCache.renderEffect = createBlurRenderEffect(blurRadiusPx)
                                            .asComposeRenderEffect()
                                        capsuleEffectCache.usedShader = false
                                    }
                                    capsuleEffectCache.widthPx = paddedW
                                    capsuleEffectCache.heightPx = paddedH
                                    capsuleEffectCache.isDark = isDark
                                    capsuleEffectCache.density = curDensity
                                }

                                backdropBlurLayer.renderEffect = capsuleEffectCache.renderEffect

                                val offsetX = capsulePositionInRoot.x - backdropState.sourcePositionInRoot.x
                                val offsetY = capsulePositionInRoot.y - backdropState.sourcePositionInRoot.y

                                backdropBlurLayer.record(size = IntSize(paddedW, paddedH)) {
                                    translate(left = bleedPx - offsetX, top = bleedPx - offsetY) {
                                        drawLayer(backdropState.sourceLayer)
                                    }
                                }
                                translate(left = -bleedPx, top = -bleedPx) {
                                    drawLayer(backdropBlurLayer)
                                }

                                // If running API 31-32 blur (or if OEM shader fell back), apply frosted glass tint
                                if (!capsuleEffectCache.usedShader) {
                                    drawFrostedGlassOverlay(isDark = isDark, fullOpaqueFallback = false)
                                }
                            } else {
                                // API 29-30 (or initial frame before source is recorded): refined frosted gradient
                                drawFrostedGlassOverlay(isDark = isDark, fullOpaqueFallback = true)
                            }
                        }

                        // Layer 1c: 45° diagonal specular glass border + hairline contrast stroke
                        drawOuterCapsuleBorders(
                            capsuleRadius = capsuleRadius,
                            isDark = isDark,
                        )

                        // Layer 2: Resting active pill fill — melts away smoothly as liquid lens inflates
                        val progress = lensProgress.value
                        val restAlpha = if (isDark) 0.155f else 0.102f
                        val pillAlpha = restAlpha * (1f - progress.coerceIn(0f, 1f))
                        if (pillAlpha > 0.002f) {
                            val insetPx = PILL_INSET.toPx()
                            val slotWidth = ((size.width - 2f * insetPx) / tabs.size).coerceAtLeast(1f)
                            val pillHeight = (size.height - 2f * insetPx).coerceAtLeast(1f)
                            val indicatorCenterX = insetPx + (indicatorPos.value + 0.5f) * slotWidth
                            val pillLeft = indicatorCenterX - slotWidth * 0.5f
                            val pillRadius = min(slotWidth, pillHeight) * 0.5f
                            val pillTint = if (isDark) {
                                Color.White.copy(alpha = pillAlpha)
                            } else {
                                Color(0xFF1A2230).copy(alpha = pillAlpha)
                            }
                            drawRoundRect(
                                color = pillTint,
                                topLeft = Offset(pillLeft, insetPx),
                                size = Size(slotWidth, pillHeight),
                                cornerRadius = CornerRadius(pillRadius, pillRadius),
                            )
                        }
                    },
            )

            // ── LAYER 3: Base Neutral Monochrome Tab Row (punched out under pill/lens) ───────
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .drawWithContent {
                        if (size.width <= 0f || size.height <= 0f) return@drawWithContent
                        val geom = computeLensGeometry(
                            capsuleWidth = size.width,
                            capsuleHeight = size.height,
                            insetPx = PILL_INSET.toPx(),
                            tabCount = tabs.size,
                            indicatorPos = indicatorPos.value,
                            lensProgress = lensProgress.value,
                            absVelocity = if (isDragging) {
                                abs(dragVelocityTabsPerSec)
                            } else {
                                abs(indicatorPos.velocity)
                            },
                        )
                        lensMaskPath.rewind()
                        lensMaskPath.addRoundRect(
                            RoundRect(
                                left = geom.left,
                                top = geom.top,
                                right = geom.right,
                                bottom = geom.bottom,
                                cornerRadius = CornerRadius(geom.radius, geom.radius),
                            ),
                        )
                        clipPath(lensMaskPath, clipOp = ClipOp.Difference) {
                            this@drawWithContent.drawContent()
                        }
                    },
            ) {
                GlassTabRow(
                    tabs = tabs,
                    selectedIndex = safeSelectedIndex,
                    isAccentLayer = false,
                    isDark = isDark,
                    onAccessibilitySelectTab = { index, route ->
                        lastCommittedIndex = index
                        activeTransitionJob?.cancel()
                        activeTransitionJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            animateLiquidTapSlide(
                                targetIndex = index,
                                indicatorPos = indicatorPos,
                                lensProgress = lensProgress,
                            )
                        }
                        latestOnSelectTab(route)
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(PILL_INSET),
                )
            }

            // ── LAYER 4: Offscreen Accent Tab Row (recorded only, never drawn directly) ──────
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clearAndSetSemantics {}
                    .drawWithContent {
                        if (size.width > 0f && size.height > 0f && !accentTabsLayer.isReleased) {
                            val layerSize = IntSize(
                                width = size.width.roundToInt().coerceAtLeast(1),
                                height = size.height.roundToInt().coerceAtLeast(1),
                            )
                            accentTabsLayer.record(size = layerSize) {
                                this@drawWithContent.drawContent()
                            }
                        }
                        // Deliberately do not draw directly — revealed exclusively through Layer 5.
                    },
            ) {
                GlassTabRow(
                    tabs = tabs,
                    selectedIndex = safeSelectedIndex,
                    isAccentLayer = true,
                    isDark = isDark,
                    onAccessibilitySelectTab = null,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(PILL_INSET),
                )
            }

            // ── LAYER 5: Floating Unclipped Liquid Glass Lens Overlay ────────────────────────
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .drawBehind {
                        if (size.width <= 0f || size.height <= 0f || accentTabsLayer.isReleased) {
                            return@drawBehind
                        }

                        val progress = lensProgress.value
                        val absVel = if (isDragging) {
                            abs(dragVelocityTabsPerSec)
                        } else {
                            abs(indicatorPos.velocity)
                        }
                        val geom = computeLensGeometry(
                            capsuleWidth = size.width,
                            capsuleHeight = size.height,
                            insetPx = PILL_INSET.toPx(),
                            tabCount = tabs.size,
                            indicatorPos = indicatorPos.value,
                            lensProgress = progress,
                            absVelocity = absVel,
                        )

                        lensDrawPath.rewind()
                        lensDrawPath.addRoundRect(
                            RoundRect(
                                left = geom.left,
                                top = geom.top,
                                right = geom.right,
                                bottom = geom.bottom,
                                cornerRadius = CornerRadius(geom.radius, geom.radius),
                            ),
                        )

                        // At rest: zero shader or offscreen compositing overhead
                        if (progress <= 0.01f && geom.stretchX <= 0.002f) {
                            clipPath(lensDrawPath) {
                                drawLayer(accentTabsLayer)
                            }
                            return@drawBehind
                        }

                        val clampedProgress = progress.coerceIn(0f, 1.15f)
                        val visualProgress = progress.coerceIn(0f, 1f)
                        // Smoothly ramp clear-glass backing opacity over [0..0.28] for a
                        // pop-free handoff between resting pill and inflated droplet.
                        val glassOpacity = smoothstep(0f, 0.28f, visualProgress)

                        // 5a: Soft floating drop shadow strictly outside the droplet
                        if (visualProgress > 0.01f) {
                            clipPath(lensDrawPath, clipOp = ClipOp.Difference) {
                                val dropColor = if (isDark) {
                                    Color.Black.copy(alpha = 0.44f * visualProgress)
                                } else {
                                    Color(0xFF0F172A).copy(alpha = 0.14f * visualProgress)
                                }
                                val dropY = (if (isDark) 4.dp else 3.dp).toPx() * visualProgress
                                val dropBlur = (if (isDark) 11.dp else 9.dp).toPx() *
                                    (0.4f + 0.6f * visualProgress)
                                val nativePaint = lensShadowPaint.configure(dropColor, dropBlur)
                                drawIntoCanvas { canvas ->
                                    canvas.nativeCanvas.drawRoundRect(
                                        geom.left,
                                        geom.top + dropY,
                                        geom.right,
                                        geom.bottom + dropY,
                                        geom.radius,
                                        geom.radius,
                                        nativePaint,
                                    )
                                }
                            }
                        }

                        // 5b: Refracted liquid lens composite (API 33+ AGSL) or glossy fallback (API 29-32)
                        val canUseLensBackdrop = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            backdropState.isReady &&
                            !lensBackdropLayer.isReleased &&
                            glassOpacity > 0.005f

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && canUseLensBackdrop) {
                            val curDensity = density.density
                            if (lensBlurCache.density != curDensity) {
                                lensBlurCache.renderEffect = createBlurRenderEffect(
                                    LENS_BACKDROP_BLUR_RADIUS.toPx(),
                                ).asComposeRenderEffect()
                                lensBlurCache.density = curDensity
                            }
                            lensBackdropLayer.renderEffect = lensBlurCache.renderEffect
                            lensBackdropLayer.alpha = glassOpacity
                        }

                        val renderedWithAgsl = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            liquidLensShader != null &&
                            !lensCompositeLayer.isReleased
                        ) {
                            val padPx = LENS_COMPOSITE_PADDING.toPx()
                            val compW = ceil(geom.width + 2f * padPx).toInt().coerceAtLeast(1)
                            val compH = ceil(geom.height + 2f * padPx).toInt().coerceAtLeast(1)

                            val lensEffect = buildLiquidLensEffect(
                                shader = liquidLensShader,
                                centerX = padPx + geom.width * 0.5f,
                                centerY = padPx + geom.height * 0.5f,
                                halfWidth = geom.width * 0.5f,
                                halfHeight = geom.height * 0.5f,
                                radius = geom.radius,
                                progress = clampedProgress,
                                isDark = isDark,
                                layerWidth = compW.toFloat(),
                                layerHeight = compH.toFloat(),
                            )

                            if (lensEffect != null) {
                                val blurBleedPx = LENS_BACKDROP_BLEED.toPx()
                                if (canUseLensBackdrop) {
                                    val bdW = ceil(compW + 2f * blurBleedPx).toInt().coerceAtLeast(1)
                                    val bdH = ceil(compH + 2f * blurBleedPx).toInt().coerceAtLeast(1)
                                    val srcOffsetX = (capsulePositionInRoot.x - backdropState.sourcePositionInRoot.x) +
                                        (geom.left - padPx - blurBleedPx)
                                    val srcOffsetY = (capsulePositionInRoot.y - backdropState.sourcePositionInRoot.y) +
                                        (geom.top - padPx - blurBleedPx)
                                    lensBackdropLayer.record(size = IntSize(bdW, bdH)) {
                                        translate(left = -srcOffsetX, top = -srcOffsetY) {
                                            drawLayer(backdropState.sourceLayer)
                                        }
                                    }
                                }

                                lensCompositeLayer.record(size = IntSize(compW, compH)) {
                                    if (canUseLensBackdrop) {
                                        translate(left = -blurBleedPx, top = -blurBleedPx) {
                                            drawLayer(lensBackdropLayer)
                                        }
                                    }
                                    // Subtle crystal-clear glass tint inside the droplet
                                    val clearGlassColor = if (isDark) {
                                        Color(0xFF171B24).copy(alpha = 0.36f * glassOpacity)
                                    } else {
                                        Color.White.copy(alpha = 0.34f * glassOpacity)
                                    }
                                    drawRect(color = clearGlassColor)

                                    // Draw accent tabs aligned to capsule coordinates inside the droplet
                                    translate(
                                        left = padPx - geom.left,
                                        top = padPx - geom.top,
                                    ) {
                                        drawLayer(accentTabsLayer)
                                    }
                                }

                                lensCompositeLayer.renderEffect = lensEffect.asComposeRenderEffect()
                                translate(
                                    left = geom.left - padPx,
                                    top = geom.top - padPx,
                                ) {
                                    drawLayer(lensCompositeLayer)
                                }
                                true
                            } else {
                                false
                            }
                        } else {
                            false
                        }

                        if (!renderedWithAgsl) {
                            // API 29-32 (or shader fallback): clear droplet + center magnification + glossy double-rim
                            clipPath(lensDrawPath) {
                                if (canUseLensBackdrop) {
                                    val blurBleedPx = LENS_BACKDROP_BLEED.toPx()
                                    val bdW = ceil(geom.width + 2f * blurBleedPx).toInt().coerceAtLeast(1)
                                    val bdH = ceil(geom.height + 2f * blurBleedPx).toInt().coerceAtLeast(1)
                                    val srcOffsetX = (capsulePositionInRoot.x - backdropState.sourcePositionInRoot.x) +
                                        (geom.left - blurBleedPx)
                                    val srcOffsetY = (capsulePositionInRoot.y - backdropState.sourcePositionInRoot.y) +
                                        (geom.top - blurBleedPx)
                                    lensBackdropLayer.record(size = IntSize(bdW, bdH)) {
                                        translate(left = -srcOffsetX, top = -srcOffsetY) {
                                            drawLayer(backdropState.sourceLayer)
                                        }
                                    }
                                    translate(
                                        left = geom.left - blurBleedPx,
                                        top = geom.top - blurBleedPx,
                                    ) {
                                        drawLayer(lensBackdropLayer)
                                    }
                                }

                                val dropletFillBrush = if (isDark) {
                                    Brush.verticalGradient(
                                        colors = listOf(
                                            Color(0xFF2B3140).copy(alpha = 0.44f * glassOpacity),
                                            Color(0xFF171B24).copy(alpha = 0.34f * glassOpacity),
                                        ),
                                        startY = geom.top,
                                        endY = geom.bottom,
                                    )
                                } else {
                                    Brush.verticalGradient(
                                        colors = listOf(
                                            Color.White.copy(alpha = 0.56f * glassOpacity),
                                            Color(0xFFF3F7FC).copy(alpha = 0.38f * glassOpacity),
                                        ),
                                        startY = geom.top,
                                        endY = geom.bottom,
                                    )
                                }
                                drawRoundRect(
                                    brush = dropletFillBrush,
                                    topLeft = Offset(geom.left, geom.top),
                                    size = Size(geom.width, geom.height),
                                    cornerRadius = CornerRadius(geom.radius, geom.radius),
                                )

                                // Optical center magnification (~5.5%)
                                val magScale = 1f + 0.055f * clampedProgress
                                scale(
                                    scaleX = magScale,
                                    scaleY = magScale,
                                    pivot = Offset(geom.centerX, geom.centerY),
                                ) {
                                    drawLayer(accentTabsLayer)
                                }

                                // Inner glossy double-rim highlight
                                val innerInset = 2.5.dp.toPx()
                                val innerRadius = (geom.radius - innerInset).coerceAtLeast(1f)
                                drawRoundRect(
                                    brush = Brush.linearGradient(
                                        colorStops = arrayOf(
                                            0.0f to Color.White.copy(alpha = (if (isDark) 0.28f else 0.65f) * visualProgress),
                                            0.45f to Color.Transparent,
                                            1.0f to Color.White.copy(alpha = (if (isDark) 0.18f else 0.45f) * visualProgress),
                                        ),
                                        start = Offset(geom.left, geom.top),
                                        end = Offset(geom.right, geom.bottom),
                                    ),
                                    topLeft = Offset(geom.left + innerInset, geom.top + innerInset),
                                    size = Size(
                                        (geom.width - 2f * innerInset).coerceAtLeast(1f),
                                        (geom.height - 2f * innerInset).coerceAtLeast(1f),
                                    ),
                                    cornerRadius = CornerRadius(innerRadius, innerRadius),
                                    style = Stroke(width = 1.dp.toPx()),
                                )
                            }
                        }

                        // 5c: Crisp 1.25.dp 45° diagonal specular glass border scaled by lensProgress
                        if (visualProgress > 0.01f) {
                            drawLiquidLensBorder(
                                geom = geom,
                                progress = visualProgress,
                                isDark = isDark,
                            )
                        }
                    },
            )
        }
    }
}

@Composable
private fun GlassTabRow(
    tabs: List<GlassNavTab>,
    selectedIndex: Int,
    isAccentLayer: Boolean,
    isDark: Boolean,
    onAccessibilitySelectTab: ((Int, String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val contentColor = if (isAccentLayer) {
        MaterialTheme.colorScheme.primary
    } else if (isDark) {
        NeutralTabDark
    } else {
        NeutralTabLight
    }
    val fontWeight = if (isAccentLayer) FontWeight.SemiBold else FontWeight.Medium
    val badgeColor = if (isDark) HyperOsBlueDark else HyperOsBlue

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEachIndexed { index, tab ->
            val tabSelected = index == selectedIndex
            val tabDescription = if (tab.showBadge) "${tab.label}，有新版本" else tab.label
            val itemModifier = if (!isAccentLayer && onAccessibilitySelectTab != null) {
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .semantics(mergeDescendants = true) {
                        role = Role.Tab
                        selected = tabSelected
                        contentDescription = tabDescription
                        onClick(label = tabDescription) {
                            if (index != selectedIndex) {
                                onAccessibilitySelectTab(index, tab.route)
                            }
                            true
                        }
                    }
            } else {
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
            }

            Column(
                modifier = itemModifier,
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (isAccentLayer) tab.selectedIcon else tab.unselectedIcon,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(TAB_ICON_SIZE),
                    )
                    if (tab.showBadge) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .offset(x = 3.dp, y = (-1).dp)
                                .size(BADGE_DOT_SIZE)
                                .background(color = badgeColor, shape = CircleShape),
                        )
                    }
                }
                Text(
                    text = tab.label,
                    color = contentColor,
                    fontSize = 10.sp,
                    lineHeight = 12.sp,
                    fontWeight = fontWeight,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Clip,
                )
            }
        }
    }
}

private data class LensGeometry(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val centerX: Float,
    val centerY: Float,
    val radius: Float,
    val stretchX: Float,
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
}

private fun computeLensGeometry(
    capsuleWidth: Float,
    capsuleHeight: Float,
    insetPx: Float,
    tabCount: Int,
    indicatorPos: Float,
    lensProgress: Float,
    absVelocity: Float,
): LensGeometry {
    val slotWidth = ((capsuleWidth - 2f * insetPx) / tabCount.coerceAtLeast(1)).coerceAtLeast(1f)
    val basePillHeight = (capsuleHeight - 2f * insetPx).coerceAtLeast(1f)
    val stretchX = (absVelocity * 0.028f).coerceIn(0f, 0.20f)
    val squashY = (stretchX * 0.35f).coerceIn(0f, 0.07f)
    val lensScaleX = 1f + 0.12f * lensProgress + stretchX
    val lensScaleY = 1f + 0.24f * lensProgress - squashY
    val width = (slotWidth * lensScaleX).coerceAtLeast(1f)
    val height = (basePillHeight * lensScaleY).coerceAtLeast(1f)
    val centerX = insetPx + (indicatorPos + 0.5f) * slotWidth
    val centerY = capsuleHeight * 0.5f
    val left = centerX - width * 0.5f
    val top = centerY - height * 0.5f
    val radius = min(width, height) * 0.5f
    return LensGeometry(
        left = left,
        top = top,
        width = width,
        height = height,
        centerX = centerX,
        centerY = centerY,
        radius = radius,
        stretchX = stretchX,
    )
}

private fun DrawScope.drawFrostedGlassOverlay(
    isDark: Boolean,
    fullOpaqueFallback: Boolean,
) {
    val colors = if (isDark) {
        if (fullOpaqueFallback) {
            listOf(Color(0xEB1D212B), Color(0xF013161D))
        } else {
            listOf(Color(0xA6191D26), Color(0xB312151C))
        }
    } else {
        if (fullOpaqueFallback) {
            listOf(Color(0xF2FFFFFF), Color(0xEBF3F6FA))
        } else {
            listOf(Color(0xADFFFFFF), Color(0x9EF5F8FC))
        }
    }
    drawRect(
        brush = Brush.verticalGradient(colors = colors),
    )
}

private fun DrawScope.drawOuterCapsuleBorders(
    capsuleRadius: Float,
    isDark: Boolean,
) {
    // Crisp hairline contrast stroke around the outer perimeter
    val hairlinePx = 0.5.dp.toPx()
    val hairlineHalf = hairlinePx * 0.5f
    val hairlineColor = if (isDark) {
        Color.Black.copy(alpha = 0.34f)
    } else {
        Color(0xFF0F172A).copy(alpha = 0.09f)
    }
    drawRoundRect(
        color = hairlineColor,
        topLeft = Offset(hairlineHalf, hairlineHalf),
        size = Size(
            (size.width - hairlinePx).coerceAtLeast(1f),
            (size.height - hairlinePx).coerceAtLeast(1f),
        ),
        cornerRadius = CornerRadius(
            (capsuleRadius - hairlineHalf).coerceAtLeast(1f),
            (capsuleRadius - hairlineHalf).coerceAtLeast(1f),
        ),
        style = Stroke(width = hairlinePx),
    )

    // 45° diagonal specular glass border
    val specStrokePx = 1.dp.toPx()
    val specInset = specStrokePx * 0.5f + hairlinePx * 0.5f
    val specBrush = if (isDark) {
        Brush.linearGradient(
            colorStops = arrayOf(
                0.00f to Color.White.copy(alpha = 0.44f),
                0.24f to Color.White.copy(alpha = 0.14f),
                0.50f to Color.White.copy(alpha = 0.05f),
                0.76f to Color.White.copy(alpha = 0.13f),
                1.00f to Color.White.copy(alpha = 0.30f),
            ),
            start = Offset.Zero,
            end = Offset(size.width, size.height),
        )
    } else {
        Brush.linearGradient(
            colorStops = arrayOf(
                0.00f to Color.White.copy(alpha = 0.96f),
                0.28f to Color.White.copy(alpha = 0.46f),
                0.52f to Color.White.copy(alpha = 0.24f),
                0.78f to Color.White.copy(alpha = 0.48f),
                1.00f to Color.White.copy(alpha = 0.84f),
            ),
            start = Offset.Zero,
            end = Offset(size.width, size.height),
        )
    }
    drawRoundRect(
        brush = specBrush,
        topLeft = Offset(specInset, specInset),
        size = Size(
            (size.width - 2f * specInset).coerceAtLeast(1f),
            (size.height - 2f * specInset).coerceAtLeast(1f),
        ),
        cornerRadius = CornerRadius(
            (capsuleRadius - specInset).coerceAtLeast(1f),
            (capsuleRadius - specInset).coerceAtLeast(1f),
        ),
        style = Stroke(width = specStrokePx),
    )
}

private fun DrawScope.drawLiquidLensBorder(
    geom: LensGeometry,
    progress: Float,
    isDark: Boolean,
) {
    // Subtle outer hairline on light surfaces so the crystal droplet stays defined over pure white
    if (!isDark) {
        val outerHairline = 0.5.dp.toPx()
        drawRoundRect(
            color = Color(0xFF0F172A).copy(alpha = 0.09f * progress),
            topLeft = Offset(geom.left, geom.top),
            size = Size(geom.width, geom.height),
            cornerRadius = CornerRadius(geom.radius, geom.radius),
            style = Stroke(width = outerHairline),
        )
    }

    val strokePx = 1.25.dp.toPx()
    val halfStroke = strokePx * 0.5f
    val borderBrush = if (isDark) {
        Brush.linearGradient(
            colorStops = arrayOf(
                0.00f to Color.White.copy(alpha = 0.72f * progress),
                0.26f to Color.White.copy(alpha = 0.24f * progress),
                0.50f to Color.White.copy(alpha = 0.08f * progress),
                0.74f to Color.White.copy(alpha = 0.22f * progress),
                1.00f to Color.White.copy(alpha = 0.54f * progress),
            ),
            start = Offset(geom.left, geom.top),
            end = Offset(geom.right, geom.bottom),
        )
    } else {
        Brush.linearGradient(
            colorStops = arrayOf(
                0.00f to Color.White.copy(alpha = 0.96f * progress),
                0.28f to Color.White.copy(alpha = 0.44f * progress),
                0.50f to Color.White.copy(alpha = 0.20f * progress),
                0.74f to Color.White.copy(alpha = 0.42f * progress),
                1.00f to Color.White.copy(alpha = 0.84f * progress),
            ),
            start = Offset(geom.left, geom.top),
            end = Offset(geom.right, geom.bottom),
        )
    }
    drawRoundRect(
        brush = borderBrush,
        topLeft = Offset(geom.left + halfStroke, geom.top + halfStroke),
        size = Size(
            (geom.width - strokePx).coerceAtLeast(1f),
            (geom.height - strokePx).coerceAtLeast(1f),
        ),
        cornerRadius = CornerRadius(
            (geom.radius - halfStroke).coerceAtLeast(1f),
            (geom.radius - halfStroke).coerceAtLeast(1f),
        ),
        style = Stroke(width = strokePx),
    )
}

private suspend fun animateLiquidTapSlide(
    targetIndex: Int,
    indicatorPos: Animatable<Float, AnimationVector1D>,
    lensProgress: Animatable<Float, AnimationVector1D>,
) {
    coroutineScope {
        val inflateJob = launch(start = CoroutineStart.UNDISPATCHED) {
            lensProgress.animateTo(1f, LENS_INFLATE_SPRING)
        }
        val slideJob = launch(start = CoroutineStart.UNDISPATCHED) {
            indicatorPos.animateTo(targetIndex.toFloat(), INDICATOR_SLIDE_SPRING)
        }

        // Keep the inflated droplet alive across the flight (~160-220ms) and deflate smoothly
        // as it lands on the target tab (~280-320ms total visual transition).
        val startNanos = withFrameNanos { it }
        while (slideJob.isActive) {
            val nowNanos = withFrameNanos { it }
            val elapsedMs = (nowNanos - startNanos) / 1_000_000f
            val remainingDist = abs(indicatorPos.value - targetIndex.toFloat())
            val speed = abs(indicatorPos.velocity)
            if ((elapsedMs >= 155f && remainingDist < 0.14f && speed < 2.2f) || elapsedMs >= 250f) {
                break
            }
        }
        inflateJob.cancel()
        lensProgress.animateTo(0f, LENS_DEFLATE_SPRING)
        slideJob.join()
    }
}

private fun rawTabPositionWithRubberBand(
    xPx: Float,
    insetPx: Float,
    slotWidth: Float,
    tabCount: Int,
): Float {
    if (tabCount <= 1 || slotWidth <= 0f) return 0f
    val maxIndex = (tabCount - 1).toFloat()
    val raw = (xPx - insetPx) / slotWidth - 0.5f
    return when {
        raw < 0f -> {
            val over = -raw
            -MAX_EDGE_RUBBER_BAND * (over / (over + 0.55f))
        }
        raw > maxIndex -> {
            val over = raw - maxIndex
            maxIndex + MAX_EDGE_RUBBER_BAND * (over / (over + 0.55f))
        }
        else -> raw
    }
}

private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

private fun performDetentHaptic(view: View) {
    val feedbackConstant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        segmentFrequentTickConstant()
    } else {
        HapticFeedbackConstants.CLOCK_TICK
    }
    view.performHapticFeedback(feedbackConstant)
}

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private fun segmentFrequentTickConstant(): Int = HapticFeedbackConstants.SEGMENT_FREQUENT_TICK

@RequiresApi(Build.VERSION_CODES.S)
private fun createBlurRenderEffect(radiusPx: Float): AndroidRenderEffect {
    val safeRadius = radiusPx.coerceAtLeast(0.5f)
    return AndroidRenderEffect.createBlurEffect(
        safeRadius,
        safeRadius,
        AndroidShader.TileMode.CLAMP,
    )
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun createRuntimeShaderSafe(agsl: String): RuntimeShader? =
    runCatching { RuntimeShader(agsl) }.getOrNull()

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun buildCapsuleGlassEffect(
    shader: RuntimeShader?,
    blurRadiusPx: Float,
    capsuleWidth: Float,
    capsuleHeight: Float,
    bleedPx: Float,
    bevelWidthPx: Float,
    refractPx: Float,
    isDark: Boolean,
): Pair<AndroidRenderEffect, Boolean> {
    val blurEffect = createBlurRenderEffect(blurRadiusPx)
    if (shader == null) return blurEffect to false

    val chained = runCatching {
        shader.setFloatUniform(
            "uCenter",
            bleedPx + capsuleWidth * 0.5f,
            bleedPx + capsuleHeight * 0.5f,
        )
        shader.setFloatUniform("uHalfSize", capsuleWidth * 0.5f, capsuleHeight * 0.5f)
        shader.setFloatUniform("uRadius", capsuleHeight * 0.5f)
        shader.setFloatUniform("uBevelWidth", bevelWidthPx)
        shader.setFloatUniform("uRefractPx", refractPx)
        shader.setFloatUniform("uSaturation", if (isDark) 1.22f else 1.16f)
        shader.setFloatUniform("uIsDark", if (isDark) 1f else 0f)
        shader.setFloatUniform(
            "uLayerSize",
            capsuleWidth + 2f * bleedPx,
            capsuleHeight + 2f * bleedPx,
        )
        val shaderEffect = AndroidRenderEffect.createRuntimeShaderEffect(shader, "content")
        AndroidRenderEffect.createChainEffect(shaderEffect, blurEffect)
    }.getOrNull()

    return if (chained != null) chained to true else blurEffect to false
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun buildLiquidLensEffect(
    shader: RuntimeShader,
    centerX: Float,
    centerY: Float,
    halfWidth: Float,
    halfHeight: Float,
    radius: Float,
    progress: Float,
    isDark: Boolean,
    layerWidth: Float,
    layerHeight: Float,
): AndroidRenderEffect? = runCatching {
    shader.setFloatUniform("uCenter", centerX, centerY)
    shader.setFloatUniform("uHalfSize", halfWidth, halfHeight)
    shader.setFloatUniform("uRadius", radius)
    shader.setFloatUniform("uProgress", progress)
    shader.setFloatUniform("uIsDark", if (isDark) 1f else 0f)
    shader.setFloatUniform("uLayerSize", layerWidth, layerHeight)
    AndroidRenderEffect.createRuntimeShaderEffect(shader, "content")
}.getOrNull()

/**
 * Outer frosted capsule AGSL shader (API 33+).
 * Runs chained after the 18.dp Gaussian blur to apply curved perimeter bevel optical refraction,
 * subtle color vibrancy lift, frosted milk/obsidian tint balance, and soft 45° internal bevel sheen.
 */
private const val CAPSULE_GLASS_AGSL = """
uniform shader content;
uniform float2 uCenter;
uniform float2 uHalfSize;
uniform float uRadius;
uniform float uBevelWidth;
uniform float uRefractPx;
uniform float uSaturation;
uniform float uIsDark;
uniform float2 uLayerSize;

float sdRoundedBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + float2(r);
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
}

float2 sdRoundedBoxGrad(float2 p, float2 b, float r) {
    float2 s = float2(p.x >= 0.0 ? 1.0 : -1.0, p.y >= 0.0 ? 1.0 : -1.0);
    float2 q = abs(p) - b + float2(r);
    float2 g;
    if (q.x > 0.0 || q.y > 0.0) {
        float2 m = max(q, float2(0.0));
        float len = max(length(m), 0.0001);
        g = m / len;
    } else {
        g = (q.x > q.y) ? float2(1.0, 0.0) : float2(0.0, 1.0);
    }
    return g * s;
}

half4 main(float2 fragCoord) {
    float2 p = fragCoord - uCenter;
    float d = sdRoundedBox(p, uHalfSize, uRadius);
    float2 n = sdRoundedBoxGrad(p, uHalfSize, uRadius);

    float edgeDepth = clamp(-d / max(uBevelWidth, 1.0), 0.0, 1.0);
    float bevelCurve = pow(max(1.0 - edgeDepth, 0.0001), 2.2);

    float2 minBounds = float2(1.0);
    float2 maxBounds = max(uLayerSize - float2(1.0), float2(1.0));
    float2 sampleCoord = clamp(fragCoord - n * (bevelCurve * uRefractPx), minBounds, maxBounds);

    float4 src = float4(content.eval(sampleCoord));
    float srcAlpha = max(src.a, 0.001);
    float3 rgb = clamp(src.rgb / srcAlpha, 0.0, 1.0);

    // Subtle saturation lift so underlying photos glow softly through the frosted acrylic
    float luma = dot(rgb, float3(0.299, 0.587, 0.114));
    rgb = clamp(mix(float3(luma), rgb, uSaturation), 0.0, 1.0);

    // Frosted glass milk (light) / smoked obsidian (dark) tint balance
    float3 glassTint = (uIsDark > 0.5)
        ? float3(0.082, 0.092, 0.115)
        : float3(0.985, 0.992, 1.0);
    float tintMix = (uIsDark > 0.5) ? 0.62 : 0.64;
    rgb = mix(rgb, glassTint, tintMix);

    // Subtle 45° diagonal bevel sheen along the capsule rim
    float2 lightDir = float2(-0.70710678, -0.70710678);
    float align = dot(n, lightDir);
    float diagSheen = pow(max(align, 0.0001), 1.8) * 0.85 + pow(max(-align, 0.0001), 2.2) * 0.45;
    float bevelGlow = bevelCurve * (0.04 + 0.11 * diagSheen) * ((uIsDark > 0.5) ? 0.85 : 1.0);
    rgb = clamp(rgb + float3(bevelGlow), 0.0, 1.0);

    return half4(half3(rgb), 1.0);
}
"""

/**
 * Active liquid glass droplet lens AGSL shader (API 33+).
 * Applies convex rim optical refraction, ~5.5% center magnification, subtle RGB chromatic edge
 * dispersion along the curved meniscus, and a 45° diagonal Fresnel double-rim specular highlight.
 */
private const val LIQUID_LENS_AGSL = """
uniform shader content;
uniform float2 uCenter;
uniform float2 uHalfSize;
uniform float uRadius;
uniform float uProgress;
uniform float uIsDark;
uniform float2 uLayerSize;

float sdRoundedBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + float2(r);
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
}

float2 sdRoundedBoxGrad(float2 p, float2 b, float r) {
    float2 s = float2(p.x >= 0.0 ? 1.0 : -1.0, p.y >= 0.0 ? 1.0 : -1.0);
    float2 q = abs(p) - b + float2(r);
    float2 g;
    if (q.x > 0.0 || q.y > 0.0) {
        float2 m = max(q, float2(0.0));
        float len = max(length(m), 0.0001);
        g = m / len;
    } else {
        g = (q.x > q.y) ? float2(1.0, 0.0) : float2(0.0, 1.0);
    }
    return g * s;
}

half4 main(float2 fragCoord) {
    float2 p = fragCoord - uCenter;
    float d = sdRoundedBox(p, uHalfSize, uRadius);

    // Anti-aliased stadium droplet silhouette
    float alphaMask = 1.0 - smoothstep(-0.75, 0.75, d);
    if (alphaMask <= 0.001) {
        return half4(0.0);
    }

    float2 n = sdRoundedBoxGrad(p, uHalfSize, uRadius);
    float rimBand = max(uRadius * 0.52, 1.0);
    float depthNorm = clamp(-d / rimBand, 0.0, 1.0);
    float rimCurve = pow(max(1.0 - depthNorm, 0.0001), 2.35);

    // ~5.5% center optical magnification + curved convex rim refraction
    float mag = 0.055 * uProgress;
    float2 magCoord = uCenter + p * (1.0 - mag);
    float rimRefract = rimCurve * (uRadius * 0.36) * uProgress;
    float2 baseSample = magCoord - n * rimRefract;

    // Subtle RGB chromatic dispersion concentrated on the steep outer glass meniscus
    float disp = rimCurve * (max(uRadius * 0.032, 1.2) * uProgress);
    float2 minBounds = float2(1.0);
    float2 maxBounds = max(uLayerSize - float2(1.0), float2(1.0));
    float2 uvR = clamp(baseSample - n * disp, minBounds, maxBounds);
    float2 uvG = clamp(baseSample,            minBounds, maxBounds);
    float2 uvB = clamp(baseSample + n * disp, minBounds, maxBounds);

    float4 sR = float4(content.eval(uvR));
    float4 sG = float4(content.eval(uvG));
    float4 sB = float4(content.eval(uvB));

    float3 premulRgb = float3(sR.r, sG.g, sB.b);
    float refractedAlpha = clamp((sR.a + sG.a + sB.a) * 0.3333333, 0.0, 1.0);
    float3 rgb = clamp(premulRgb / max(refractedAlpha, 0.001), 0.0, 1.0);

    // 45° diagonal Fresnel double-rim specular highlight (strictly ascending smoothstep edges)
    float2 lightDir = float2(-0.70710678, -0.70710678);
    float align = dot(n, lightDir);
    float diagSheen = pow(max(align, 0.0001), 1.6) * 0.95 + pow(max(-align, 0.0001), 2.0) * 0.56;

    float edgeDistPx = max(-d, 0.0);
    float outerRimWidth = max(uRadius * 0.06, 2.0);
    float innerRimStart = max(uRadius * 0.05, 1.5);
    float innerRimEnd = max(uRadius * 0.17, 4.5);

    float outerRim = 1.0 - smoothstep(0.0, outerRimWidth, edgeDistPx);
    float innerRim = (1.0 - smoothstep(innerRimStart, innerRimEnd, edgeDistPx)) *
        smoothstep(0.0, innerRimStart, edgeDistPx);
    float specBoost = (outerRim * (0.26 + 0.54 * diagSheen) + innerRim * (0.09 + 0.24 * diagSheen)) * uProgress;
    float specStrength = (uIsDark > 0.5) ? 0.84 : 0.96;

    // Gentle dome curvature shading from top highlight to lower meniscus
    float hy = max(uHalfSize.y, 1.0);
    float domeShade = smoothstep(-hy, hy, p.y) * 0.04 * uProgress;
    rgb = clamp(rgb - float3(domeShade) + float3(specBoost * specStrength), 0.0, 1.0);

    float outAlpha = clamp(max(refractedAlpha, clamp(specBoost * 0.65, 0.0, 1.0)) * alphaMask, 0.0, 1.0);
    return half4(half3(rgb * outAlpha), half(outAlpha));
}
"""
