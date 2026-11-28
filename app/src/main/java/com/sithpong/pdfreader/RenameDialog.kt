package com.sithpong.pdfreader

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout

/** Small dialog to give a document a readable name. Calls [onDone] with the trimmed new name. */
fun showRenameDialog(activity: Activity, current: String, onDone: (String) -> Unit) {
    val input = EditText(activity).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        setText(current)
        setSelectAllOnFocus(true)
        isSingleLine = true
    }
    val box = FrameLayout(activity).apply {
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        setPadding(pad, pad / 2, pad, 0)
        addView(input)
    }
    val dialog = AlertDialog.Builder(activity)
        .setTitle(R.string.rename)
        .setView(box)
        .setPositiveButton(R.string.ok) { _, _ ->
            val name = input.text.toString().trim()
            if (name.isNotEmpty() && name != current) onDone(name)
        }
        .setNegativeButton(R.string.cancel, null)
        .create()
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    dialog.show()
    input.requestFocus()
}
