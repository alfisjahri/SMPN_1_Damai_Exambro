package com.smpn1damai.exambro

import android.content.Context
import android.util.AttributeSet
import android.view.ActionMode
import android.webkit.WebView

// WebView ujian: toolbar seleksi teks (Copy/Share/ACTION_PROCESS_TEXT seperti
// "Floatee Ask AI") tidak pernah dimunculkan. Mengetik dan backspace di kolom
// isian tetap normal karena tidak melewati ActionMode.
class ExamWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : WebView(context, attrs) {

    override fun startActionMode(callback: ActionMode.Callback?): ActionMode? = null

    override fun startActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? = null
}
