package com.mobilerun.portal.skydive

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import org.json.JSONObject

/** Commits one edit to the focused editor. Never uses the clipboard or retries an uncertain edit. */
internal object SkydiveEditor {
    fun sensitive(type: Int) = when (type and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION)) {
        0x81, 0x91, 0xe1, 0x12 -> true // password, visible password, web password, numeric password
        else -> false
    }

    // Tab may advance the form, but never activates Send, Go or Done.
    fun navigation(key: String, options: Int): Int? {
        val action = options and EditorInfo.IME_MASK_ACTION
        return when (key.lowercase()) {
            "tab" -> EditorInfo.IME_ACTION_NEXT.takeIf {
                action == it || options and EditorInfo.IME_FLAG_NAVIGATE_NEXT != 0
            }
            "enter", "return" -> action.takeIf {
                options and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0 &&
                    (it == EditorInfo.IME_ACTION_NEXT || it == EditorInfo.IME_ACTION_PREVIOUS)
            }
            else -> null
        }
    }

    // Some apps (X, older Compose) report a focused text field as not editable.
    fun editable(node: AccessibilityNodeInfo) = node.isEditable || node.className == "android.widget.EditText" ||
        node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }

    private fun reject(reason: String): Boolean {
        Log.i("SkydiveEditor", "Edit rejected: $reason")
        return false
    }

    private class Ime(val info: EditorInfo?, val connection: Connection?, val started: Boolean)

    private fun ime(ax: AccessibilityService): Ime? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val method = ax.inputMethod ?: return null
        val info = method.currentInputEditorInfo
        val started = method.currentInputStarted
        val connection = method.currentInputConnection
        return Ime(info, connection?.let { AccessibilityConnection(it) }, started)
    }

    // A keyboard-only editor can accept text and explicit field navigation, but cannot verify a selection.
    private fun keyboardOnly(ax: AccessibilityService, params: JSONObject, text: String?): Boolean {
        if (params.optBoolean("require_selection")) return reject("selection without a view tree")
        val ime = ime(ax) ?: return reject("no input method")
        val connection = ime.connection ?: return reject("no input connection")
        if (text != null) connection.commitText(text, 1)
        else {
            val info = ime.info ?: return false
            val action = navigation(params.getString("key"), info.imeOptions) ?: return false
            connection.performEditorAction(action)
        }
        return true
    }

    private fun usable(node: AccessibilityNodeInfo) = node.isEnabled && node.isFocused && editable(node)

    private fun focusedField(ax: AccessibilityService, window: Int): AccessibilityNodeInfo? {
        val focus = ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focus != null && focus.refresh() && focus.windowId == window && usable(focus)) return focus
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.add(ax.windows.firstOrNull { it.id == window }?.root ?: return null)
        var remaining = 600
        while (pending.isNotEmpty() && remaining-- > 0) {
            val node = pending.removeFirst()
            if (usable(node)) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let(pending::add)
        }
        return null
    }

    fun apply(ax: AccessibilityService, target: SkydiveTarget.Target, params: JSONObject, text: String?): Boolean {
        if (text != null && (text.isEmpty() || text.length > 8192)) return false
        if (target.input != null) return keyboardOnly(ax, params, text)
        // Some apps (X) report input focus on a wrapper view while the keyboard types into a field below it.
        val node = focusedField(ax, target.id) ?: run {
            val bound = SkydiveTarget.binding
            if (bound == null || bound.window != target.id) return reject("no focused field")
            val info = ime(ax)?.takeIf { it.started }?.info ?: return reject("no focused field")
            if (!bound.matches(target.id, info.packageName, info.inputType)) return reject("editor not bound")
            return keyboardOnly(ax, params, text)
        }
        if (node.isPassword || sensitive(node.inputType)) return reject("sensitive field")
        val ime = ime(ax)
        val info = ime?.info
        if (info != null && info.packageName != node.packageName?.toString()) return reject("editor belongs to another app")
        if (info != null && sensitive(info.inputType)) return reject("sensitive editor")
        val connection = if (info != null && ime.started) ime.connection else null
        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val start = minOf(node.textSelectionStart, node.textSelectionEnd)
        val end = maxOf(node.textSelectionStart, node.textSelectionEnd)
        if (params.optBoolean("require_selection")) {
            if (params.optBoolean("after_delete")) {
                if (existing.isNotEmpty()) return false
            } else if (existing.isEmpty() || start != 0 || end != existing.length) return false
        }
        if (text != null) {
            if (connection != null) {
                connection.commitText(text, 1)
                return true
            }
            // Editors without an input connection can still take ACTION_SET_TEXT. Never replace unknown content.
            if (start < 0 || end > existing.length || (node.text == null && end != 0)) return reject("unknown selection")
            val result = existing.replaceRange(start, end, text)
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, result)
            })
            if (ok && end < existing.length) node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start + text.length)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, start + text.length)
            })
            return ok || reject("set text refused")
        }
        val chord = params.getString("key")
        if (chord == "ctrl+a") {
            if (existing.isEmpty()) return false
            if (connection != null) {
                connection.selectAll()
                return true
            }
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existing.length)
            })
        }
        if (connection == null || info == null) return false
        if (chord.equals("tab", ignoreCase = true)) {
            val action = navigation(chord, info.imeOptions) ?: return false
            connection.performEditorAction(action)
            return true
        }
        val code = keyCode(chord) ?: run {
            if (!chord.matches(Regex("[a-zA-Z0-9]"))) return false
            connection.commitText(chord, 1)
            return true
        }
        if (code == KeyEvent.KEYCODE_ENTER) {
            val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
            if (action in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_PREVIOUS) {
                connection.performEditorAction(action)
                return true
            }
        }
        val meta = (if ("ctrl+" in chord) KeyEvent.META_CTRL_ON else 0) or
            (if ("shift+" in chord) KeyEvent.META_SHIFT_ON else 0)
        val now = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            connection.sendKeyEvent(KeyEvent(now, now, action, code, 0, meta))
        }
        return true
    }

    fun keyCode(chord: String): Int? = when (chord.substringAfterLast('+').lowercase()) {
        "backspace" -> KeyEvent.KEYCODE_DEL
        "delete" -> KeyEvent.KEYCODE_FORWARD_DEL
        "left" -> KeyEvent.KEYCODE_DPAD_LEFT
        "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
        "up" -> KeyEvent.KEYCODE_DPAD_UP
        "down" -> KeyEvent.KEYCODE_DPAD_DOWN
        "home" -> KeyEvent.KEYCODE_MOVE_HOME
        "end" -> KeyEvent.KEYCODE_MOVE_END
        "enter", "return" -> KeyEvent.KEYCODE_ENTER
        else -> null
    }

    interface Connection {
        fun commitText(text: CharSequence, position: Int)
        fun performEditorAction(action: Int)
        fun sendKeyEvent(event: KeyEvent)
        fun selectAll()
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private class AccessibilityConnection(private val inner: android.accessibilityservice.InputMethod.AccessibilityInputConnection) :
        Connection {
        override fun commitText(text: CharSequence, position: Int) = inner.commitText(text, position, null)
        override fun performEditorAction(action: Int) = inner.performEditorAction(action)
        override fun sendKeyEvent(event: KeyEvent) = inner.sendKeyEvent(event)
        override fun selectAll() = inner.performContextMenuAction(android.R.id.selectAll)
    }
}

