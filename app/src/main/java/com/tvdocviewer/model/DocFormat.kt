package com.tvdocviewer.model

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tvdocviewer.R

enum class DocFormat(val label: String, val badgeColorRes: Int) {
    PDF("PDF", R.color.tv_badge_pdf),
    PPTX("PPTX", R.color.tv_badge_pptx),
    DOCX("DOCX", R.color.tv_badge_docx),
    XLSX("XLSX", R.color.tv_badge_xlsx),
    MARKDOWN("MD", R.color.tv_badge_md),
    HTML("HTML", R.color.tv_badge_html),
    UNKNOWN("FILE", R.color.tv_surface);

    companion object {
        fun detect(context: Context, uri: Uri, explicitMime: String? = null): DocFormat {
            val name = queryDisplayName(context, uri).lowercase()
            when {
                name.endsWith(".pdf") -> return PDF
                name.endsWith(".pptx") -> return PPTX
                name.endsWith(".docx") -> return DOCX
                name.endsWith(".xlsx") -> return XLSX
                name.endsWith(".md") || name.endsWith(".markdown") -> return MARKDOWN
                name.endsWith(".html") || name.endsWith(".htm") || name.endsWith(".xhtml") -> return HTML
            }

            val mime = (explicitMime ?: context.contentResolver.getType(uri))?.lowercase().orEmpty()
            return when {
                mime == "application/pdf" -> PDF
                mime.contains("presentationml") || mime.contains("powerpoint") -> PPTX
                mime.contains("wordprocessingml") || mime.contains("msword") -> DOCX
                mime.contains("spreadsheetml") || mime.contains("excel") -> XLSX
                mime.contains("markdown") -> MARKDOWN
                mime == "text/html" -> HTML
                mime == "text/plain" -> MARKDOWN
                else -> UNKNOWN
            }
        }

        fun queryDisplayName(context: Context, uri: Uri): String {
            if (uri.scheme == "content") {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            val name = cursor.getString(idx)
                            if (!name.isNullOrBlank()) return name
                        }
                    }
                }
            }
            return uri.lastPathSegment?.substringAfterLast('/') ?: "Document"
        }
    }
}
