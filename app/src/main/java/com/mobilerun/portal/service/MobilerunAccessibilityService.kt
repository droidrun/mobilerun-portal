package com.mobilerun.portal.service

import com.mobilerun.portal.skydive.SkydiveService
import com.mobilerun.portal.skydive.SkydiveState
import com.mobilerun.portal.skydive.SkydiveTarget
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.os.SystemClock
import android.widget.Toast
import com.mobilerun.portal.R
import com.mobilerun.portal.model.ElementNode
import com.mobilerun.portal.model.PhoneState
import com.mobilerun.portal.api.ApiHandler
import com.mobilerun.portal.core.AccessibilityTraversalGuard
import com.mobilerun.portal.core.AccessibilityRootResolver
import com.mobilerun.portal.core.StateRepository
import com.mobilerun.portal.config.ConfigManager
import com.mobilerun.portal.input.MobilerunKeyboardIME
import com.mobilerun.portal.ui.overlay.OverlayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import java.util.concurrent.atomic.AtomicBoolean
import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.concurrent.CompletableFuture
import com.mobilerun.portal.events.EventHub
import com.mobilerun.portal.events.PortalWebSocketServer
import com.mobilerun.portal.keepalive.KeepAliveController
import com.mobilerun.portal.keepalive.KeepAliveRecoveryActivity
import com.mobilerun.portal.triggers.TriggerRuntime
import androidx.core.app.NotificationCompat
import java.util.Collections
import java.util.IdentityHashMap

@SuppressLint("AccessibilityPolicy")
class MobilerunAccessibilityService : AccessibilityService(), ConfigManager.ConfigChangeListener {

    companion object {
        const val TAG = "MobilerunAccessibility"
        const val ACTION_DISABLE_LOCAL_WS_SERVER =
            "com.mobilerun.portal.action.DISABLE_LOCAL_WS_SERVER"
        @Volatile
        private var instance: MobilerunAccessibilityService? = null
        private val connectedState = MutableLiveData(false)
        val isConnected: LiveData<Boolean> = connectedState
        private const val MIN_ELEMENT_SIZE = 5
        private const val TOAST_DEBOUNCE_MS = 60_000L
        private const val AUTO_ACCEPT_FAILURE_TOAST_DEBOUNCE_MS = 10_000L
        private const val RECORD_AUDIO_RECHECK_MS = 250L
        private const val MAX_RECORD_AUDIO_RECHECKS = 20
        private const val LOCAL_WS_NOTIFICATION_CHANNEL_ID = "local_ws_connection_channel"
        private const val LOCAL_WS_NOTIFICATION_ID = 2003
        internal const val VISIBLE_ELEMENTS_STALE_GRACE_MS = 750L

        // Periodic update constants
        private const val REFRESH_INTERVAL_MS = 250L // Update every 250ms
        private const val MIN_FRAME_TIME_MS = 16L // Minimum time between frames (roughly 60 FPS)

        internal fun shouldReuseVisibleElementsSnapshot(
            cachedElementCount: Int,
            snapshotTimeMs: Long,
            nowMs: Long,
            snapshotPackageName: String,
            currentPackageName: String,
            snapshotActivityName: String,
            currentActivityName: String,
            snapshotScreenWidth: Int,
            currentScreenWidth: Int,
            snapshotScreenHeight: Int,
            currentScreenHeight: Int,
        ): Boolean {
            val snapshotAgeMs = nowMs - snapshotTimeMs
            return cachedElementCount > 0 &&
                    snapshotTimeMs > 0L &&
                    snapshotAgeMs in 0L..VISIBLE_ELEMENTS_STALE_GRACE_MS &&
                    snapshotPackageName == currentPackageName &&
                    snapshotActivityName == currentActivityName &&
                    snapshotScreenWidth == currentScreenWidth &&
                    snapshotScreenHeight == currentScreenHeight
        }

        internal fun updateScreenBounds(bounds: Rect, width: Int, height: Int): Boolean {
            val safeWidth = width.coerceAtLeast(0)
            val safeHeight = height.coerceAtLeast(0)
            val changed = bounds.left != 0 ||
                    bounds.top != 0 ||
                    bounds.right != safeWidth ||
                    bounds.bottom != safeHeight
            bounds.left = 0
            bounds.top = 0
            bounds.right = safeWidth
            bounds.bottom = safeHeight
            return changed
        }

        internal fun recycleAccessibilityRoots(roots: Iterable<AccessibilityNodeInfo>) {
            roots.forEach { root ->
                try {
                    root.recycle()
                } catch (e: RuntimeException) {
                    try {
                        Log.e(TAG, "Unable to recycle accessibility root: ${e.message}", e)
                    } catch (_: RuntimeException) {
                        // android.util.Log is unavailable in local JVM tests.
                    }
                }
            }
        }

        fun getInstance(): MobilerunAccessibilityService? = instance

        fun calculateInputText(
            currentText: String?,
            hintText: String?,
            newText: String,
            clear: Boolean
        ): String {
            return calculateInputText(
                currentText = currentText,
                hintText = hintText,
                newText = newText,
                clear = clear,
                selectionStart = null,
                selectionEnd = null,
            )
        }

        fun calculateInputText(
            currentText: String?,
            hintText: String?,
            newText: String,
            clear: Boolean,
            selectionStart: Int?,
            selectionEnd: Int?,
        ): String {
            if (clear) return newText

            val safeCurrentText = currentText.orEmpty()

            // If the current text matches the hint text, treat it as empty.
            if (hintText != null && safeCurrentText == hintText) return newText

            val length = safeCurrentText.length
            val rawStart = selectionStart ?: length
            val rawEnd = selectionEnd ?: rawStart
            val start = rawStart.coerceIn(0, length)
            val end = rawEnd.coerceIn(0, length)
            val replaceStart = minOf(start, end)
            val replaceEnd = maxOf(start, end)

            val before = safeCurrentText.take(replaceStart)
            val after = safeCurrentText.substring(replaceEnd)
            return before + newText + after
        }

        fun calculateDeleteText(
            currentText: String?,
            hintText: String?,
            count: Int,
            forward: Boolean,
            selectionStart: Int?,
            selectionEnd: Int?,
        ): String? {
            if (count <= 0) return currentText

            val safeCurrentText = currentText.orEmpty()

            if (hintText != null && safeCurrentText == hintText) return null
            if (safeCurrentText.isEmpty()) return null

            val length = safeCurrentText.length
            val rawStart = selectionStart ?: length
            val rawEnd = selectionEnd ?: rawStart
            val start = rawStart.coerceIn(0, length)
            val end = rawEnd.coerceIn(0, length)
            val replaceStart = minOf(start, end)
            val replaceEnd = maxOf(start, end)

            if (replaceStart != replaceEnd) {
                return safeCurrentText.take(replaceStart) + safeCurrentText.substring(replaceEnd)
            }

            return if (forward) {
                val deleteEnd = minOf(length, replaceEnd + count)
                if (deleteEnd == replaceEnd) safeCurrentText
                else safeCurrentText.take(replaceEnd) + safeCurrentText.substring(deleteEnd)
            } else {
                val deleteStart = maxOf(0, replaceStart - count)
                if (deleteStart == replaceStart) safeCurrentText
                else safeCurrentText.substring(0, deleteStart) + safeCurrentText.substring(
                    replaceStart
                )
            }
        }
    }

    private lateinit var overlayManager: OverlayManager
    private val screenBounds = Rect()
    private lateinit var configManager: ConfigManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastWebSocketServerToastAtMs = 0L
    private var lastAutoAcceptFailureToastAtMs = 0L
    private val portalAppLabel by lazy { packageManager.getApplicationLabel(applicationInfo).toString() }
    private val recordAudioRecheck = Runnable { autoAcceptRecordAudio() }
    private var recordAudioRechecks = 0

    // Servers
    // TODO Make nullable
    private lateinit var actionDispatcher: ActionDispatcher
    private var socketServer: SocketServer? = null
    private var apiHandler: ApiHandler? = null
    private var websocketServer: PortalWebSocketServer? = null

    // Periodic update state
    private var isInitialized = false
    private val isProcessing = AtomicBoolean(false)
    private var lastUpdateTime = 0L
    private var currentPackageName: String = ""
    private var currentActivityName: String = ""
    private val foregroundApplicationTransitionTracker =
        ForegroundApplicationTransitionTracker(EventHub::emit)
    private val visibleElements = mutableListOf<ElementNode>()
    private var visibleElementsSnapshotTimeMs = 0L
    private var visibleElementsSnapshotPackageName = ""
    private var visibleElementsSnapshotActivityName = ""
    private var visibleElementsSnapshotScreenWidth = 0
    private var visibleElementsSnapshotScreenHeight = 0

    override fun onCreate() {
        super.onCreate()
        overlayManager = OverlayManager(this)
        refreshScreenBounds()

        // Initialize ConfigManager
        configManager = ConfigManager.getInstance(this)
        configManager.addListener(this)

        // Initialize Event System
        EventHub.init(configManager)
        TriggerRuntime.initialize(this)

        // Initialize SocketServer with ApiHandler
        val stateRepo = StateRepository(this)
        val apiHandler = ApiHandler(
            stateRepo,
            { MobilerunKeyboardIME.getInstance() },
            { packageManager },
            {
                try {
                    packageManager.getPackageInfo(packageName, 0).versionName
                } catch (e: Exception) {
                    "unknown"
                }
            },
            this
        )

        this.apiHandler = apiHandler
        actionDispatcher = ActionDispatcher(apiHandler)
        socketServer = SocketServer(apiHandler, configManager, actionDispatcher)

        isInitialized = true
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        TriggerRuntime.initialize(this)

        serviceInfo = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPES_ALL_MASK

            packageNames = null

            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC

            // Set flags for better access
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE

            // Enable screenshot capability (API 34+)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_2_FINGER_PASSTHROUGH
            }
            // Lets Skydive type into the focused field without switching the user's keyboard.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                flags = flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
            }
        }

        applyConfiguration()

        startPeriodicUpdates()

        startSocketServerIfEnabled()
        startWebSocketServerIfEnabled()
        val keepAliveReconcileResult = KeepAliveController.reconcileBestEffort(this)
        keepAliveReconcileResult.deferredReason?.let { reason ->
            Log.w(
                TAG,
                "Deferred keep-awake reconcile during accessibility startup: $reason",
            )
        }

        Log.d(TAG, "Accessibility service connected and configured")
        connectedState.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            SkydiveService.active?.onAccessibilityEvent(event)
        }
        val eventPackage = event?.packageName?.toString() ?: ""
        val eventClassName = event?.className?.toString() ?: ""

        // Detect package changes
        if (eventPackage.isNotEmpty() && eventPackage != currentPackageName && currentPackageName.isNotEmpty()) {
            resetOverlayState()
        }

        if (eventPackage.isNotEmpty()) {
            currentPackageName = eventPackage
        }

        val foregroundApplication = ForegroundApplicationWindowResolver.resolve(event) { windows }
        foregroundApplicationTransitionTracker.advance(foregroundApplication?.packageName)

        // Capture activity name from TYPE_WINDOW_STATE_CHANGED events
        // These events typically indicate navigation to a new activity/screen
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            foregroundApplication != null
        ) {
            if (eventClassName.isNotEmpty() && !eventClassName.startsWith("android.")) {
                // Filter out Android system dialogs and only keep app activities
                currentActivityName = eventClassName
                Log.d(TAG, "Activity changed: $currentActivityName")
            }
        }

        // Auto-accept MediaProjection dialog (only when reverse connection is active and setting is enabled)
        if (MediaProjectionAutoAccept.isMediaProjectionDialog(event, eventClassName) &&
            ReverseConnectionService.getInstance() != null &&
            configManager.screenShareAutoAcceptEnabled &&
            AutoAcceptGate.isMediaProjectionArmed()
        ) {
            val rootNode = rootInActiveWindow
            if (rootNode != null) {
                try {
                    val result = MediaProjectionAutoAccept.tryAutoAccept(rootNode, eventClassName)
                    if (result is MediaProjectionAutoAccept.AutoAcceptResult.Failed) {
                        showAutoAcceptFailedToastIfEnoughTimeIsPassed()
                    }
                } finally {
                    rootNode.recycle()
                }
            }
        }

        // Auto-accept Portal's own Record audio prompt (same setting as screen share)
        if (RecordAudioAutoAccept.isPermissionDialog(event, eventClassName)) {
            recordAudioRechecks = 0
            autoAcceptRecordAudio()
        }

        if (PackageInstallerAutoAccept.isInstallDialog(event, eventClassName) &&
            configManager.installAutoAcceptEnabled &&
            AutoAcceptGate.isInstallArmed()
        ) {
            val rootNode = rootInActiveWindow
            if (rootNode != null) {
                try {
                    PackageInstallerAutoAccept.tryAutoAccept(rootNode, eventClassName)
                } finally {
                    rootNode.recycle()
                }
            }
        }

        // Trigger update on relevant events
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                // Use a faster handling instead of clearing elements
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshScreenBounds()
        clearVisibleElementSnapshot()
        refreshVisibleElements()
    }

    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.TIRAMISU)
    override fun onCreateInputMethod(): android.accessibilityservice.InputMethod = SkydiveTarget.inputMethod(this)

    private fun endSkydiveSession() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            SkydiveService.active?.end(SkydiveState.End.ControlsOff)
        }
    }

    // Periodic update runnable
    private val updateRunnable = object : Runnable {
        override fun run() {
            if (isInitialized && configManager.overlayVisible) {
                val currentTime = System.currentTimeMillis()
                val timeSinceLastUpdate = currentTime - lastUpdateTime

                if (timeSinceLastUpdate >= MIN_FRAME_TIME_MS) {
                    refreshVisibleElements()
                    lastUpdateTime = currentTime
                }
            }
            mainHandler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    private fun startPeriodicUpdates() {
        lastUpdateTime = System.currentTimeMillis()
        mainHandler.postDelayed(updateRunnable, REFRESH_INTERVAL_MS)
        Log.d(TAG, "Started periodic updates")
    }

    private fun stopPeriodicUpdates() {
        mainHandler.removeCallbacks(updateRunnable)
        Log.d(TAG, "Stopped periodic updates")
    }

    private fun refreshVisibleElements() {
        if (!isProcessing.compareAndSet(false, true)) {
            return // Already processing
        }

        try {
            if (currentPackageName.isEmpty()) {
                overlayManager.clearElements()
                overlayManager.refreshOverlay()
                clearVisibleElementSnapshot()
                return
            }

            // Get fresh elements
            val elements = getVisibleElementsInternal()

            // Update overlay if visible
            if (configManager.overlayVisible) {
                overlayManager.clearElements()

                elements.forEach { rootElement ->
                    addElementAndChildrenToOverlay(rootElement, 0)
                }

                overlayManager.refreshOverlay()
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error refreshing visible elements: ${e.message}", e)
        } finally {
            isProcessing.set(false)
        }
    }

    private fun applyAutoOffset() {
        val autoOffset = overlayManager.calculateAutoOffset()
        configManager.overlayOffset = autoOffset
        overlayManager.setPositionOffsetY(autoOffset)
    }

    private fun resetOverlayState() {
        try {
            overlayManager.clearElements()
            overlayManager.refreshOverlay()
            clearVisibleElementSnapshot()
            Log.d(TAG, "Reset overlay state for package change")
        } catch (e: Exception) {
            Log.e(TAG, "Error resetting overlay state: ${e.message}", e)
        }
    }

    private fun clearElementList() {
        for (element in visibleElements) {
            try {
                element.nodeInfo.recycle()
            } catch (e: Exception) {
                Log.e(TAG, "Error recycling node: ${e.message}")
            }
        }
        visibleElements.clear()
    }

    private fun clearVisibleElementSnapshot() {
        clearElementList()
        visibleElementsSnapshotTimeMs = 0L
        visibleElementsSnapshotPackageName = ""
        visibleElementsSnapshotActivityName = ""
        visibleElementsSnapshotScreenWidth = 0
        visibleElementsSnapshotScreenHeight = 0
    }

    private fun applyConfiguration() {
        mainHandler.post {
            try {
                val config = configManager.getCurrentConfiguration()
                if (config.overlayVisible) {
                    overlayManager.showOverlay()
                } else {
                    overlayManager.hideOverlay()
                }

                // Apply offset: auto or manual
                val offsetToApply = if (config.autoOffsetEnabled) {
                    // Only calculate auto offset if it hasn't been calculated before
                    if (!config.autoOffsetCalculated) {
                        val autoOffset = overlayManager.calculateAutoOffset()
                        // Save the calculated auto offset back to ConfigManager
                        // so MainActivity can read the correct value
                        configManager.overlayOffset = autoOffset
                        // Mark that auto offset has been calculated
                        configManager.autoOffsetCalculated = true
                        Log.d(TAG, "Auto offset calculated for the first time: $autoOffset")
                        autoOffset
                    } else {
                        // Use the previously calculated/saved offset
                        val savedOffset = config.overlayOffset
                        Log.d(TAG, "Using previously calculated auto offset: $savedOffset")
                        savedOffset
                    }
                } else {
                    config.overlayOffset
                }

                overlayManager.setPositionOffsetY(offsetToApply)
            } catch (e: Exception) {
                Log.e(TAG, "Error applying configuration: ${e.message}", e)
            }
        }
    }

    // Public methods for MainActivity to call directly
    fun setOverlayVisible(visible: Boolean): Boolean {
        return try {
            configManager.overlayVisible = visible

            mainHandler.post {
                if (visible) {
                    overlayManager.showOverlay()
                    // Trigger immediate refresh when showing overlay
                    refreshVisibleElements()
                } else {
                    overlayManager.hideOverlay()
                }
            }

            Log.d(TAG, "Overlay visibility set to: $visible")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error setting overlay visibility: ${e.message}", e)
            false
        }
    }

    fun isOverlayVisible(): Boolean = configManager.overlayVisible

    fun setOverlayOffset(offset: Int): Boolean {
        return try {
            configManager.overlayOffset = offset

            mainHandler.post {
                overlayManager.setPositionOffsetY(offset)
            }

            Log.d(TAG, "Overlay offset set to: $offset")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error setting overlay offset: ${e.message}", e)
            false
        }
    }

    fun getOverlayOffset(): Int = configManager.overlayOffset

    fun getCurrentAppliedOffset(): Int = overlayManager.getPositionOffsetY()

    fun getScreenBounds(): Rect = refreshScreenBounds()

    private fun refreshScreenBounds(): Rect {
        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            updateScreenBounds(screenBounds, bounds.width(), bounds.height())
        } else {
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            updateScreenBounds(screenBounds, metrics.widthPixels, metrics.heightPixels)
        }
        return Rect(screenBounds)
    }

    fun getActionDispatcher(): ActionDispatcher = actionDispatcher

    fun launchKeepAliveRecoveryActivity(
        reason: String,
        recoveryToken: Long,
    ): Boolean {
        return try {
            val intent =
                Intent(this, KeepAliveRecoveryActivity::class.java).apply {
                    flags =
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                                Intent.FLAG_ACTIVITY_NO_ANIMATION or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(KeepAliveRecoveryActivity.EXTRA_REASON, reason)
                    putExtra(KeepAliveRecoveryActivity.EXTRA_RECOVERY_TOKEN, recoveryToken)
                }
            startActivity(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch keep-alive recovery activity", e)
            false
        }
    }

    fun setAutoOffsetEnabled(enabled: Boolean): Boolean {
        return try {
            if (!enabled) {
                // When disabling auto-offset, save the current applied offset
                // as the manual offset so it persists across restarts
                configManager.overlayOffset = overlayManager.getPositionOffsetY()
                // Reset the calculated flag so it will recalculate if re-enabled
                configManager.autoOffsetCalculated = false
            } else {
                // When enabling, reset the calculated flag to trigger recalculation
                configManager.autoOffsetCalculated = false
            }

            configManager.autoOffsetEnabled = enabled

            // Only recalculate when enabling auto-offset
            if (enabled) {
                mainHandler.post {
                    val autoOffset = overlayManager.calculateAutoOffset()
                    // Save the calculated auto offset back to ConfigManager
                    // so MainActivity can read the correct value
                    configManager.overlayOffset = autoOffset
                    // Mark that auto offset has been calculated
                    configManager.autoOffsetCalculated = true
                    overlayManager.setPositionOffsetY(autoOffset)
                    Log.d(TAG, "Auto offset recalculated: $autoOffset")
                }
            }

            true
        } catch (e: Exception) {
            Log.e(TAG, "Error setting auto offset: ${e.message}", e)
            false
        }
    }

    fun isAutoOffsetEnabled(): Boolean = configManager.autoOffsetEnabled

    fun getVisibleElements(): MutableList<ElementNode> {
        return getVisibleElementsInternal()
    }

    private fun getVisibleElementsInternal(): MutableList<ElementNode> {
        val elements = mutableListOf<ElementNode>()
        val indexCounter = IndexCounter(1)
        val screenBoundsSnapshot = refreshScreenBounds()

        val rootCandidates = AccessibilityRootResolver.resolve(this)
        if (rootCandidates.isEmpty()) {
            synchronized(visibleElements) {
                if (shouldReuseVisibleElementsSnapshot(
                        cachedElementCount = visibleElements.size,
                        snapshotTimeMs = visibleElementsSnapshotTimeMs,
                        nowMs = SystemClock.elapsedRealtime(),
                        snapshotPackageName = visibleElementsSnapshotPackageName,
                        currentPackageName = currentPackageName,
                        snapshotActivityName = visibleElementsSnapshotActivityName,
                        currentActivityName = currentActivityName,
                        snapshotScreenWidth = visibleElementsSnapshotScreenWidth,
                        currentScreenWidth = screenBoundsSnapshot.width(),
                        snapshotScreenHeight = visibleElementsSnapshotScreenHeight,
                        currentScreenHeight = screenBoundsSnapshot.height(),
                    )
                ) {
                    return visibleElements.toMutableList()
                }

                clearVisibleElementSnapshot()
                return mutableListOf()
            }
        }

        try {
            for (candidate in rootCandidates) {
                collectVisibleElements(
                    candidate.root,
                    candidate.layer,
                    null,
                    elements,
                    indexCounter,
                    screenBoundsSnapshot,
                )
            }
        } finally {
            recycleAccessibilityRoots(rootCandidates.map { candidate -> candidate.root })
        }

        synchronized(visibleElements) {
            clearVisibleElementSnapshot()
            visibleElements.addAll(elements)
            visibleElementsSnapshotTimeMs = SystemClock.elapsedRealtime()
            visibleElementsSnapshotPackageName = currentPackageName
            visibleElementsSnapshotActivityName = currentActivityName
            visibleElementsSnapshotScreenWidth = screenBoundsSnapshot.width()
            visibleElementsSnapshotScreenHeight = screenBoundsSnapshot.height()
        }

        return elements
    }

    private fun collectVisibleElements(
        node: AccessibilityNodeInfo,
        windowLayer: Int,
        parent: ElementNode?,
        rootElements: MutableList<ElementNode>,
        indexCounter: IndexCounter,
        screenBoundsSnapshot: Rect,
        depth: Int = 0,
        activeNodePath: MutableSet<AccessibilityNodeInfo> = mutableSetOf()
    ) {
        try {

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val nodeKey = AccessibilityTraversalGuard.createTraversalKey(node, rect)

            if (AccessibilityTraversalGuard.isTooDeep(depth)) {
                Log.w(
                    TAG,
                    "Skipping accessibility subtree deeper than " +
                        "${AccessibilityTraversalGuard.MAX_ACCESSIBILITY_TREE_DEPTH} levels: $nodeKey",
                )
                return
            }

            if (!AccessibilityTraversalGuard.enterActivePath(node, activeNodePath)) {
                Log.w(TAG, "Skipping cyclic accessibility node: $nodeKey")
                return
            }

            try {
                val isInScreen = Rect.intersects(rect, screenBoundsSnapshot)
                val hasSize = rect.width() > MIN_ELEMENT_SIZE && rect.height() > MIN_ELEMENT_SIZE

                var currentElement: ElementNode? = null

                if (isInScreen && hasSize) {
                    val text = node.text?.toString() ?: ""
                    val contentDesc = node.contentDescription?.toString() ?: ""
                    val className = node.className?.toString() ?: ""
                    val viewId = node.viewIdResourceName ?: ""

                    val displayText = when {
                        text.isNotEmpty() -> text
                        contentDesc.isNotEmpty() -> contentDesc
                        viewId.isNotEmpty() -> viewId.substringAfterLast('/')
                        else -> className.substringAfterLast('.')
                    }

                    val id = ElementNode.createId(rect, className.substringAfterLast('.'), displayText)

                    val nodeCopy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        AccessibilityNodeInfo(node)
                    } else {
                        @Suppress("DEPRECATION")
                        AccessibilityNodeInfo.obtain(node)
                    }
                    currentElement = ElementNode(
                        nodeCopy,
                        Rect(rect),
                        displayText,
                        className.substringAfterLast('.'),
                        windowLayer,
                        System.currentTimeMillis(),
                        id
                    )

                    // Assign unique index
                    currentElement.overlayIndex = indexCounter.getNext()

                    if (parent != null) {
                        parent.addChild(currentElement)
                    } else {
                        rootElements.add(currentElement)
                    }
                }

                // Recursively process children
                val childParent = currentElement ?: parent
                val childCount = try {
                    node.childCount
                } catch (e: RuntimeException) {
                    Log.e(TAG, "Unable to read child count for accessibility node $nodeKey: ${e.message}", e)
                    0
                }
                for (i in 0 until childCount) {
                    val childNode = try {
                        node.getChild(i)
                    } catch (e: RuntimeException) {
                        Log.e(
                            TAG,
                            "Unable to read child accessibility node index=$i parent=$nodeKey: ${e.message}",
                            e,
                        )
                        null
                    } ?: continue

                    if (childNode === node) {
                        Log.w(TAG, "Skipping child accessibility node that references its parent: $nodeKey")
                        continue
                    }

                    if (AccessibilityTraversalGuard.isActiveNodeReference(childNode, activeNodePath)) {
                        Log.w(TAG, "Skipping child accessibility node that references an active ancestor: $nodeKey")
                        continue
                    }

                    try {
                        collectVisibleElements(
                            childNode,
                            windowLayer,
                            childParent,
                            rootElements,
                            indexCounter,
                            screenBoundsSnapshot,
                            depth + 1,
                            activeNodePath
                        )
                    } finally {
                        childNode.recycle()
                    }
                }
            } finally {
                AccessibilityTraversalGuard.leaveActivePath(node, activeNodePath)
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error in collectVisibleElements: ${e.message}", e)
        }
    }

    fun getPhoneState(): PhoneState {
        val focusedNode = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFocus(
            AccessibilityNodeInfo.FOCUS_ACCESSIBILITY
        )
        val isEditable = focusedNode?.isEditable ?: false
        val keyboardVisible = detectKeyboardVisibility()
        val currentPackage = rootInActiveWindow?.packageName?.toString()
        val appName = getAppName(currentPackage)

        return PhoneState(
            focusedNode,
            keyboardVisible,
            currentPackage,
            appName,
            isEditable,
            currentActivityName,
        )
    }

    private fun detectKeyboardVisibility(): Boolean {
        try {
            val windows = windows
            if (windows != null) {
                val hasInputMethodWindow =
                    windows.any { window -> window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                windows.forEach { it.recycle() }
                return hasInputMethodWindow
            } else {
                return false
            }
        } catch (e: Exception) {
            return false
        }
    }

    private fun getAppName(packageName: String?): String? {
        return try {
            if (packageName == null) return null

            val packageManager = packageManager
            val applicationInfo = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(applicationInfo).toString()
        } catch (e: Exception) {
            Log.e(TAG, "Error getting app name for package $packageName: ${e.message}")
            null
        }
    }

    // Helper class to maintain global index counter
    private class IndexCounter(private var current: Int = 1) {
        fun getNext(): Int = current++
    }

    fun getDeviceContext(): org.json.JSONObject {
        val bounds = refreshScreenBounds()
        return org.json.JSONObject().apply {
            // Screen dimensions
            put("screen_bounds", org.json.JSONObject().apply {
                put("width", bounds.width())
                put("height", bounds.height())
            })

            // Filtering parameters
            put("filtering_params", org.json.JSONObject().apply {
                put("min_element_size", MIN_ELEMENT_SIZE)
                put("overlay_offset", getOverlayOffset())
            })

            // Display metrics
            val metrics = resources.displayMetrics
            put("display_metrics", org.json.JSONObject().apply {
                put("density", metrics.density)
                put("densityDpi", metrics.densityDpi)
                put("scaledDensity", metrics.scaledDensity)
                put("widthPixels", metrics.widthPixels)
                put("heightPixels", metrics.heightPixels)
            })
        }
    }

    // Socket server management methods
    private fun startSocketServerIfEnabled() {
        if (configManager.socketServerEnabled) {
            startSocketServer()
        }
    }

    private fun startSocketServer() {
        socketServer?.let { server ->
            if (!server.isRunning()) {
                val port = configManager.socketServerPort
                val success = server.start(port)
                if (success) {
                    Log.i(TAG, "Socket server started on port $port")
                } else {
                    Log.e(TAG, "Failed to start socket server on port $port")
                }
            }
        }
        syncLocalServerForeground()
    }

    private fun stopSocketServer() {
        socketServer?.let { server ->
            if (server.isRunning()) {
                server.stop()
                Log.i(TAG, "Socket server stopped")
            }
        }
        syncLocalServerForeground()
    }

    private val localServerForegroundSync = Runnable {
        val running = socketServer?.isRunning() == true || websocketServer != null
        LocalServerForegroundService.sync(applicationContext, running)
    }

    // Servers change on binder and main threads; apply the latest state on main.
    private fun syncLocalServerForeground() {
        mainHandler.removeCallbacks(localServerForegroundSync)
        mainHandler.post(localServerForegroundSync)
    }

    fun inputText(text: String, clear: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false

        // Strategy 1: Find focused input directly
        var targetNode = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

        // Strategy 2: If no focus, try to find editable node in the tree
        if (targetNode == null) {
            // Simple DFS search for first editable node
            // Use a helper function
            targetNode = findEditableNode(root)
        }

        if (targetNode == null) return false

        try {
            // Logic to support both Replace (clear=true) and Append (clear=false).

            // Delegate logic to pure function for testability
            val currentText = targetNode.text?.toString()
            val hintText = targetNode.hintText?.toString()
            val effectiveCurrent =
                if (!hintText.isNullOrEmpty() && currentText == hintText) ""
                else currentText.orEmpty()
            val currentLength = effectiveCurrent.length
            val rawStart = targetNode.textSelectionStart
            val rawEnd = targetNode.textSelectionEnd
            val selectionStart =
                if (rawStart >= 0) rawStart.coerceIn(0, currentLength) else currentLength
            val selectionEnd =
                if (rawEnd >= 0) rawEnd.coerceIn(0, currentLength) else selectionStart
            val replaceStart = minOf(selectionStart, selectionEnd)

            val finalText = calculateInputText(
                currentText = currentText,
                hintText = hintText,
                newText = text,
                clear = clear,
                selectionStart = selectionStart,
                selectionEnd = selectionEnd,
            )

            val desiredSelection =
                if (clear) {
                    finalText.length
                } else {
                    (replaceStart + text.length).coerceIn(0, finalText.length)
                }

            // Note: ACTION_SET_TEXT always replaces existing content with the argument.
            // So for clear=true, we just set 'text'.
            // For clear=false, we set 'oldText + text'.

            val arguments = android.os.Bundle()
            arguments.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                finalText
            )
            val setTextSuccess =
                targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
            if (!setTextSuccess) return false

            setSelectionOnFocusedInput(targetNode, desiredSelection)
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error setting text via accessibility: ${e.message}")
            return false
        } finally {
            // Don't recycle targetNode if it's root (unlikely for focus) but standard practice
            // findFocus returns a node that MUST be recycled.
            // rootInActiveWindow returns a node that MUST be recycled. 
            // We should handle recycling carefully.
            try {
                if (targetNode != root) targetNode.recycle()
                root.recycle()
            } catch (e: Exception) {
            }
        }
    }

    fun deleteText(count: Int, forward: Boolean = false): Boolean {
        val root = rootInActiveWindow ?: return false

        var targetNode = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (targetNode == null) {
            targetNode = findEditableNode(root)
        }

        if (targetNode == null) return false

        try {
            val currentText = targetNode.text?.toString() ?: return false
            val hintText = targetNode.hintText?.toString()
            val currentLength = currentText.length
            val rawStart = targetNode.textSelectionStart
            val rawEnd = targetNode.textSelectionEnd
            val selectionStart =
                if (rawStart >= 0) rawStart.coerceIn(0, currentLength) else currentLength
            val selectionEnd =
                if (rawEnd >= 0) rawEnd.coerceIn(0, currentLength) else selectionStart
            val replaceStart = minOf(selectionStart, selectionEnd)
            val replaceEnd = maxOf(selectionStart, selectionEnd)

            val newText = calculateDeleteText(
                currentText = currentText,
                hintText = hintText,
                count = count,
                forward = forward,
                selectionStart = selectionStart,
                selectionEnd = selectionEnd,
            ) ?: return false

            val desiredSelection =
                if (replaceStart != replaceEnd) {
                    replaceStart
                } else if (forward) {
                    replaceStart
                } else {
                    maxOf(0, replaceStart - count)
                }.coerceIn(0, newText.length)

            // Avoid unnecessary churn if the delete request is effectively a noop.
            if (newText == currentText) {
                setSelectionOnFocusedInput(targetNode, desiredSelection)
                return true
            }

            val arguments = android.os.Bundle()
            arguments.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                newText
            )
            val setTextSuccess =
                targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
            if (!setTextSuccess) return false

            setSelectionOnFocusedInput(targetNode, desiredSelection)
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting text via accessibility: ${e.message}")
            return false
        } finally {
            try {
                if (targetNode != root) targetNode.recycle()
                root.recycle()
            } catch (e: Exception) {
            }
        }
    }

    private fun findEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditableNode(child)
            if (found != null) {
                if (found != child) child.recycle() // Recycle intermediate if not the one
                return found
            }
            child.recycle()
        }
        return null
    }

    private fun setSelectionOnFocusedInput(
        targetNode: AccessibilityNodeInfo,
        selection: Int
    ): Boolean {
        val args = android.os.Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, selection)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, selection)
        }

        if (targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)) {
            return true
        }

        val focusedNode = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return try {
            focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
        } finally {
            try {
                if (focusedNode != targetNode) focusedNode.recycle()
            } catch (_: Exception) {
            }
        }
    }

    fun getSocketServerStatus(): String {
        return socketServer?.let { server ->
            if (server.isRunning()) {
                "Running on port ${server.getPort()}"
            } else {
                "Stopped"
            }
        } ?: "Not initialized"
    }

    fun getAdbForwardCommand(): String {
        val port = configManager.socketServerPort
        return "adb forward tcp:$port tcp:$port"
    }

    // WebSocket Management
    private fun startWebSocketServerIfEnabled() {
        if (configManager.websocketEnabled) {
            startWebSocketServer()
        }
    }

    private fun startWebSocketServer() {
        try {
            if (websocketServer == null) {
                val port = configManager.websocketPort
                websocketServer = PortalWebSocketServer(
                    port,
                    actionDispatcher,
                    configManager,
                ) {
                    showWebSocketServerStartedToastIfEnoughTimeIsPassed(port)
                    showLocalWebSocketConnectionNotificationIfEligible()
                }
                websocketServer?.start()
                Log.i(TAG, "WebSocket server started on port $port")
            }
        } catch (e: Exception) {
            hideLocalWebSocketConnectionNotification()
            Log.e(TAG, "Failed to start WebSocket server", e)
        }
        syncLocalServerForeground()
    }

    private fun showWebSocketServerStartedToastIfEnoughTimeIsPassed(port: Int) {
        val now = SystemClock.elapsedRealtime()
        if (lastWebSocketServerToastAtMs == 0L ||
            now - lastWebSocketServerToastAtMs >= TOAST_DEBOUNCE_MS
        ) {
            lastWebSocketServerToastAtMs = now
            mainHandler.post {
                Toast.makeText(
                    this@MobilerunAccessibilityService,
                    getString(R.string.websocket_server_started, port),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    // A cold prompt can send its last event before its buttons are visible, so re-check for a while.
    private fun autoAcceptRecordAudio() {
        mainHandler.removeCallbacks(recordAudioRecheck)
        if (!configManager.screenShareAutoAcceptEnabled || !AutoAcceptGate.isRecordAudioArmed()) return
        val rootNode = rootInActiveWindow ?: return
        val result = try {
            RecordAudioAutoAccept.tryAutoAccept(rootNode, portalAppLabel)
        } finally {
            rootNode.recycle()
        }
        if (result == RecordAudioAutoAccept.AutoAcceptResult.NotReady &&
            recordAudioRechecks++ < MAX_RECORD_AUDIO_RECHECKS
        ) {
            mainHandler.postDelayed(recordAudioRecheck, RECORD_AUDIO_RECHECK_MS)
        }
    }

    private fun showAutoAcceptFailedToastIfEnoughTimeIsPassed() {
        val now = SystemClock.elapsedRealtime()
        if (lastAutoAcceptFailureToastAtMs == 0L ||
            now - lastAutoAcceptFailureToastAtMs >= AUTO_ACCEPT_FAILURE_TOAST_DEBOUNCE_MS
        ) {
            lastAutoAcceptFailureToastAtMs = now
            mainHandler.post {
                Toast.makeText(
                    this@MobilerunAccessibilityService,
                    getString(R.string.media_projection_auto_accept_failed),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun stopWebSocketServer() {
        try {
            websocketServer?.stopSafely()
            websocketServer = null
            Log.i(TAG, "WebSocket server stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping WebSocket server", e)
        } finally {
            hideLocalWebSocketConnectionNotification()
            syncLocalServerForeground()
        }
    }

    fun showLocalWebSocketConnectionNotificationIfEligible() {
        if (!shouldShowLocalWebSocketConnectionNotification()) {
            hideLocalWebSocketConnectionNotification()
            return
        }

        try {
            createLocalWebSocketNotificationChannel()
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(LOCAL_WS_NOTIFICATION_ID, createLocalWebSocketNotification())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show local WS connection notification", e)
        }
    }

    fun hideLocalWebSocketConnectionNotification() {
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.cancel(LOCAL_WS_NOTIFICATION_ID)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to hide local WS connection notification", e)
        }
    }

    private fun shouldShowLocalWebSocketConnectionNotification(): Boolean {
        if (!configManager.websocketEnabled) return false
        if (websocketServer == null) return false
        if (ReverseConnectionService.getInstance() != null) return false
        return true
    }

    private fun createLocalWebSocketNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            LOCAL_WS_NOTIFICATION_CHANNEL_ID,
            "Local Connection",
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    private fun createLocalWebSocketNotification(): Notification {
        val intent = Intent(this, com.mobilerun.portal.ui.MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            2,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val disableIntent = Intent(this, LocalWsNotificationActionReceiver::class.java).apply {
            action = ACTION_DISABLE_LOCAL_WS_SERVER
        }
        val disablePendingIntent = PendingIntent.getBroadcast(
            this,
            3,
            disableIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, LOCAL_WS_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.local_connection_service_title))
            .setContentText(getString(R.string.local_connection_service_text))
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(pendingIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.disable_ws_server_action),
                disablePendingIntent,
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    // ConfigManager.ConfigChangeListener implementation
    override fun onOverlayVisibilityChanged(visible: Boolean) {
        try {
            mainHandler.post {
                if (visible) {
                    overlayManager.showOverlay()
                    refreshVisibleElements()
                } else {
                    overlayManager.hideOverlay()
                }
            }
            Log.d(TAG, "Overlay visibility changed to: $visible")
        } catch (e: Exception) {
            Log.e(TAG, "Error applying overlay visibility change: ${e.message}", e)
        }
    }

    override fun onOverlayOffsetChanged(offset: Int) {
        // Already handled in setOverlayOffset method
    }

    override fun onSocketServerEnabledChanged(enabled: Boolean) {
        if (enabled) {
            startSocketServer()
        } else {
            stopSocketServer()
        }
    }

    override fun onSocketServerPortChanged(port: Int) {
        // Restart server with new port if enabled
        socketServer?.let { server ->
            val wasRunning = server.isRunning()
            if (wasRunning) {
                server.stop()
            }

            // Start server on new port if it was running or if socket server is enabled
            if (wasRunning || configManager.socketServerEnabled) {
                val success = server.start(port)
                if (success) {
                    Log.i(TAG, "Socket server started on new port $port")
                } else {
                    Log.e(TAG, "Failed to start socket server on new port $port")
                }
            }
        }
        syncLocalServerForeground()
    }

    override fun onWebSocketEnabledChanged(enabled: Boolean) {
        if (enabled) {
            startWebSocketServer()
        } else {
            stopWebSocketServer()
        }
    }

    override fun onWebSocketPortChanged(port: Int) {
        stopWebSocketServer()
        if (configManager.websocketEnabled) {
            startWebSocketServer()
        }
    }

    fun updateSocketServerPort(port: Int): Boolean {
        if (port !in 1..65535) {
            Log.e(TAG, "Invalid port: $port")
            return false
        }

        val server = socketServer ?: return false

        // If port hasn't changed, just return true
        if (server.getPort() == port && server.isRunning()) {
            return true
        }

        val oldPort = server.getPort()
        val wasRunning = server.isRunning()

        // Stop current server
        if (wasRunning) server.stop()


        // Try to start on new port
        val success = server.start(port)

        if (success) {
            // Update config without triggering listener notification loop
            // We use the property setter which persists but doesn't notify listeners
            configManager.socketServerPort = port
            Log.i(TAG, "Successfully updated socket server port to $port")
        } else {
            Log.e(TAG, "Failed to bind to new port $port, reverting to $oldPort")
            // Revert to old port if it was running
            if (wasRunning) {
                server.start(oldPort)
            }
        }
        syncLocalServerForeground()
        return success
    }

    // Screenshot functionality
    //
    // Dispatch by API level:
    //   API 30+: AccessibilityService.takeScreenshot() (fast path)
    //   API 26-29: MediaProjectionScreenshotter — which in turn delegates to
    //     WebRtcManager.captureStreamFrame() if a stream is already active
    //     (a second MediaProjection cannot run concurrently with the streamer's).
    fun takeScreenshotBase64(hideOverlay: Boolean = true): CompletableFuture<String> {
        val future = CompletableFuture<String>()

        // Temporarily hide overlay if requested
        val wasOverlayDrawingEnabled = if (hideOverlay) {
            val enabled = overlayManager.isDrawingEnabled()
            overlayManager.setDrawingEnabled(false)
            enabled
        } else {
            true
        }

        try {
            if (hideOverlay) {
                // Small delay to ensure overlay is hidden before screenshot
                mainHandler.postDelayed({
                    performScreenshotCapture(future, wasOverlayDrawingEnabled, hideOverlay)
                }, 100)
            } else {
                performScreenshotCapture(future, wasOverlayDrawingEnabled, hideOverlay)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error taking screenshot", e)
            future.complete("error: Failed to take screenshot: ${e.message}")

            // Restore overlay drawing state in case of exception
            if (hideOverlay) {
                overlayManager.setDrawingEnabled(wasOverlayDrawingEnabled)
            }
        }

        return future
    }

    private fun performScreenshotCapture(
        future: CompletableFuture<String>,
        wasOverlayDrawingEnabled: Boolean,
        hideOverlay: Boolean,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            performAccessibilityScreenshot(future, wasOverlayDrawingEnabled, hideOverlay)
        } else {
            performMediaProjectionScreenshot(future, wasOverlayDrawingEnabled, hideOverlay)
        }
    }

    private fun performMediaProjectionScreenshot(
        future: CompletableFuture<String>,
        wasOverlayDrawingEnabled: Boolean,
        hideOverlay: Boolean,
    ) {
        try {
            val fallback = MediaProjectionScreenshotter.getInstance(this).capture()
            fallback.whenComplete { result, error ->
                try {
                    val value = when {
                        error != null -> "error: ${error.message}"
                        result != null -> result
                        else -> "error: empty_result"
                    }
                    future.complete(value)
                } finally {
                    if (hideOverlay) {
                        overlayManager.setDrawingEnabled(wasOverlayDrawingEnabled)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error starting MediaProjection screenshot", e)
            future.complete("error: Failed to take screenshot: ${e.message}")
            if (hideOverlay) {
                overlayManager.setDrawingEnabled(wasOverlayDrawingEnabled)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun performAccessibilityScreenshot(
        future: CompletableFuture<String>,
        wasOverlayDrawingEnabled: Boolean,
        hideOverlay: Boolean,
    ) {
        try {
            AccessibilityScreenshotApi30.takeScreenshot(
                service = this,
                tag = TAG,
                onSuccess = { base64 ->
                    try {
                        future.complete(base64)
                    } finally {
                        if (hideOverlay) {
                            overlayManager.setDrawingEnabled(wasOverlayDrawingEnabled)
                        }
                    }
                },
                onFailure = { message ->
                    try {
                        future.complete("error: $message")
                    } finally {
                        if (hideOverlay) {
                            overlayManager.setDrawingEnabled(wasOverlayDrawingEnabled)
                        }
                    }
                },
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error taking screenshot", e)
            future.complete("error: Failed to take screenshot: ${e.message}")

            // Restore overlay drawing state in case of exception
            if (hideOverlay) {
                overlayManager.setDrawingEnabled(wasOverlayDrawingEnabled)
            }
        }
    }

    override fun onInterrupt() {
        Log.d(TAG, "Accessibility service interrupted")
        stopPeriodicUpdates()
        stopSocketServer()
        stopWebSocketServer()
        hideLocalWebSocketConnectionNotification()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        // The framework unbinds when the service is disabled/torn down. Drop the
        // singleton so getInstance() can't hand callers a service whose a11y
        // connection is gone, and release the read-gate thread. (Do NOT do this
        // in onInterrupt — interrupt is not an unbind.)
        Log.d(TAG, "Accessibility service unbound")
        endSkydiveSession()
        if (instance === this) {
            instance = null
            connectedState.value = false
        }
        apiHandler?.close()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        endSkydiveSession()
        mainHandler.removeCallbacks(recordAudioRecheck)
        stopPeriodicUpdates()
        stopSocketServer()
        stopWebSocketServer()
        hideLocalWebSocketConnectionNotification()

        clearVisibleElementSnapshot()
        configManager.removeListener(this)
        apiHandler?.close()
        if (instance === this) {
            instance = null
            connectedState.value = false
        }
        Log.d(TAG, "Accessibility service destroyed")
    }

    private fun addElementAndChildrenToOverlay(element: ElementNode, depth: Int) {
        addElementAndChildrenToOverlay(element, depth, identityElementSet())
    }

    private fun addElementAndChildrenToOverlay(
        element: ElementNode,
        depth: Int,
        visited: MutableSet<ElementNode>
    ) {
        if (!visited.add(element)) {
            Log.w(TAG, "Skipping cyclic overlay element: ${element.redactedLogIdentifier()}")
            return
        }

        try {
            overlayManager.addElement(
                text = element.text,
                rect = element.rect,
                type = element.className,
                index = element.overlayIndex
            )

            for (child in element.children) {
                addElementAndChildrenToOverlay(child, depth + 1, visited)
            }
        } finally {
            visited.remove(element)
        }
    }

    private fun identityElementSet(): MutableSet<ElementNode> {
        return Collections.newSetFromMap(IdentityHashMap())
    }
}
