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
 * The "智能检索" editor: type or pick what the camera should look for, see what it is looking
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
            if (controller.cameraHasRegions) "用色块显示大致区域，不是精确边框" else "相机上的模型不支持位置，只给出是否找到"

        val (text, color) = when (controller.syncState) {
            ClipSearchController.SyncState.OFFLINE -> "未连接 · 连上后自动同步" to "#9BA7B4"
            ClipSearchController.SyncState.SYNCING -> "同步中…" to "#FFB020"
            ClipSearchController.SyncState.SYNCED -> "已同步到相机" to "#30D158"
            ClipSearchController.SyncState.FAILED -> "同步失败 · 点此重试" to "#FF5C5C"
            ClipSearchController.SyncState.UNSUPPORTED -> "相机固件不支持" to "#FFB020"
        }
        binding.tvClipSync.text = text
        binding.tvClipSync.setTextColor(Color.parseColor(color))
        binding.tvClipSync.setOnClickListener {
            if (controller.syncState == ClipSearchController.SyncState.FAILED) controller.resync()
        }

        val notice = when {
            controller.syncState == ClipSearchController.SyncState.UNSUPPORTED ->
                "这台相机的固件还不支持自定义检索词，只能用它内置的词库。升级固件后这里的列表会自动生效。"
            store.useBuiltInBank -> "正在使用相机内置词库，下面的列表暂时不生效。"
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
            showHint("先输入要找的东西")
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
        ClipSearchController.AddResult.FULL -> "最多同时找 ${ClipPromptStore.MAX_PROMPTS} 个，先移除几个再添加"
        ClipSearchController.AddResult.DUPLICATE -> "这个已经在列表里了"
        ClipSearchController.AddResult.UNSUPPORTED_LANGUAGE -> "请输入中文或英文描述"
        ClipSearchController.AddResult.TOO_LONG -> "描述太长了，请控制在一句话以内"
        ClipSearchController.AddResult.TRANSLATION_FAILED -> "这段中文未能翻译，请换个说法或输入英文"
        ClipSearchController.AddResult.ENCODER_FAILED -> "手机没能处理这段文字，请重试"
        ClipSearchController.AddResult.EMPTY -> "先输入要找的东西"
        else -> ""
    }

    private fun setBusy(on: Boolean) {
        busy = on
        binding.btnClipAdd.isEnabled = !on
        binding.etClipInput.isEnabled = !on
        binding.btnClipAdd.text = if (on) "" else "添加"
        binding.pbClipAdd.visibility = if (on) View.VISIBLE else View.GONE
        if (on) showHint("正在让手机理解这段文字…第一次需要几秒", warn = false)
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
            chip.text = preset.chinese + " · " + preset.english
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
            chip.contentDescription = p.label + "，点按编辑"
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
            .setTitle("清空检索词？")
            .setMessage("会移除列表里的全部 ${controller.store.prompts.size} 个词。常用词可以随时再点回来，自己输入的需要重新输入。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ -> controller.clearPrompts() }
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
        val (_, etName) = field("显示名称", p.label, "画面上显示的名字，可以用中文")
        val (tilDescription, etDescription) = field("检索描述", p.description,
            if (p.description == p.english) "可以用中文或英文" else "使用的英文描述：${p.english}")

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("编辑检索词")
            .setView(box)
            .setNegativeButton("取消", null)
            .setNeutralButton("移除") { _, _ -> controller.removePrompt(p.id) }
            .setPositiveButton("保存", null)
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
                        tilDescription.error = messageFor(result).ifEmpty { "请填写检索描述" }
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
            chip.text = preset.chinese
            chip.contentDescription = preset.chinese + "，" + preset.english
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
                showHint("「${preset.chinese}」按这句话去找：${preset.english}", warn = false)
                true
            }
            binding.chipsClipPresets.addView(chip)
        }
        renderingChips = false
    }

    private fun sensitivityName(v: Int): String = when {
        v < 25 -> "严格"
        v < 48 -> "偏严"
        v <= 68 -> "标准"
        v <= 85 -> "偏松"
        else -> "宽松"
    }

    private fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.root.windowToken, 0)
    }
}
