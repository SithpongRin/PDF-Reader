package com.sithpong.pdfreader

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import com.sithpong.pdfreader.data.DocKind
import java.io.File

/** Sharing and opening documents, whatever kind of Uri they have. */
object Sharing {

    fun share(activity: Activity, uri: Uri, kind: DocKind) {
        val shareUri = try {
            if (uri.scheme == "file") {
                FileProvider.getUriForFile(activity, activity.packageName + ".files", File(uri.path!!))
            } else uri
        } catch (_: Exception) {
            Toast.makeText(activity, R.string.cannot_open, Toast.LENGTH_SHORT).show()
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime(kind)
            putExtra(Intent.EXTRA_STREAM, shareUri)
            // ClipData makes the read permission pass through the chooser on every phone.
            clipData = ClipData.newRawUri(null, shareUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        activity.startActivity(Intent.createChooser(send, activity.getString(R.string.share)))
    }

    fun mime(kind: DocKind) = when (kind) {
        DocKind.PDF -> "application/pdf"
        DocKind.WORD -> DocKind.MIME_DOCX
        DocKind.EXCEL -> DocKind.MIME_XLSX
        DocKind.OLD_OFFICE -> "application/octet-stream"
    }

    /** Open a document from inside the app with the right viewer. */
    fun open(activity: Activity, uri: String, name: String?, kind: DocKind, page: Int = -1) {
        val target = if (kind == DocKind.PDF) ViewerActivity::class.java else OfficeViewerActivity::class.java
        activity.startActivity(
            Intent(activity, target)
                .putExtra("uri", uri)
                .putExtra("name", name)
                .putExtra("page", page)
                .putExtra("kind", kind.name)
        )
    }
}
