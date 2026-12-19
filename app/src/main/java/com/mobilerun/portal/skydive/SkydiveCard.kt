package com.mobilerun.portal.skydive

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mobilerun.portal.R
import com.mobilerun.portal.databinding.DialogSkydiveOptionsBinding
import com.mobilerun.portal.databinding.ViewSkydiveCardBinding

/** The Skydive card on Portal's main screen: sign in, talk, stop, options. */
class SkydiveCard(private val activity: Activity) {
    private val binding = ViewSkydiveCardBinding.inflate(activity.layoutInflater)
    private val main = Handler(Looper.getMainLooper())
    private val app = activity.applicationContext
    private val listener: (SkydiveState.Phase) -> Unit = { render() }

    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    init {
        binding.skydiveAction.setOnClickListener { act() }
        binding.skydiveOptions.setOnClickListener { options() }
        SkydiveState.observe(listener)
    }

    fun attachTo(container: ViewGroup) {
        val root = binding.root
        if (root.parent === container) return
        (root.parent as? ViewGroup)?.removeView(root)
        container.removeAllViews()
        container.addView(root)
    }

    fun release() {
        SkydiveState.forget(listener)
    }

    fun render() {
        val phase = SkydiveState.phase
        val signingIn = SkydiveState.signingIn
        val signedIn = ChatGptAccount.signedIn(app)
        val email = if (signedIn) ChatGptAccount.email(app) else null
        binding.skydiveOptions.visibility = if (signedIn && !signingIn) View.VISIBLE else View.GONE
        binding.skydiveStatus.text = when {
            signingIn -> activity.getString(R.string.skydive_signing_in)
            phase is SkydiveState.Phase.Connecting -> activity.getString(R.string.skydive_connecting)
            phase is SkydiveState.Phase.Live -> activity.getString(R.string.skydive_live)
            !signedIn -> activity.getString(R.string.skydive_card_body)
            email != null -> activity.getString(R.string.skydive_signed_in_as, email)
            else -> activity.getString(R.string.skydive_signed_in)
        }
        val ended = phase as? SkydiveState.Phase.Ended
        binding.skydiveMessage.visibility = if (ended != null && !signingIn) View.VISIBLE else View.GONE
        binding.skydiveMessage.text = when {
            ended == null -> ""
            ended.accessDenied -> activity.getString(R.string.skydive_no_access)
            else -> ended.message
        }
        binding.skydiveAction.text = activity.getString(when {
            signingIn -> R.string.skydive_cancel
            SkydiveState.running -> R.string.skydive_stop
            !signedIn -> R.string.skydive_sign_in
            else -> R.string.skydive_talk
        })
        binding.skydiveNote.visibility = if (SkydiveState.running) View.GONE else View.VISIBLE
    }

    private fun act() {
        when {
            SkydiveState.signingIn -> ChatGptAccount.cancel()
            SkydiveState.running -> if (supported) SkydiveService.stop(activity)
            !ChatGptAccount.signedIn(app) -> signIn()
            else -> activity.startActivity(Intent(activity, SkydiveStartActivity::class.java))
        }
    }

    private fun signIn() {
        val pending = ChatGptAccount.begin()
        SkydiveState.set(SkydiveState.Phase.Idle)
        SkydiveState.setSigningIn(true)
        Thread({
            val outcome = runCatching {
                ChatGptAccount.complete(app, pending) {
                    main.post {
                        try {
                            activity.startActivity(Intent(Intent.ACTION_VIEW, pending.authorizeUrl).addCategory(Intent.CATEGORY_BROWSABLE))
                        } catch (e: ActivityNotFoundException) {
                            ChatGptAccount.cancel()
                        }
                    }
                }
            }
            main.post {
                // Whichever card is showing now re-renders through SkydiveState.
                SkydiveState.setSigningIn(false)
                val error = outcome.exceptionOrNull()
                val text = when {
                    error == null -> app.getString(R.string.skydive_signed_in_toast)
                    error is ChatGptAccount.SignInError -> error.message
                    else -> null
                }
                text?.let { Toast.makeText(app, it, Toast.LENGTH_SHORT).show() }
            }
        }, "ChatGptSignIn").start()
    }

    private fun options() {
        val view = DialogSkydiveOptionsBinding.inflate(LayoutInflater.from(activity))
        val efforts = listOf(view.effortLow, view.effortMedium, view.effortHigh)
        view.effortGroup.check(efforts[SkydiveState.EFFORTS.indexOf(SkydiveState.effort(app))].id)
        view.effortGroup.setOnCheckedChangeListener { _, id ->
            val i = efforts.indexOfFirst { it.id == id }
            if (i >= 0) SkydiveState.setEffort(app, SkydiveState.EFFORTS[i])
        }
        fun speaks(on: Boolean) {
            view.speakingPause.isEnabled = on
            view.speakingListen.isEnabled = on
        }
        view.speakReplies.isChecked = SkydiveState.speakReplies(app)
        speaks(view.speakReplies.isChecked)
        view.speakReplies.setOnCheckedChangeListener { _, on ->
            SkydiveState.setSpeakReplies(app, on)
            if (on) PhononModel.fetch(app)
            speaks(on)
        }
        view.speakingGroup.check(if (SkydiveState.keepListening(app)) view.speakingListen.id else view.speakingPause.id)
        view.speakingGroup.setOnCheckedChangeListener { _, id ->
            SkydiveState.setKeepListening(app, id == view.speakingListen.id)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.skydive_options)
            .setView(view.root)
            .setNeutralButton(R.string.skydive_sign_out) { _, _ ->
                if (SkydiveState.running && supported) SkydiveService.stop(activity)
                ChatGptAccount.signOut(app)
                SkydiveState.set(SkydiveState.Phase.Idle)
                render()
            }
            .setNegativeButton(R.string.skydive_close, null)
            .show()
    }
}
