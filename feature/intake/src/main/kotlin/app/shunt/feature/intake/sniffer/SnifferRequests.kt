package app.shunt.feature.intake.sniffer

import app.shunt.model.RequestContext

/** Turns what the WebView saw into a request the engines can replay outside the browser. */
internal object SnifferRequests {
    /** Conditional and partial-content headers belong to the browser's own fetch, not to a fresh download. */
    private val dropped = setOf("range", "if-range", "if-match", "if-none-match", "if-modified-since", "if-unmodified-since")

    fun build(
        url: String,
        requestHeaders: Map<String, String>,
        cookie: String?,
        pageUrl: String?,
        userAgent: String?,
    ): RequestContext {
        val headers = LinkedHashMap<String, String>()
        for ((name, value) in requestHeaders) {
            if (name.lowercase() in dropped || value.isBlank()) continue
            headers[canonical(name)] = value
        }
        var request = RequestContext(url, headers)
        if (!cookie.isNullOrBlank()) request = request.withHeader("Cookie", cookie)
        if (request.header("Referer") == null && pageUrl != null && pageUrl != url && SnifferClassifier.isHttp(pageUrl)) {
            request = request.withHeader("Referer", pageUrl)
        }
        if (request.header("User-Agent") == null && !userAgent.isNullOrBlank()) request = request.withHeader("User-Agent", userAgent)
        return request
    }

    fun canonical(name: String): String =
        name.split('-').joinToString("-") { part -> part.lowercase().replaceFirstChar { it.uppercase() } }
}
