package app.shunt.feature.settings

/** Result of checking the proxy field; [Valid.normalized] is what gets stored. */
internal sealed interface ProxyCheck {
    data object Direct : ProxyCheck
    data class Valid(val normalized: String) : ProxyCheck
    data class Invalid(val reason: Reason) : ProxyCheck

    enum class Reason { MISSING_SCHEME, UNSUPPORTED_SCHEME, MISSING_HOST, INVALID_HOST, MISSING_PORT, INVALID_PORT, UNEXPECTED_PATH }
}

/** Accepts `scheme://[user[:password]@]host:port` for HTTP(S) and SOCKS proxies; empty means direct. */
internal object ProxyValidator {
    val schemes = listOf("http", "https", "socks4", "socks4a", "socks5", "socks5h")

    private val hostname = Regex("""^(?=.{1,253}$)([A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)(\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$""")
    private val ipv4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    private val ipv6 = Regex("""^[0-9A-Fa-f:.]+$""")

    fun check(input: String): ProxyCheck {
        val text = input.trim()
        if (text.isEmpty()) return ProxyCheck.Direct
        val separator = text.indexOf("://")
        if (separator <= 0) return ProxyCheck.Invalid(ProxyCheck.Reason.MISSING_SCHEME)
        val scheme = text.substring(0, separator).lowercase()
        if (scheme !in schemes) return ProxyCheck.Invalid(ProxyCheck.Reason.UNSUPPORTED_SCHEME)
        var rest = text.substring(separator + 3)
        if (rest.endsWith('/')) rest = rest.dropLast(1)
        if (rest.contains('/') || rest.contains('?') || rest.contains('#')) return ProxyCheck.Invalid(ProxyCheck.Reason.UNEXPECTED_PATH)
        val at = rest.lastIndexOf('@')
        val userInfo = if (at >= 0) rest.substring(0, at) else null
        val hostPort = if (at >= 0) rest.substring(at + 1) else rest
        if (userInfo != null && userInfo.isEmpty()) return ProxyCheck.Invalid(ProxyCheck.Reason.INVALID_HOST)

        val host: String
        val portText: String?
        if (hostPort.startsWith('[')) {
            val close = hostPort.indexOf(']')
            if (close < 0) return ProxyCheck.Invalid(ProxyCheck.Reason.INVALID_HOST)
            host = hostPort.substring(1, close)
            val after = hostPort.substring(close + 1)
            portText = if (after.startsWith(':')) after.substring(1) else if (after.isEmpty()) null else return ProxyCheck.Invalid(ProxyCheck.Reason.INVALID_HOST)
            if (host.isEmpty() || !host.contains(':') || !ipv6.matches(host)) return ProxyCheck.Invalid(ProxyCheck.Reason.INVALID_HOST)
        } else {
            val colon = hostPort.lastIndexOf(':')
            host = if (colon >= 0) hostPort.substring(0, colon) else hostPort
            portText = if (colon >= 0) hostPort.substring(colon + 1) else null
            if (host.isEmpty()) return ProxyCheck.Invalid(ProxyCheck.Reason.MISSING_HOST)
            if (!isHost(host)) return ProxyCheck.Invalid(ProxyCheck.Reason.INVALID_HOST)
        }
        if (portText.isNullOrEmpty()) return ProxyCheck.Invalid(ProxyCheck.Reason.MISSING_PORT)
        val port = portText.toIntOrNull()
        if (port == null || port !in 1..65535 || !portText.all(Char::isDigit)) return ProxyCheck.Invalid(ProxyCheck.Reason.INVALID_PORT)

        val authority = if (hostPort.startsWith('[')) "[$host]:$port" else "${host.lowercase()}:$port"
        val credentials = userInfo?.let { "$it@" }.orEmpty()
        return ProxyCheck.Valid("$scheme://$credentials$authority")
    }

    private fun isHost(host: String): Boolean {
        val v4 = ipv4.matchEntire(host)
        if (v4 != null) return v4.groupValues.drop(1).all { (it.toIntOrNull() ?: 256) in 0..255 }
        if (host.all { it.isDigit() || it == '.' }) return false
        return hostname.matches(host)
    }
}
