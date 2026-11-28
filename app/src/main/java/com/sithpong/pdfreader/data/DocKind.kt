package com.sithpong.pdfreader.data

/** The kinds of documents the app can open. */
enum class DocKind(val ext: String) {
    PDF("pdf"), WORD("docx"), EXCEL("xlsx"), OLD_OFFICE("doc");

    companion object {
        const val MIME_DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        const val MIME_XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        const val MIME_DOC = "application/msword"
        const val MIME_XLS = "application/vnd.ms-excel"

        /** Every type offered in the "Open file" picker. */
        val PICKER_MIMES = arrayOf("application/pdf", MIME_DOCX, MIME_XLSX, MIME_DOC, MIME_XLS)

        fun fromName(name: String?): DocKind? = when (name?.substringAfterLast('.', "")?.lowercase()) {
            "pdf" -> PDF
            "docx" -> WORD
            "xlsx" -> EXCEL
            "doc", "xls" -> OLD_OFFICE
            else -> null
        }

        fun fromMime(mime: String?): DocKind? = when (mime) {
            "application/pdf" -> PDF
            MIME_DOCX -> WORD
            MIME_XLSX -> EXCEL
            MIME_DOC, MIME_XLS -> OLD_OFFICE
            else -> null
        }

        fun fromKey(key: String?): DocKind = entries.firstOrNull { it.name == key } ?: PDF
    }
}
