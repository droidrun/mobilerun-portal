package com.mobilerun.portal.skydive

import android.text.InputType.TYPE_CLASS_NUMBER
import android.text.InputType.TYPE_CLASS_PHONE
import android.text.InputType.TYPE_CLASS_TEXT
import android.text.InputType.TYPE_NULL
import android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
import android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
import android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
import android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
import android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
import android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
import android.view.KeyEvent
import android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
import android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
import android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM
import android.view.inputmethod.EditorInfo.IME_ACTION_DONE
import android.view.inputmethod.EditorInfo.IME_ACTION_GO
import android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
import android.view.inputmethod.EditorInfo.IME_ACTION_NONE
import android.view.inputmethod.EditorInfo.IME_ACTION_PREVIOUS
import android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
import android.view.inputmethod.EditorInfo.IME_ACTION_SEND
import android.view.inputmethod.EditorInfo.IME_FLAG_NAVIGATE_NEXT
import android.view.inputmethod.EditorInfo.IME_FLAG_NO_ENTER_ACTION
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveInputPolicyTest {
    private val binding = SkydiveTarget.Binding(7, "example.mail")
    private val email = TYPE_CLASS_TEXT or TYPE_TEXT_VARIATION_EMAIL_ADDRESS or TYPE_TEXT_FLAG_NO_SUGGESTIONS

    @Test
    fun onlyTheBoundWindowAndAppCanUseTheConnection() {
        assertTrue(binding.matches(7, "example.mail", email))
        assertFalse(binding.matches(8, "example.mail", email))
        assertFalse(binding.matches(7, "other.app", email))
        assertFalse(binding.matches(7, null, email))
        assertFalse(SkydiveTarget.Binding(7, "").matches(7, "", email))
    }

    @Test
    fun rejectPasswordsAndNonTextConnections() {
        for (variation in listOf(
            TYPE_TEXT_VARIATION_PASSWORD, TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )) {
            assertFalse(binding.matches(7, "example.mail", TYPE_CLASS_TEXT or variation or TYPE_TEXT_FLAG_NO_SUGGESTIONS))
        }
        for (type in listOf(TYPE_NULL, TYPE_CLASS_PHONE, TYPE_CLASS_NUMBER or TYPE_NUMBER_VARIATION_PASSWORD)) {
            assertFalse(binding.matches(7, "example.mail", type))
        }
    }

    @Test
    fun navigateOnlyWhenTheEditorOffersFieldNavigation() {
        assertEquals(IME_ACTION_NEXT, SkydiveEditor.navigation("Tab", IME_ACTION_NEXT))
        assertEquals(IME_ACTION_NEXT, SkydiveEditor.navigation("tab", IME_FLAG_NAVIGATE_NEXT or IME_ACTION_DONE))
        assertEquals(IME_ACTION_NEXT, SkydiveEditor.navigation("Return", IME_ACTION_NEXT))
        assertEquals(IME_ACTION_PREVIOUS, SkydiveEditor.navigation("Enter", IME_ACTION_PREVIOUS))
        assertNull(SkydiveEditor.navigation("Enter", IME_ACTION_NEXT or IME_FLAG_NO_ENTER_ACTION))
        assertNull(SkydiveEditor.navigation("ctrl+Tab", IME_ACTION_NEXT))
        for (action in listOf(IME_ACTION_SEND, IME_ACTION_GO, IME_ACTION_DONE, IME_ACTION_SEARCH, IME_ACTION_NONE)) {
            assertNull(SkydiveEditor.navigation("Tab", action))
            assertNull(SkydiveEditor.navigation("Enter", action))
        }
    }

    @Test
    fun keyChordsMapToEditingKeys() {
        assertEquals(KeyEvent.KEYCODE_DEL, SkydiveEditor.keyCode("BackSpace"))
        assertEquals(KeyEvent.KEYCODE_ENTER, SkydiveEditor.keyCode("shift+Return"))
        assertNull(SkydiveEditor.keyCode("F5"))
    }

    @Test
    fun navigationStaysOutOfPermissionAndInstallPrompts() {
        assertTrue(SkydiveTarget.navigationAllowed(TYPE_APPLICATION, "com.android.settings", null))
        assertFalse(SkydiveTarget.navigationAllowed(TYPE_SYSTEM, "com.android.settings", null))
        assertFalse(SkydiveTarget.navigationAllowed(TYPE_INPUT_METHOD, "com.android.settings", null))
        for (type in listOf(TYPE_APPLICATION, TYPE_SYSTEM)) {
            assertFalse(SkydiveTarget.navigationAllowed(type, "com.android.systemui", null))
        }
        for (prefix in listOf("com.android", "com.google.android")) {
            assertFalse(SkydiveTarget.navigationAllowed(TYPE_APPLICATION, "$prefix.permissioncontroller", null))
            assertFalse(SkydiveTarget.navigationAllowed(TYPE_APPLICATION, "$prefix.packageinstaller", null))
        }
    }
}
