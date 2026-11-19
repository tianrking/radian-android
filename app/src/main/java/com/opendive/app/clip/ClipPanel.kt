package com.opendive.app.clip

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.opendive.app.R
import com.opendive.app.databinding.ViewClipPanelBinding

/**
 * The "Scene search" editor: type or pick what the camera should look for, see what it is looking
 * for now, and choose how results are shown. All state lives in [ClipSearchController].
 */
class ClipPanel(
    private val binding: ViewClipPanelBinding,
    private val controller: ClipSearchController,
    private val onClose: () -> Unit
) {
    private val context: Context = binding.root.context
    private val inflater = LayoutInflater.from(context)
    private val density = context.resources.displayMetrics.density
    private var category = controller.catalog.categories.firstOrNull() ?: ""
    private var busy = false
    private var renderingChips = false
    private val defaultHint = binding.tvClipInputHint.text

    init {
        binding.btnClipClose.setOnClickListener { onClose() }
        binding.btnClipAdd.setOnClickListener { submitInput() }
        binding.etClipInput.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER || event?.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (enter) {
                if (event?.action == KeyEvent.ACTION_UP && !event.isCanceled) submitInput()
                true
            } else if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitInput()
                true
            } else false
        }
        binding.etClipInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                showHint(null)
                renderSuggestions()
            }
        })
        binding.btnClipClear.setOnClickListener { confirmClear() }
        binding.switchClipRegions.setOnCheckedChangeListener { v, on ->
            if (v.isPressed || on != controller.store.showRegions) controller.setShowRegions(on)
        }
        binding.switchClipBank.setOnCheckedChangeListener { v, on ->
            if (v.isPressed || on != controller.store.useBuiltInBank) controller.setUseBuiltInBank(on)
        }
        binding.sliderClipSensitivity.addOnChangeListener(Slider.OnChangeListener { _, value, fromUser ->
            if (fromUser) controller.setSensitivity(value.toInt())
            binding.tvClipSensitivity.text = sensitivityName(value.toInt())
        })

        // Keep the panel above the keyboard without resizing the video behind it.
        val baseBottom = (12 * density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            v.updateLayoutParams<android.view.ViewGroup.MarginLayoutParams> { bottomMargin = maxOf(baseBottom, ime + (6 * density).toInt()) }
            insets
        }

        renderCategories()
        render()
    }

    /** Refreshes everything from the controller's state. */
    fun render() {
        val store = controller.store
        renderActive()
        renderPresets()
        renderSuggestions()

        if (binding.switchClipRegions.isChecked != store.showRegions) binding.switchClipRegions.isChecked = store.showRegions
        if (binding.switchClipBank.isChecked != store.useBuiltInBank) binding.switchClipBank.isChecked = store.useBuiltInBank
        if (binding.sliderClipSensitivity.value.toInt() != store.sensitivity) binding.sliderClipSensitivity.value = store.sensitivity.toFloat()
        binding.tvClipSensitivity.text = sensitivityName(store.sensitivity)
        binding.switchClipRegions.isEnabled = controller.cameraHasRegions
        binding.tvClipRegionsHint.text =
            if (controller.cameraHasRegions) "Highlight approximate match regions." else "This model reports matches without locations."

        val (text, color) = when (controller.syncState) {
            ClipSearchController.SyncState.OFFLINE -> "Offline · Syncs when connected" to "#9BA7B4"
            ClipSearchController.SyncState.SYNCING -> "Syncing…" to "#FFB020"
            ClipSearchController.SyncState.SYNCED -> "Synced" to "#30D158"
            ClipSearchController.SyncState.FAILED -> "Sync failed · Tap to retry" to "#FF5C5C"
            ClipSearchController.SyncState.UNSUPPORTED -> "Unavailable on this camera" to "#FFB020"
        }
        binding.tvClipSync.text = text
        binding.tvClipSync.setTextColor(Color.parseColor(color))
        binding.tvClipSync.setOnClickListener {
            if (controller.syncState == ClipSearchController.SyncState.FAILED) controller.resync()
        }

        val notice = when {
            controller.syncState == ClipSearchController.SyncState.UNSUPPORTED ->
                "This camera uses its built-in vocabulary. Compatible firmware enables custom terms."
            store.useBuiltInBank -> "The camera vocabulary is active. Your saved terms are paused."
            else -> null
        }
        binding.tvClipNotice.text = notice
        binding.tvClipNotice.visibility = if (notice != null) View.VISIBLE else View.GONE
    }

    fun onShown() {
        render()
        binding.scrollClipBody.scrollTo(0, 0)
    }

    fun onHidden() {
        hideKeyboard()
        binding.etClipInput.clearFocus()
    }

    // ------------------------------------------------------------------ input

    private fun submitInput() {
        if (busy) return
        val text = binding.etClipInput.text?.toString().orEmpty()
        if (text.isBlank()) {
            showHint("Enter a description first.")
            return
        }
        hideKeyboard()
        setBusy(true)
        controller.addText(text) { result ->
            setBusy(false)
            when (result) {
                ClipSearchController.AddResult.ADDED -> {
                    binding.etClipInput.setText("")
                    binding.root.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    showHint(null)
                }
                else -> showHint(messageFor(result))
            }
        }
    }

    private fun messageFor(r: ClipSearchController.AddResult): String = when (r) {
        ClipSearchController.AddResult.FULL -> "Remove an existing term before adding more. Limit: ${ClipPromptStore.MAX_PROMPTS}."
        ClipSearchController.AddResult.DUPLICATE -> "This term is already active."
        ClipSearchController.AddResult.UNSUPPORTED_LANGUAGE -> "Enter a description in English or Chinese."
        ClipSearchController.AddResult.TOO_LONG -> "Keep your description to one short sentence."
        ClipSearchController.AddResult.TRANSLATION_FAILED -> "Translation failed. Rephrase the description or enter it in English."
        ClipSearchController.AddResult.ENCODER_FAILED -> "Could not encode this term. Try again."
        ClipSearchController.AddResult.EMPTY -> "Enter a description first."
        else -> ""
    }

    private fun setBusy(on: Boolean) {
        busy = on
        binding.btnClipAdd.isEnabled = !on
        binding.etClipInput.isEnabled = !on
        binding.btnClipAdd.text = if (on) "" else "Add"
        binding.pbClipAdd.visibility = if (on) View.VISIBLE else View.GONE
        if (on) showHint("Encoding on your phone. First use can take a few seconds.", warn = false)
    }

    private fun showHint(message: String?, warn: Boolean = true) {
        if (message.isNullOrEmpty()) {
            binding.tvClipInputHint.text = defaultHint
            binding.tvClipInputHint.setTextColor(Color.parseColor("#8B949E"))
        } else {
            binding.tvClipInputHint.text = message
            binding.tvClipInputHint.setTextColor(Color.parseColor(if (warn) "#FFB020" else "#58A6FF"))
        }
    }

    private fun renderSuggestions() {
        val query = binding.etClipInput.text?.toString().orEmpty()
        val found = controller.catalog.search(query, 10).filter { !controller.store.contains(it.id) }
        binding.chipsClipSuggest.removeAllViews()
        for (preset in found) {
            val chip = inflater.inflate(R.layout.chip_clip_suggest, binding.chipsClipSuggest, false) as Chip
            chip.text = preset.label
            chip.setOnClickListener {
                val r = controller.togglePreset(preset)
                if (r == ClipSearchController.AddResult.ADDED) {
                    binding.etClipInput.setText("")
                    chip.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                } else {
                    showHint(messageFor(r))
                }
            }
            binding.chipsClipSuggest.addView(chip)
        }
        binding.scrollClipSuggest.visibility = if (found.isEmpty()) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------------ active prompts

    private fun renderActive() {
        val prompts = controller.store.prompts
        binding.tvClipCount.text = "${prompts.size} / ${ClipPromptStore.MAX_PROMPTS}"
        binding.btnClipClear.visibility = if (prompts.isEmpty()) View.INVISIBLE else View.VISIBLE
        binding.tvClipEmpty.visibility = if (prompts.isEmpty()) View.VISIBLE else View.GONE
        binding.chipsClipActive.removeAllViews()
        for (p in prompts) {
            val chip = inflater.inflate(R.layout.chip_clip_active, binding.chipsClipActive, false) as Chip
            chip.text = p.label
            chip.setChipIconResource(R.drawable.ic_clip_dot)
            chip.chipIconTint = ColorStateList.valueOf(controller.colorOf(p.id))
            chip.contentDescription = p.label + ", tap to edit"
            chip.setOnClickListener { showEditDialog(p) }
            chip.setOnCloseIconClickListener {
                chip.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                controller.removePrompt(p.id)
            }
            binding.chipsClipActive.addView(chip)
        }
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(context)
            .setTitle("Clear search terms?")
            .setMessage("Remove all ${controller.store.prompts.size} active terms? Presets can be added again. Custom terms must be re-entered.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Clear") { _, _ -> controller.clearPrompts() }
            .show()
    }

    private fun showEditDialog(p: ClipPrompt) {
        val pad = (20 * density).toInt()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (8 * density).toInt(), pad, 0)
        }
        fun field(hint: String, value: String, helper: String): Pair<TextInputLayout, TextInputEditText> {
            val til = TextInputLayout(context, null, com.google.android.material.R.attr.textInputOutlinedStyle).apply {
                this.hint = hint
                helperText = helper
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = (10 * density).toInt()
                }
            }
            val et = TextInputEditText(til.context).apply {
                setText(value)
                inputType = android.text.InputType.TYPE_CLASS_TEXT
                setSingleLine(true)
                imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
                filters = arrayOf(android.text.InputFilter.LengthFilter(120))
            }
            til.addView(et)
            box.addView(til)
            return til to et
        }
        val (_, etName) = field("Display name", p.label, "Name shown over the preview")
        val (tilDescription, etDescription) = field("Search description", p.description,
            if (p.description == p.english) "English and Chinese are supported" else "English interpretation: ${p.english}")

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Edit terms")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Remove") { _, _ -> controller.removePrompt(p.id) }
            .setPositiveButton("Save", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { button ->
                button.isEnabled = false
                tilDescription.error = null
                controller.editPrompt(p.id, etName.text?.toString().orEmpty(), etDescription.text?.toString().orEmpty()) { result ->
                    button.isEnabled = true
                    if (result == ClipSearchController.AddResult.ADDED) {
                        dialog.dismiss()
                    } else {
                        tilDescription.error = messageFor(result).ifEmpty { "Enter a search description." }
                    }
                }
            }
        }
        dialog.show()
    }

    // ------------------------------------------------------------------ presets

    private fun renderCategories() {
        binding.chipsClipCategories.removeAllViews()
        for (name in controller.catalog.categories) {
            val chip = inflater.inflate(R.layout.chip_clip_category, binding.chipsClipCategories, false) as Chip
            chip.id = View.generateViewId()
            chip.text = name
            chip.isChecked = name == category
            chip.setOnClickListener {
                category = name
                renderPresets()
            }
            binding.chipsClipCategories.addView(chip)
        }
    }

    private fun renderPresets() {
        renderingChips = true
        binding.chipsClipPresets.removeAllViews()
        for (preset in controller.catalog.byCategory(category)) {
            val chip = inflater.inflate(R.layout.chip_clip_preset, binding.chipsClipPresets, false) as Chip
            chip.text = preset.label
            chip.contentDescription = preset.english
            chip.isChecked = controller.store.contains(preset.id)
            chip.setOnCheckedChangeListener { _, _ ->
                if (renderingChips) return@setOnCheckedChangeListener
                val r = controller.togglePreset(preset)
                if (r == ClipSearchController.AddResult.FULL) {
                    showHint(messageFor(r))
                    renderPresets()
                } else {
                    chip.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
            }
            chip.setOnLongClickListener {
                showHint("Searches for: ${preset.english}", warn = false)
                true
            }
            binding.chipsClipPresets.addView(chip)
        }
        renderingChips = false
    }

    private fun sensitivityName(v: Int): String = when {
        v < 25 -> "Strict"
        v < 48 -> "High precision"
        v <= 68 -> "Standard"
        v <= 85 -> "More matches"
        else -> "Loose"
    }

    private fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.root.windowToken, 0)
    }
}
