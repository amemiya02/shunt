package app.shunt.feature.intake.sniffer

import app.shunt.model.Links
import java.net.URLEncoder

/** What the sniffer's address bar should do with typed text. */
internal sealed interface AddressInput {
    data class Load(val url: String) : AddressInput
    data class Magnet(val uri: String) : AddressInput
}

internal object SnifferUrls {
    const val SEARCH_URL = "https://duckduckgo.com/?q="

    private val hostLike = Regex("""^(localhost|[\p{L}\p{N}-]+(\.[\p{L}\p{N}-]+)+|\d{1,3}(\.\d{1,3}){3}|\[[0-9a-fA-F:]+])(:\d{1,5})?([/?#].*)?$""")

    fun parse(text: String): AddressInput? {
        val input = text.trim()
        if (input.isEmpty()) return null
        if (Links.isMagnet(input)) return AddressInput.Magnet(input)
        if (SnifferClassifier.isHttp(input)) return AddressInput.Load(input)
        if (!input.contains(' ') && hostLike.matches(input)) return AddressInput.Load("https://$input")
        return AddressInput.Load(SEARCH_URL + URLEncoder.encode(input, Charsets.UTF_8.name()))
    }
}
