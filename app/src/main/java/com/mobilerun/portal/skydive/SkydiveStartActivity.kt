package com.mobilerun.portal.skydive

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import com.mobilerun.portal.R
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.streaming.WebRtcManager
import com.mobilerun.portal.ui.MainActivity

/** Collects microphone and screen sharing consent, then starts a session. Also the "assistant" entry point. */
class SkydiveStartActivity : Activity() {
    companion object {
        const val EXTRA_TASK = "task"
        const val EXTRA_GO_HOME = "go_home"
        private const val REQUEST_PROJECTION = 1
        private const val REQUEST_MICROPHONE = 2

        fun intent(context: Context, task: String = "", goHome: Boolean = true): Intent =
            Intent(context, SkydiveStartActivity::class.java)
                .putExtra(EXTRA_TASK, task)
                .putExtra(EXTRA_GO_HOME, goHome)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun supported() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    }

    private var task = ""
    private var goHome = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val assist = intent.action == Intent.ACTION_ASSIST
        task = if (assist) "" else intent.getStringExtra(EXTRA_TASK)?.trim().orEmpty()
        // The assistant gesture asks for help with the app on screen, so stay there.
        goHome = !assist && intent.getBooleanExtra(EXTRA_GO_HOME, true)
        if (savedInstanceState == null) begin()
    }

    private fun fail(message: Int) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun begin() {
        if (!supported()) return fail(R.string.skydive_unsupported)
        if (SkydiveService.active != null) {
            if (task.isNotEmpty()) SkydiveService.steer(this, task)
            return finish()
        }
        SkydiveAccount.init(this)
        if (!SkydiveAccount.signedIn) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return fail(R.string.skydive_sign_in_first)
        }
        if (MobilerunAccessibilityService.getInstance() == null) {
            runCatching {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return fail(R.string.skydive_enable_accessibility)
        }
        if (WebRtcManager.getExistingInstance()?.isCaptureActive() == true) return fail(R.string.skydive_end_busy)
        if (task.isEmpty() && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) wanted += Manifest.permission.POST_NOTIFICATIONS
            return requestPermissions(wanted.toTypedArray(), REQUEST_MICROPHONE)
        }
        share()
    }

    private fun share() {
        val manager = getSystemService(MediaProjectionManager::class.java)!!
        val consent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Commands address the whole display, so a single-app share would not line up.
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else manager.createScreenCaptureIntent()
        @Suppress("DEPRECATION")
        startActivityForResult(consent, REQUEST_PROJECTION)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_MICROPHONE) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return fail(R.string.skydive_microphone_needed)
        }
        share()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PROJECTION) return
        if (resultCode == RESULT_OK && data != null && SkydiveService.active == null) {
            SkydiveState.clearEnd()
            startForegroundService(Intent(this, SkydiveService::class.java)
                .setAction(SkydiveService.ACTION_START)
                .putExtra(SkydiveService.EXTRA_PROJECTION, data)
                .putExtra(SkydiveService.EXTRA_TASK, task)
                .putExtra(SkydiveService.EXTRA_GO_HOME, goHome))
        }
        finish()
    }
}

/** Typing box for a running session: switch from voice to text, or redirect a typed task. */
class SkydiveSteerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (SkydiveService.active == null) return finish()
        val input = android.widget.EditText(this).apply {
            setHint(R.string.skydive_type_hint)
            setSingleLine(false)
            maxLines = 4
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val frame = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this, R.style.Theme_MobilerunPortal_Dialog)
            .setTitle(R.string.skydive_type_title)
            .setView(frame)
            .setPositiveButton(R.string.skydive_send) { _, _ -> SkydiveService.steer(this, input.text.toString().trim()) }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        input.setOnEditorActionListener { _, action, _ ->
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEND) return@setOnEditorActionListener false
            SkydiveService.steer(this, input.text.toString().trim())
            dialog.dismiss()
            true
        }
        dialog.setOnDismissListener { finish() }
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        input.requestFocus()
    }
}
