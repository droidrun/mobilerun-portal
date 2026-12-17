package com.mobilerun.portal.skydive

import android.app.StatusBarManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.RadioButton
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.mobilerun.portal.R
import com.mobilerun.portal.databinding.DialogSkydiveOptionsBinding
import com.mobilerun.portal.databinding.ViewSkydiveCardBinding
import com.mobilerun.portal.skydive.SkydiveState.Phase

/** The "ChatGPT Skydive" card on Portal's main screen. */
class SkydiveCardController(private val activity: AppCompatActivity) {
    private val binding = ViewSkydiveCardBinding.inflate(activity.layoutInflater)
    private val stateListener = { render() }
    private val accountListener: (SkydiveAccount.State) -> Unit = { render() }
    private var options: AlertDialog? = null
    private var listening = false

    init {
        SkydiveAccount.init(activity)
        binding.skydiveSignIn.setOnClickListener { signIn(switching = false) }
        binding.skydiveSwitchAccount.setOnClickListener { signIn(switching = true) }
        binding.skydiveCancelSignIn.setOnClickListener { SkydiveAccount.cancel() }
        binding.skydiveStartVoice.setOnClickListener { activity.startActivity(SkydiveStartActivity.intent(activity, "")) }
        binding.skydiveSteerSend.setOnClickListener { steer() }
        binding.skydiveSteerInput.setOnEditorActionListener { _, action, _ ->
            (action == EditorInfo.IME_ACTION_SEND).also { if (it) steer() }
        }
        binding.skydiveMute.setOnClickListener { SkydiveService.active?.toggleMute() }
        binding.skydiveStop.setOnClickListener { SkydiveService.stop(activity) }
        binding.skydiveOptionsButton.setOnClickListener { showOptions() }
    }

    val supported get() = SkydiveStartActivity.supported()

    fun attachTo(container: FrameLayout) {
        if (binding.root.parent === container) return
        (binding.root.parent as? ViewGroup)?.removeView(binding.root)
        container.addView(binding.root)
    }

    fun onResume() {
        if (!listening) {
            SkydiveState.addListener(stateListener)
            SkydiveAccount.addListener(accountListener)
            listening = true
        }
        SkydiveAccount.onPortalVisible()
        render()
    }

    fun onPause() {
        if (!listening) return
        SkydiveState.removeListener(stateListener)
        SkydiveAccount.removeListener(accountListener)
        listening = false
    }

    fun onDestroy() {
        onPause()
        options?.dismiss()
        options = null
    }

    private fun signIn(switching: Boolean) {
        SkydiveState.clearEnd()
        val uri = SkydiveAccount.beginSignIn(switching) ?: return render()
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            SkydiveAccount.cancel()
            Toast.makeText(activity, R.string.skydive_no_browser, Toast.LENGTH_LONG).show()
        }
    }

    private fun steer() {
        val text = binding.skydiveSteerInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        binding.skydiveSteerInput.setText("")
        SkydiveService.steer(activity, text)
    }

    fun render() {
        val live = SkydiveState.live
        val account = SkydiveAccount.state
        val signedIn = SkydiveAccount.signedIn
        val signingIn = account == SkydiveAccount.State.Waiting || account == SkydiveAccount.State.Finishing
        binding.skydiveWaiting.visible(live == null && signingIn)
        binding.skydiveWaitingText.setText(
            if (account == SkydiveAccount.State.Finishing) R.string.skydive_finishing_sign_in else R.string.skydive_waiting_browser,
        )
        binding.skydiveSignedOut.visible(live == null && !signingIn && !signedIn)
        binding.skydiveReady.visible(live == null && !signingIn && signedIn)
        binding.skydiveLive.visible(live != null)
        binding.skydiveOptionsButton.visible(signedIn)
        val email = (account as? SkydiveAccount.State.SignedIn)?.email
        binding.skydiveAccount.text = if (email != null) activity.getString(R.string.skydive_signed_in_as, email)
            else activity.getString(R.string.skydive_signed_in)
        if (live != null) renderLive(live)
        else binding.skydiveTimer.stop()

        val end = SkydiveState.lastEnd
        val message = when {
            live != null -> null
            account is SkydiveAccount.State.Failed -> activity.getString(when (account.reason) {
                SkydiveAccount.Reason.CANCELLED -> R.string.skydive_sign_in_cancelled
                SkydiveAccount.Reason.EXPIRED -> R.string.skydive_sign_in_expired
                SkydiveAccount.Reason.PORT_BUSY -> R.string.skydive_sign_in_port_busy
                SkydiveAccount.Reason.EXCHANGE, SkydiveAccount.Reason.NETWORK -> R.string.skydive_sign_in_failed
            })
            end != null && end.failed -> end.describe(activity)
            else -> null
        }
        binding.skydiveMessage.text = message
        binding.skydiveMessage.visible(message != null)
        binding.skydiveSwitchAccount.visible(live == null && end == SkydiveState.End.AccessDenied)
    }

    private fun renderLive(live: SkydiveState.Live) {
        binding.skydiveLiveStatus.setText(when (live.phase) {
            Phase.CONNECTING -> R.string.skydive_status_connecting
            Phase.LISTENING -> if (live.muted) R.string.skydive_status_muted else R.string.skydive_status_listening
            Phase.WORKING -> R.string.skydive_status_working
            Phase.REVIEWING -> R.string.skydive_status_reviewing
        })
        binding.skydiveTimer.base = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - live.startedAt)
        binding.skydiveTimer.start()
        val caption = live.caption ?: live.task.takeIf { it.isNotEmpty() }
        binding.skydiveLiveCaption.text = caption
        binding.skydiveLiveCaption.visible(caption != null)
        binding.skydiveMute.visible(live.voice)
        binding.skydiveMute.setText(if (live.muted) R.string.skydive_unmute else R.string.skydive_mute)
    }

    private fun View.visible(value: Boolean) {
        visibility = if (value) View.VISIBLE else View.GONE
    }

    private fun showOptions() {
        val view = DialogSkydiveOptionsBinding.inflate(activity.layoutInflater)
        val email = (SkydiveAccount.state as? SkydiveAccount.State.SignedIn)?.email
        view.skydiveOptionsAccount.text = if (email != null) activity.getString(R.string.skydive_signed_in_as, email)
            else activity.getString(R.string.skydive_signed_in)
        val minutes = SkydiveSettings.sessionMinutes(activity)
        SkydiveSettings.SESSION_MINUTES.forEach { value ->
            view.skydiveOptionsLength.addView(RadioButton(activity).apply {
                id = View.generateViewId()
                text = activity.getString(R.string.skydive_minutes, value)
                isChecked = value == minutes
                setOnClickListener { SkydiveSettings.setSessionMinutes(activity, value) }
            })
        }
        val reasoning = SkydiveSettings.reasoning(activity)
        val labels = mapOf("low" to R.string.skydive_reasoning_low, "medium" to R.string.skydive_reasoning_medium,
            "high" to R.string.skydive_reasoning_high)
        SkydiveSettings.REASONING.forEach { value ->
            view.skydiveOptionsReasoning.addView(RadioButton(activity).apply {
                id = View.generateViewId()
                text = activity.getString(labels.getValue(value))
                isChecked = value == reasoning
                setOnClickListener { SkydiveSettings.setReasoning(activity, value) }
            })
        }
        view.skydiveOptionsTile.setOnClickListener { addTile() }
        view.skydiveOptionsWidget.setOnClickListener {
            if (!SkydiveWidget.requestPin(activity)) Toast.makeText(activity, R.string.skydive_add_widget_manual, Toast.LENGTH_LONG).show()
        }
        view.skydiveOptionsAssistant.setOnClickListener {
            runCatching { activity.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
            Toast.makeText(activity, R.string.skydive_set_assistant_hint, Toast.LENGTH_LONG).show()
        }
        view.skydiveOptionsSignOut.setOnClickListener {
            SkydiveService.stop(activity)
            SkydiveAccount.signOut()
            options?.dismiss()
        }
        options = AlertDialog.Builder(activity, R.style.Theme_MobilerunPortal_Dialog)
            .setView(view.root)
            .setPositiveButton(R.string.skydive_done, null)
            .setOnDismissListener { options = null }
            .show()
    }

    private fun addTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val bar = activity.getSystemService(StatusBarManager::class.java)
            bar.requestAddTileService(
                ComponentName(activity, SkydiveTile::class.java),
                activity.getString(R.string.skydive_tile_label),
                Icon.createWithResource(activity, R.drawable.ic_skydive_cursor_small),
                activity.mainExecutor,
            ) { result ->
                if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                    Toast.makeText(activity, R.string.skydive_tile_already_added, Toast.LENGTH_SHORT).show()
                }
            }
        } else {
            Toast.makeText(activity, R.string.skydive_add_tile_manual, Toast.LENGTH_LONG).show()
        }
    }
}
