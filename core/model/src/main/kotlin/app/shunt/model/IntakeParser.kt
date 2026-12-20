package app.shunt.model

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import org.json.JSONObject

/**
 * Turns whatever another app hands us into [IntakeRequest]s.
 *
 * Deep link (used by the Shunt Bridge extension and scripts):
 *   `shunt://add?d=<base64url(JSON)>` with JSON `{"url": "...", "headers": {"Cookie": "..."}, "page": "...", "filename": "..."}`
 *   or the plain form `shunt://add?url=<enc>&referer=<enc>&cookie=<enc>&ua=<enc>&filename=<enc>&page=<enc>`.
 */
object IntakeParser {
    const val ACTION_CAPTURE_CLIPBOARD = "app.shunt.action.CAPTURE_CLIPBOARD"
    const val SCHEME = "shunt"

    fun fromIntent(intent: Intent?): List<IntakeRequest> {
        intent ?: return emptyList()
        val data = intent.data
        return when {
            data != null && data.scheme.equals(SCHEME, true) -> listOfNotNull(fromDeepLink(data))
            intent.action == Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                val stream = streamExtra(intent)
                when {
                    stream != null -> listOf(IntakeRequest(RequestContext(stream.toString()), source = IntakeSource.SHARE))
                    else -> Links.extract(text).map { url ->
                        IntakeRequest(RequestContext(url), suggestedFileName = null, source = IntakeSource.SHARE)
                    }
                }
            }
            intent.action == Intent.ACTION_PROCESS_TEXT ->
                Links.extract(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString())
                    .map { IntakeRequest(RequestContext(it), source = IntakeSource.SHARE) }
            data != null -> listOf(fromView(intent, data))
            else -> emptyList()
        }
    }

    fun fromText(text: String?, source: IntakeSource): List<IntakeRequest> =
        Links.extract(text).map { IntakeRequest(RequestContext(it), source = source) }

    private fun streamExtra(intent: Intent): Uri? =
        @Suppress("DEPRECATION") (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)

    /** ACTION_VIEW from a browser. Header extras follow the conventions browsers use for external downloaders. */
    private fun fromView(intent: Intent, data: Uri): IntakeRequest {
        val extras = intent.extras
        val headers = LinkedHashMap<String, String>()
        fun put(name: String, vararg keys: String) {
            for (key in keys) {
                val value = extras?.stringOrNull(key)
                if (!value.isNullOrBlank()) { headers[name] = value; return }
            }
        }
        for (bundleKey in arrayOf("com.android.browser.headers", "android.media.intent.extra.HTTP_HEADERS", "headers")) {
            val bundle = extras?.bundleOrNull(bundleKey) ?: continue
            for (key in bundle.keySet()) bundle.stringOrNull(key)?.let { headers[canonical(key)] = it }
        }
        put("Cookie", "Cookie", "cookie", "cookies", "Cookies", "extra_cookie")
        put("Referer", "Referer", "referer", "referrer", "Referrer", "extra_referer")
        put("User-Agent", "User-Agent", "user-agent", "useragent", "UserAgent", "user_agent", "extra_useragent")
        put("Authorization", "Authorization", "authorization")
        if ("Referer" !in headers) {
            @Suppress("DEPRECATION")
            val referrer = extras?.get(Intent.EXTRA_REFERRER)?.toString()
            if (referrer != null && referrer.startsWith("http")) headers["Referer"] = referrer
        }
        val name = extras?.stringOrNull("filename") ?: extras?.stringOrNull("title") ?: extras?.stringOrNull(Intent.EXTRA_TITLE)
        return IntakeRequest(
            request = RequestContext(data.toString(), headers),
            pageUrl = headers["Referer"],
            suggestedFileName = name,
            source = IntakeSource.VIEW_INTENT,
        )
    }

    private fun fromDeepLink(uri: Uri): IntakeRequest? {
        val packed = uri.getQueryParameter("d")
        if (packed != null) {
            return runCatching {
                val json = JSONObject(String(Base64.decode(packed, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)))
                val headers = LinkedHashMap<String, String>()
                json.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> headers[canonical(k)] = h.getString(k) } }
                val url = json.getString("url")
                if (!isSupported(url)) return null
                IntakeRequest(
                    RequestContext(url, headers),
                    pageUrl = json.optString("page").ifBlank { headers["Referer"] },
                    suggestedFileName = json.optString("filename").ifBlank { null },
                    source = IntakeSource.BRIDGE,
                )
            }.getOrNull()
        }
        val url = uri.getQueryParameter("url") ?: return null
        if (!isSupported(url)) return null
        val headers = LinkedHashMap<String, String>()
        uri.getQueryParameter("referer")?.let { headers["Referer"] = it }
        uri.getQueryParameter("cookie")?.let { headers["Cookie"] = it }
        uri.getQueryParameter("ua")?.let { headers["User-Agent"] = it }
        return IntakeRequest(
            RequestContext(url, headers),
            pageUrl = uri.getQueryParameter("page") ?: headers["Referer"],
            suggestedFileName = uri.getQueryParameter("filename"),
            source = IntakeSource.BRIDGE,
        )
    }

    private fun isSupported(url: String) =
        url.startsWith("http://", true) || url.startsWith("https://", true) || Links.isMagnet(url)

    private fun canonical(name: String): String =
        name.split('-').joinToString("-") { part -> part.lowercase().replaceFirstChar { it.uppercase() } }

    @Suppress("DEPRECATION")
    private fun Bundle.stringOrNull(key: String): String? = runCatching { get(key)?.toString() }.getOrNull()

    private fun Bundle.bundleOrNull(key: String): Bundle? = runCatching { getBundle(key) }.getOrNull()
}
