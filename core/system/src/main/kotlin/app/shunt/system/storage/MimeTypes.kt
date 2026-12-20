package app.shunt.system.storage

import android.webkit.MimeTypeMap
import app.shunt.model.Links

internal object MimeTypes {
    const val GENERIC = "application/octet-stream"

    fun of(name: String): String = MimeTypeMap.getSingleton().getMimeTypeFromExtension(Links.extensionOf(name)) ?: GENERIC
}
