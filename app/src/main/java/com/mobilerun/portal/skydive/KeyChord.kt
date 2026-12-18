package com.mobilerun.portal.skydive

/** A key with modifiers, normalised from the many spellings a desktop model may use. */
internal data class KeyChord(val key: String, val cmd: Boolean = false, val ctrl: Boolean = false, val alt: Boolean = false, val shift: Boolean = false) {
    /** Command and Control mean the same thing on a phone. */
    val primary get() = cmd || ctrl
    val plain get() = !cmd && !ctrl && !alt

    /** The text this key types on a US layout, or null when it isn't a printable key. */
    val typed: String?
        get() {
            val c = key.singleOrNull()?.takeIf { plain && !it.isWhitespace() && !it.isISOControl() } ?: return null
            return if (shift) (SHIFTED[c] ?: c.uppercaseChar()).toString() else c.toString()
        }

    companion object {
        private val aliases = mapOf(
            "return" to "enter", "kp_enter" to "enter", "numpadenter" to "enter", "\n" to "enter",
            "back_space" to "backspace", "bksp" to "backspace", "delete" to "backspace", "del" to "backspace",
            "forwarddelete" to "forward_delete", "fwd_delete" to "forward_delete", "deleteforward" to "forward_delete",
            "esc" to "escape",
            "arrowup" to "up", "arrow_up" to "up", "uparrow" to "up",
            "arrowdown" to "down", "arrow_down" to "down", "downarrow" to "down",
            "arrowleft" to "left", "arrow_left" to "left", "leftarrow" to "left",
            "arrowright" to "right", "arrow_right" to "right", "rightarrow" to "right",
            "pageup" to "page_up", "prior" to "page_up", "pgup" to "page_up",
            "pagedown" to "page_down", "next" to "page_down", "pgdn" to "page_down",
            " " to "space", "spacebar" to "space", "\t" to "tab",
            "browser_back" to "back", "go_back" to "back",
            "app_switch" to "recents", "overview" to "recents",
        )
        private val SHIFTED = "1!2@3#4$5%6^7&8*9(0)-_=+[{]}\\|;:'\",<.>/?`~".chunked(2).associate { it[0] to it[1] }
        private val separator = Regex("(?<=.)[+-](?=.)")

        private val modifiers = mapOf(
            "cmd" to 'c', "command" to 'c', "meta" to 'c', "super" to 'c', "win" to 'c', "⌘" to 'c', "os" to 'c',
            "ctrl" to 't', "control" to 't', "⌃" to 't',
            "alt" to 'a', "option" to 'a', "opt" to 'a', "⌥" to 'a',
            "shift" to 's', "⇧" to 's',
            "fn" to '-',
        )

        /** Accepts "cmd+a", ["Meta", "A"], "Return", "ctrl-shift-z". Null when no key remains. */
        fun parse(parts: List<String>): KeyChord? {
            val tokens = parts.flatMap { part ->
                // "cmd+-" and "shift++" keep their last character as the key.
                if (part.length > 1) part.split(separator).filter { it.isNotEmpty() } else listOf(part)
            }
            var cmd = false
            var ctrl = false
            var alt = false
            var shift = false
            var fn = false
            var key: String? = null
            var capital = false
            for (raw in tokens) {
                val token = if (raw.isBlank()) raw else raw.trim().lowercase()
                when (modifiers[token]) {
                    'c' -> cmd = true
                    't' -> ctrl = true
                    'a' -> alt = true
                    's' -> shift = true
                    '-' -> fn = true
                    else -> {
                        key = aliases[token] ?: token
                        capital = raw.length == 1 && raw[0].isUpperCase()
                    }
                }
            }
            // A capital letter on its own means Shift; with Cmd, Ctrl or Alt it's just the letter key.
            if (capital && !cmd && !ctrl && !alt) shift = true
            if (fn && key == "backspace") key = "forward_delete"
            return key?.let { KeyChord(it, cmd, ctrl, alt, shift) }
        }
    }
}
