package app.shunt.feature.intake

import app.shunt.feature.intake.sniffer.SnifferClassifier
import app.shunt.model.Links

/** The `dn` (display name) parameter of a magnet link, if present. */
internal fun magnetDisplayName(uri: String): String? {
    if (!Links.isMagnet(uri)) return null
    return uri.substringAfter('?', "").substringBefore('#').split('&')
        .firstOrNull { it.startsWith("dn=", ignoreCase = true) }
        ?.substringAfter('=')
        ?.let { SnifferClassifier.percentDecode(it.replace('+', ' ')).trim() }
        ?.takeIf { it.isNotEmpty() }
}

/** Short upper-case type label for the telemetry strip: the extension, or the stream/torrent kind. */
internal fun typeLabel(fileName: String): String = Links.extensionOf(fileName).uppercase()
