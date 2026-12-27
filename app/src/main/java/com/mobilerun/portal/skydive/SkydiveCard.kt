package com.mobilerun.portal.skydive

import android.app.Activity
import android.app.AlertDialog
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
import com.mobilerun.portal.databinding.DialogGeminiKeyBinding
import com.mobilerun.portal.databinding.DialogSkydiveOptionsBinding
import com.mobilerun.portal.databinding.ViewSkydiveCardBinding

/** The Skydive card on Portal's main screen: save a Gemini API key, talk, stop, options. */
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
        val hasKey = GeminiConfig.hasApiKey(app)
        val model = if (hasKey) GeminiConfig.model(app) else null
        binding.skydiveOptions.visibility = if (hasKey && !signingIn) View.VISIBLE else View.GONE
        binding.skydiveStatus.text = when {
            signingIn -> activity.getString(R.string.skydive_signing_in)
            phase is SkydiveState.Phase.Connecting -> activity.getString(R.string.skydive_connecting)
            phase is SkydiveState.Phase.Live -> activity.getString(R.string.skydive_live)
            !hasKey -> activity.getString(R.string.skydive_card_body)
            model != null -> activity.getString(R.string.skydive_signed_in_as, model)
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
            !hasKey -> R.string.skydive_sign_in
            else -> R.string.skydive_talk
        })
        binding.skydiveNote.visibility = if (SkydiveState.running) View.GONE else View.VISIBLE
    }

    private fun act() {
        when {
            SkydiveState.signingIn -> SkydiveState.setSigningIn(false)
            SkydiveState.running -> if (supported) SkydiveService.stop(activity)
            !GeminiConfig.hasApiKey(app) -> configureApiKey()
            else -> activity.startActivity(Intent(activity, SkydiveStartActivity::class.java))
        }
    }

    private fun configureApiKey() {
        val view = DialogGeminiKeyBinding.inflate(LayoutInflater.from(activity))
        view.geminiModelInput.setText(GeminiConfig.model(app))
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.gemini_key_title)
            .setView(view.root)
            .setPositiveButton(R.string.gemini_key_save, null)
            .setNegativeButton(R.string.skydive_close, null)
            .create()
        dialog.show()
        val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        fun showError(message: String?) {
            view.geminiKeyError.text = message.orEmpty()
            view.geminiKeyError.visibility = if (message.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        saveButton.setOnClickListener {
            val key = view.geminiKeyInput.text?.toString()?.trim().orEmpty()
            val model = view.geminiModelInput.text?.toString()?.trim().orEmpty().ifEmpty { GeminiApiClient.DEFAULT_MODEL }
            if (key.isEmpty()) {
                showError(activity.getString(R.string.gemini_key_empty))
                return@setOnClickListener
            }
            if (!model.matches(Regex("[A-Za-z0-9._-]{1,80}"))) {
                showError(activity.getString(R.string.gemini_model_invalid))
                return@setOnClickListener
            }
            showError(null)
            saveButton.isEnabled = false
            view.geminiKeyInput.isEnabled = false
            view.geminiModelInput.isEnabled = false
            view.geminiKeyChecking.visibility = View.VISIBLE
            Thread({
                val outcome = runCatching { GeminiApiClient(key, model).generate("Reply with OK") }
                main.post {
                    view.geminiKeyChecking.visibility = View.GONE
                    view.geminiKeyInput.isEnabled = true
                    view.geminiModelInput.isEnabled = true
                    saveButton.isEnabled = true
                    if (!dialog.isShowing) return@post
                    val error = outcome.exceptionOrNull()
                    if (error != null) {
                        showError(activity.getString(R.string.gemini_key_invalid, error.message ?: "unknown error"))
                        return@post
                    }
                    runCatching {
                        GeminiConfig.setApiKey(app, key)
                        GeminiConfig.setModel(app, model)
                    }.onSuccess {
                        dialog.dismiss()
                        SkydiveState.setSigningIn(false)
                        SkydiveState.set(SkydiveState.Phase.Idle)
                        render()
                        Toast.makeText(app, R.string.gemini_key_saved, Toast.LENGTH_SHORT).show()
                    }.onFailure { e ->
                        showError(activity.getString(R.string.gemini_key_invalid, e.message ?: "unknown error"))
                    }
                }
            }, "GeminiKeyCheck").start()
        }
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
            .setPositiveButton(R.string.gemini_change_key) { _, _ -> configureApiKey() }
            .setNeutralButton(R.string.gemini_remove_key) { _, _ ->
                if (SkydiveState.running && supported) SkydiveService.stop(activity)
                GeminiConfig.clear(app)
                SkydiveState.set(SkydiveState.Phase.Idle)
                render()
            }
            .setNegativeButton(R.string.skydive_close, null)
            .show()
    }
}
