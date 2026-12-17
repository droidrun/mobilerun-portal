package com.mobilerun.portal.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.app.KeyguardManager
import android.os.Build
import android.os.PowerManager
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi

/** The window Skydive may act on, resolved through Portal's accessibility service. Main thread only. */
internal object SkydiveTarget {
    data class Target(
        val id: Int,
        val app: String,
        val keyboard: Int?,
        val editor: AccessibilityNodeInfo?,
        val input: Binding? = null,
    )

    // Some editors offer an input connection without exposing a view tree.
    class Binding(val window: Int, val app: String) {
        fun matches(id: Int, pkg: String?, type: Int) =
            window == id && app.isNotBlank() && app == pkg &&
                type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT && !SkydiveEditor.sensitive(type)
    }

    var binding: Binding? = null

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun inputMethod(ax: AccessibilityService): InputMethod = object : InputMethod(ax) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            val session = SkydiveService.active ?: return
            val window = ax.windows.firstOrNull { it.isFocused }
            binding = if (window != null && window.isActive && attribute.packageName != null)
                Binding(window.id, attribute.packageName) else null
            session.observe()
        }

        override fun onFinishInput() {
            super.onFinishInput()
            binding = null
            SkydiveService.active?.observe()
        }
    }

    fun resolve(ax: AccessibilityService): Target? {
        if (ax.getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(PowerManager::class.java)!!.isInteractive) return null
        val all = ax.windows
        val focused = all.firstOrNull { it.isFocused } ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && focused.displayId != 0) return null
        if (binding?.window != focused.id) binding = null
        val root = focused.root
        // A system window must identify itself through its tree, never a stale editor binding.
        if (focused.type != AccessibilityWindowInfo.TYPE_APPLICATION && root == null) return null
        val input = if (root == null) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
            val bound = binding ?: return null
            val ime = ax.inputMethod ?: return null
            val info = ime.currentInputEditorInfo ?: return null
            if (!focused.isActive || !ime.currentInputStarted || ime.currentInputConnection == null ||
                !bound.matches(focused.id, info.packageName, info.inputType)) return null
            bound
        } else null
        val pkg = root?.packageName?.toString() ?: input?.app ?: return null
        if (pkg == ax.packageName || !navigationAllowed(focused.type, pkg, root)) return null
        val field = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (field != null && (field.isPassword || SkydiveEditor.sensitive(field.inputType))) return null
        return Target(
            focused.id, pkg, all.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.id,
            field?.takeIf { SkydiveEditor.editable(it) }, input,
        )
    }

    // Match panel contents because System UI also owns confirmation dialogs.
    private val systemPanelIds = listOf(
        "notification_stack_scroller", "qs_panel", "quick_settings_panel", "volume_panel_expand_view_contents",
    )

    private fun AccessibilityNodeInfo.isNavigationPanel(): Boolean {
        if (systemPanelIds.any { findAccessibilityNodeInfosByViewId("com.android.systemui:id/$it").isNotEmpty() }) return true
        // Compose exposes VolumePanel on a virtual node that ID search can miss. Look only near the root.
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.add(this)
        var remaining = 24
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            if (node.viewIdResourceName == "com.android.systemui:id/VolumePanel") return true
            for (i in 0 until minOf(node.childCount, remaining)) {
                remaining--
                node.getChild(i)?.let(pending::addLast)
            }
        }
        return false
    }

    // Permission and install prompts stay with the user.
    fun navigationAllowed(type: Int, pkg: String, root: AccessibilityNodeInfo?): Boolean {
        if (type != AccessibilityWindowInfo.TYPE_APPLICATION && type != AccessibilityWindowInfo.TYPE_SYSTEM) return false
        return when (pkg) {
            "com.android.systemui" -> root?.isNavigationPanel() == true
            "com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.android.packageinstaller", "com.google.android.packageinstaller" -> false
            else -> type == AccessibilityWindowInfo.TYPE_APPLICATION
        }
    }
}
