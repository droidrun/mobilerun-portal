package com.mobilerun.portal.skydive

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.mobilerun.portal.R
import com.mobilerun.portal.databinding.ActivitySkydiveSayBinding
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.ui.MainActivity

/** Asks for the microphone and screen sharing, then starts a session. Also the assistant entry point. */
class SkydiveStartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        val problem = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> R.string.skydive_unsupported
            !ChatGptAccount.signedIn(this) -> R.string.skydive_error_sign_in_first
            MobilerunAccessibilityService.getInstance() == null -> R.string.skydive_error_accessibility
            else -> 0
        }
        if (problem != 0) {
            Toast.makeText(this, problem, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return finish()
        }
        if (SkydiveState.running) return finish()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) askToShare()
        else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) return askToShare()
        Toast.makeText(this, R.string.skydive_error_microphone, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun askToShare() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val ask = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(ask, SHARE)
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == SHARE && resultCode == RESULT_OK && data != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            SkydiveService.start(this, data)
        }
        finish()
    }

    private companion object {
        const val MIC = 1
        const val SHARE = 2
    }
}

/** A small box for typing to ChatGPT during a session. */
class SkydiveSayActivity : Activity() {
    private lateinit var binding: ActivitySkydiveSayBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySkydiveSayBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setFinishOnTouchOutside(true)
        binding.skydiveSaySend.setOnClickListener { send() }
        binding.skydiveSayText.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEND) send()
            action == EditorInfo.IME_ACTION_SEND
        }
        binding.skydiveSayText.requestFocus()
    }

    private fun send() {
        val text = binding.skydiveSayText.text.toString().trim()
        if (text.isEmpty()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) SkydiveService.say(this, text)
        finish()
    }
}

/** Where the browser lands after "Sign in with ChatGPT": back to Portal. */
class SkydiveReturnActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}

/** Quick Settings tile: start or stop Skydive. */
class SkydiveTile : TileService() {
    private val listener: (SkydiveState.Phase) -> Unit = { refresh() }

    override fun onStartListening() {
        SkydiveState.observe(listener)
    }

    override fun onStopListening() {
        SkydiveState.forget(listener)
    }

    private fun refresh() {
        val tile = qsTile ?: return
        tile.state = if (SkydiveState.running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        if (SkydiveState.running) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) SkydiveService.stop(this)
            return
        }
        val intent = Intent(this, SkydiveStartActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            startLegacy(intent)
        }
    }

    @Suppress("DEPRECATION")
    @RequiresApi(Build.VERSION_CODES.N)
    private fun startLegacy(intent: Intent) = startActivityAndCollapse(intent)
}
