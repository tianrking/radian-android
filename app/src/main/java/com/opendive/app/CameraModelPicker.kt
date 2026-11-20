package com.opendive.app

import android.content.Context
import androidx.appcompat.app.AlertDialog

internal fun showCameraModelPicker(
    context: Context,
    modelInventory: Map<String, DeviceModel>,
    current: String,
    onSelected: (String) -> Unit
) {
    val models = modelInventory.values.toList()
    if (models.isEmpty()) return
    AlertDialog.Builder(context)
        .setTitle("Camera models")
        .setSingleChoiceItems(models.map { it.description }.toTypedArray(),
            models.indexOfFirst { it.id == current }) { dialog, index ->
            dialog.dismiss()
            onSelected(models[index].id)
        }
        .show()
}
