package app.shunt.engine.torrent

import app.shunt.engine.EngineConfig
import app.shunt.model.ErrorCode
import app.shunt.model.RequestContext
import app.shunt.model.ShuntException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.Base64

/** Downloads a small `.torrent` over HTTP(S), honouring the request headers and the configured proxy. */
internal object TorrentFetcher {
    private const val MAX_REDIRECTS = 5
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private val credentialHeaders = setOf("authorization", "cookie")

    fun fetch(request: RequestContext, config: EngineConfig, dest: File) {
        var url = runCatching { URL(request.url.trim()) }.getOrElse {
            throw ShuntException(ErrorCode.UNSUPPORTED, "Invalid URL", it)
        }
        val originalHost = url.host
        val proxySpec = ProxySpec.parse(config.proxy)
        val proxy = proxySpec?.let(::javaProxy) ?: Proxy.NO_PROXY
        var redirects = 0
        while (true) {
            if (url.protocol != "http" && url.protocol != "https") {
                throw ShuntException(ErrorCode.UNSUPPORTED, "Unsupported redirect to ${url.protocol}")
            }
            val connection = try {
                url.openConnection(proxy) as HttpURLConnection
            } catch (e: IOException) {
                throw ShuntException(ErrorCode.NETWORK, e.message ?: "Connection failed", e)
            }
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                val sameHost = url.host.equals(originalHost, ignoreCase = true)
                for ((name, value) in request.headers) {
                    if (!sameHost && name.lowercase() in credentialHeaders) continue
                    connection.setRequestProperty(name, value)
                }
                if (request.header("User-Agent") == null && config.userAgent.isNotBlank()) {
                    connection.setRequestProperty("User-Agent", config.userAgent)
                }
                if (request.header("Accept") == null) {
                    connection.setRequestProperty("Accept", "application/x-bittorrent, */*;q=0.8")
                }
                if (proxySpec?.type == ProxySpec.Type.HTTP && proxySpec.username != null) {
                    val token = "${proxySpec.username}:${proxySpec.password.orEmpty()}"
                    connection.setRequestProperty(
                        "Proxy-Authorization",
                        "Basic " + Base64.getEncoder().encodeToString(token.toByteArray()),
                    )
                }
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: throw ShuntException(ErrorCode.HTTP_STATUS, "HTTP $code without Location")
                    if (++redirects > MAX_REDIRECTS) throw ShuntException(ErrorCode.NETWORK, "Too many redirects")
                    url = URL(url, location)
                    continue
                }
                when (code) {
                    in 200..299 -> Unit
                    401, 403, 410 -> throw ShuntException(ErrorCode.LINK_EXPIRED, "HTTP $code")
                    else -> throw ShuntException(ErrorCode.HTTP_STATUS, "HTTP $code")
                }
                if (connection.contentLengthLong > Native.MAX_TORRENT_BYTES) {
                    throw ShuntException(ErrorCode.UNSUPPORTED, "Torrent file is too large")
                }
                copyLimited(connection, dest)
                return
            } catch (e: ShuntException) {
                throw e
            } catch (e: IOException) {
                throw ShuntException(ErrorCode.NETWORK, e.message ?: "Download failed", e)
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun copyLimited(connection: HttpURLConnection, dest: File) {
        var total = 0L
        connection.inputStream.use { input ->
            FileOutputStream(dest).use { out ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > Native.MAX_TORRENT_BYTES) {
                        throw ShuntException(ErrorCode.UNSUPPORTED, "Torrent file is too large")
                    }
                    out.write(buffer, 0, n)
                }
            }
        }
        if (total == 0L) throw ShuntException(ErrorCode.UNSUPPORTED, "Empty response")
    }

    private fun javaProxy(spec: ProxySpec): Proxy = when (spec.type) {
        ProxySpec.Type.HTTP -> Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(spec.host, spec.port))
        ProxySpec.Type.SOCKS4, ProxySpec.Type.SOCKS5 ->
            Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(spec.host, spec.port))
    }
}
