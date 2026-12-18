package com.mobilerun.portal.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi

/**
 * Types and presses keys in the field that has input focus, without switching the user's keyboard.
 * Prefers the accessibility service's own input connection (Android 13+), then accessibility actions.
 */
internal class Typist(private val service: AccessibilityService) {
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    class Connection(service: AccessibilityService) : InputMethod(service) {
        @Volatile var editor: EditorInfo? = null
            private set

        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            editor = attribute
        }

        override fun onFinishInput() {
            editor = null
        }
    }

    companion object {
        @Volatile var connection: Any? = null

        private const val MAX_NODES = 600
        private val NAVIGATION = setOf("enter", "tab", "left", "right", "up", "down", "home", "end", "page_up", "page_down")

        fun sensitive(inputType: Int): Boolean {
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            return when (inputType and InputType.TYPE_MASK_CLASS) {
                InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
                else -> false
            }
        }
    }

    private class Target(val node: AccessibilityNodeInfo?, val ime: Any?)

    private fun editable(n: AccessibilityNodeInfo) =
        n.isEditable || n.className?.toString()?.endsWith("EditText") == true ||
            n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }

    /** The focused editable field, searched for when the reported input focus is not really an editor. */
    private fun focusedField(): AccessibilityNodeInfo? {
        service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { if (it.isFocused && editable(it)) return it }
        val roots = service.windows.filter { it.isFocused || it.isActive }.mapNotNull { it.root } +
            listOfNotNull(service.rootInActiveWindow)
        for (root in roots) {
            val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            var seen = 0
            while (queue.isNotEmpty() && seen++ < MAX_NODES) {
                val n = queue.removeFirst()
                if (n.isFocused && n.isEnabled && editable(n)) return n
                for (i in 0 until n.childCount) n.getChild(i)?.let(queue::addLast)
            }
        }
        return null
    }

    private fun target(): Target {
        val node = focusedField()
        var ime: Any? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val c = connection as? Connection
            val editor = c?.editor
            val pkg = node?.packageName?.toString() ?: service.rootInActiveWindow?.packageName?.toString()
            if (c != null && c.currentInputStarted && editor != null && (pkg == null || editor.packageName == pkg)) ime = c
        }
        return Target(node, ime)
    }

    private fun isSensitive(t: Target): Boolean {
        if (t.node?.isPassword == true) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (t.ime as? Connection)?.editor?.let { if (sensitive(it.inputType)) return true }
        }
        return false
    }

    fun type(text: String): Outcome {
        val t = target()
        if (t.node == null && t.ime == null) return Outcome.REFUSED
        if (isSensitive(t)) return Outcome.REFUSED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (t.ime as? Connection)?.currentInputConnection?.let {
                it.commitText(text, 1, null)
                return Outcome.DONE
            }
        }
        val node = t.node ?: return Outcome.REFUSED
        return if (replaceSelection(node, text)) Outcome.DONE else Outcome.REFUSED
    }

    private fun currentText(node: AccessibilityNodeInfo): String {
        val text = node.text?.toString().orEmpty()
        return if (node.isShowingHintText) "" else text
    }

    private fun replaceSelection(node: AccessibilityNodeInfo, insert: String, deleteBefore: Boolean = false, deleteAfter: Boolean = false): Boolean {
        val text = currentText(node)
        var start = node.textSelectionStart.takeIf { it in 0..text.length } ?: text.length
        var end = node.textSelectionEnd.takeIf { it in 0..text.length } ?: start
        if (start > end) start = end.also { end = start }
        if (start == end) {
            if (deleteBefore) start = TextEdits.before(text, start)
            if (deleteAfter) end = TextEdits.after(text, end)
        }
        val next = text.substring(0, start) + insert + text.substring(end)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next) }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        val caret = start + insert.length
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, caret)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, caret)
        })
        return true
    }

    fun key(chord: KeyChord): Outcome {
        val k = chord.key
        // System keys first: they need no field.
        when {
            k == "back" || k == "escape" || (k == "left" && chord.alt && !chord.primary && !chord.shift) ||
                (k == "[" && chord.primary) -> return global(AccessibilityService.GLOBAL_ACTION_BACK)
            k == "go_home" -> return global(AccessibilityService.GLOBAL_ACTION_HOME)
            k == "recents" -> return global(AccessibilityService.GLOBAL_ACTION_RECENTS)
            k == "spotlight" || (k == "space" && chord.primary) ->
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) global(AccessibilityService.GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS) else Outcome.INVALID
        }
        val t = target()
        // Password fields: moving around and Enter only, never reading or changing the content.
        if (isSensitive(t) && (chord.primary || k !in NAVIGATION)) return Outcome.REFUSED
        if (chord.primary) return editing(t, chord)
        if (chord.alt && (k == "up" || k == "down")) return Outcome.INVALID
        if (t.node == null && t.ime == null) return Outcome.REFUSED
        chord.typed?.let { return type(it) }
        return when (k) {
            "space" -> type(" ")
            "enter" -> enter(t)
            "tab" -> tab(t, back = chord.shift)
            "backspace" -> if (chord.alt) send(t, KeyEvent.KEYCODE_DEL, KeyEvent.META_CTRL_ON) else delete(t, before = true)
            "forward_delete" -> delete(t, before = false)
            "left", "right", "up", "down" -> {
                val code = mapOf("left" to KeyEvent.KEYCODE_DPAD_LEFT, "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
                    "up" to KeyEvent.KEYCODE_DPAD_UP, "down" to KeyEvent.KEYCODE_DPAD_DOWN).getValue(k)
                send(t, code, (if (chord.shift) KeyEvent.META_SHIFT_ON else 0) or (if (chord.alt) KeyEvent.META_CTRL_ON else 0))
            }
            "home" -> send(t, KeyEvent.KEYCODE_MOVE_HOME, if (chord.shift) KeyEvent.META_SHIFT_ON else 0)
            "end" -> send(t, KeyEvent.KEYCODE_MOVE_END, if (chord.shift) KeyEvent.META_SHIFT_ON else 0)
            "page_up" -> send(t, KeyEvent.KEYCODE_PAGE_UP, 0)
            "page_down" -> send(t, KeyEvent.KEYCODE_PAGE_DOWN, 0)
            else -> Outcome.REFUSED
        }
    }

    private fun editing(t: Target, chord: KeyChord): Outcome {
        if (chord.alt) return Outcome.INVALID
        val shift = if (chord.shift) KeyEvent.META_SHIFT_ON else 0
        val menu = when (chord.key) {
            "a" -> android.R.id.selectAll
            "c" -> android.R.id.copy
            "x" -> android.R.id.cut
            "v" -> android.R.id.paste
            "z" -> if (chord.shift) android.R.id.redo else android.R.id.undo
            "y" -> android.R.id.redo
            else -> 0
        }
        if (menu != 0) {
            if (t.node == null && t.ime == null) return Outcome.REFUSED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                (t.ime as? Connection)?.currentInputConnection?.let {
                    it.performContextMenuAction(menu)
                    return Outcome.DONE
                }
            }
            val node = t.node ?: return Outcome.REFUSED
            val ok = when (chord.key) {
                "a" -> node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, currentText(node).length)
                })
                "c" -> node.performAction(AccessibilityNodeInfo.ACTION_COPY)
                "x" -> node.performAction(AccessibilityNodeInfo.ACTION_CUT)
                "v" -> node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                else -> false
            }
            return if (ok) Outcome.DONE else Outcome.REFUSED
        }
        if (t.node == null && t.ime == null) return Outcome.REFUSED
        return when (chord.key) {
            "left" -> send(t, KeyEvent.KEYCODE_MOVE_HOME, shift)
            "right" -> send(t, KeyEvent.KEYCODE_MOVE_END, shift)
            "up" -> send(t, KeyEvent.KEYCODE_MOVE_HOME, shift or KeyEvent.META_CTRL_ON)
            "down" -> send(t, KeyEvent.KEYCODE_MOVE_END, shift or KeyEvent.META_CTRL_ON)
            "backspace" -> send(t, KeyEvent.KEYCODE_DEL, KeyEvent.META_CTRL_ON)
            "enter" -> enter(t)
            else -> Outcome.INVALID
        }
    }

    private fun enter(t: Target): Outcome {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val c = t.ime as? Connection
            val ic = c?.currentInputConnection
            val editor = c?.editor
            if (ic != null && editor != null) {
                val action = editor.imeOptions and EditorInfo.IME_MASK_ACTION
                val declared = action in setOf(EditorInfo.IME_ACTION_GO, EditorInfo.IME_ACTION_SEARCH, EditorInfo.IME_ACTION_SEND,
                    EditorInfo.IME_ACTION_NEXT, EditorInfo.IME_ACTION_DONE, EditorInfo.IME_ACTION_PREVIOUS)
                val multiLine = editor.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
                if (declared && !multiLine && editor.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0) {
                    ic.performEditorAction(action)
                } else {
                    sendTo(ic, KeyEvent.KEYCODE_ENTER, 0)
                }
                return Outcome.DONE
            }
        }
        val node = t.node ?: return Outcome.REFUSED
        return if (node.performAction(AccessibilityAction.ACTION_IME_ENTER.id)) Outcome.DONE else Outcome.REFUSED
    }

    /** Tab moves to the next field, Shift+Tab to the previous one. */
    private fun tab(t: Target, back: Boolean): Outcome {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val c = t.ime as? Connection
            val ic = c?.currentInputConnection
            if (ic != null) {
                when {
                    back -> sendTo(ic, KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)
                    c.editor?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) == EditorInfo.IME_ACTION_NEXT -> ic.performEditorAction(EditorInfo.IME_ACTION_NEXT)
                    else -> sendTo(ic, KeyEvent.KEYCODE_TAB, 0)
                }
                return Outcome.DONE
            }
        }
        return Outcome.REFUSED
    }

    private fun delete(t: Target, before: Boolean): Outcome {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (t.ime as? Connection)?.currentInputConnection?.let {
                sendTo(it, if (before) KeyEvent.KEYCODE_DEL else KeyEvent.KEYCODE_FORWARD_DEL, 0)
                return Outcome.DONE
            }
        }
        val node = t.node ?: return Outcome.REFUSED
        return if (replaceSelection(node, "", deleteBefore = before, deleteAfter = !before)) Outcome.DONE else Outcome.REFUSED
    }

    private fun send(t: Target, code: Int, meta: Int): Outcome {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (t.ime as? Connection)?.currentInputConnection?.let {
                sendTo(it, code, meta)
                return Outcome.DONE
            }
        }
        return Outcome.REFUSED
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun sendTo(ic: InputMethod.AccessibilityInputConnection, code: Int, meta: Int) {
        val now = SystemClock.uptimeMillis()
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta))
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, meta))
    }

    private fun global(action: Int) = if (service.performGlobalAction(action)) Outcome.DONE else Outcome.REFUSED
}
