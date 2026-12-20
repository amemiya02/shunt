package app.shunt.engine.torrent

import app.shunt.engine.EngineConfig
import org.libtorrent4j.swig.alert
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.settings_pack.bool_types
import org.libtorrent4j.swig.settings_pack.int_types
import org.libtorrent4j.swig.settings_pack.string_types
import java.net.URI

internal data class ProxySpec(
    val type: Type,
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
) {
    enum class Type { SOCKS5, SOCKS4, HTTP }

    companion object {
        /** `socks5://[user:pass@]host:port`, `socks4://…` or `http://…`; null for empty or unparseable input. */
        fun parse(value: String): ProxySpec? {
            val trimmed = value.trim()
            if (trimmed.isEmpty()) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val type = when (uri.scheme?.lowercase()) {
                "socks5", "socks5h", "socks" -> Type.SOCKS5
                "socks4", "socks4a" -> Type.SOCKS4
                "http", "https" -> Type.HTTP
                else -> return null
            }
            val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.takeIf { it.isNotBlank() } ?: return null
            val port = when {
                uri.port in 1..65535 -> uri.port
                uri.port == -1 -> if (type == Type.HTTP) 8080 else 1080
                else -> return null
            }
            val userInfo = uri.rawUserInfo?.let { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }
            val user = userInfo?.substringBefore(':')?.takeIf { it.isNotEmpty() }
            val pass = userInfo?.takeIf { it.contains(':') }?.substringAfter(':')
            return ProxySpec(type, host, port, user, pass)
        }
    }
}

internal object SessionSettings {
    const val DEFAULT_LISTEN = "0.0.0.0:6881,[::]:6881"

    private const val DHT_BOOTSTRAP =
        "dht.libtorrent.org:25401,router.bittorrent.com:6881,router.utorrent.com:6881,dht.transmissionbt.com:6881"

    /** Per-torrent peer connections; halved while the device is hot. */
    fun perTorrentConnections(config: EngineConfig): Int {
        val base = config.torrentMaxConnections.coerceIn(4, 500)
        return if (config.thermalThrottle) (base / 2).coerceAtLeast(2) else base
    }

    fun globalConnections(config: EngineConfig): Int = perTorrentConnections(config) * 3

    fun rateLimit(bytesPerSecond: Long): Int = bytesPerSecond.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    fun resumeIntervalMs(config: EngineConfig): Long = if (config.thermalThrottle) 60_000 else 30_000

    fun alertMask(): Int = alert.error_notification
        .or_(alert.status_notification)
        .or_(alert.storage_notification)
        .or_(alert.piece_progress_notification)
        .to_int()

    fun build(config: EngineConfig, listenInterfaces: String): settings_pack {
        val sp = settings_pack()
        sp.set_str(string_types.listen_interfaces.swigValue(), listenInterfaces)
        sp.set_int(int_types.alert_mask.swigValue(), alertMask())

        val global = globalConnections(config)
        sp.set_int(int_types.connections_limit.swigValue(), global)
        sp.set_int(int_types.unchoke_slots_limit.swigValue(), if (config.thermalThrottle) 4 else 8)
        sp.set_int(int_types.active_downloads.swigValue(), 3)
        sp.set_int(int_types.active_seeds.swigValue(), 3)
        sp.set_int(int_types.active_checking.swigValue(), 1)
        sp.set_int(int_types.active_limit.swigValue(), 8)
        sp.set_int(int_types.active_dht_limit.swigValue(), 8)
        sp.set_int(int_types.active_tracker_limit.swigValue(), 16)
        sp.set_int(int_types.max_peerlist_size.swigValue(), 1000)
        sp.set_int(int_types.max_paused_peerlist_size.swigValue(), 200)

        sp.set_bool(bool_types.enable_outgoing_utp.swigValue(), true)
        sp.set_bool(bool_types.enable_incoming_utp.swigValue(), true)
        sp.set_bool(bool_types.enable_outgoing_tcp.swigValue(), true)
        sp.set_bool(bool_types.enable_incoming_tcp.swigValue(), true)

        sp.set_int(int_types.out_enc_policy.swigValue(), settings_pack.enc_policy.pe_enabled.swigValue())
        sp.set_int(int_types.in_enc_policy.swigValue(), settings_pack.enc_policy.pe_enabled.swigValue())
        sp.set_int(int_types.allowed_enc_level.swigValue(), settings_pack.enc_level.pe_both.swigValue())
        sp.set_bool(bool_types.prefer_rc4.swigValue(), false)

        sp.set_bool(bool_types.enable_dht.swigValue(), config.torrentDht)
        sp.set_str(string_types.dht_bootstrap_nodes.swigValue(), DHT_BOOTSTRAP)
        sp.set_bool(bool_types.enable_lsd.swigValue(), false)
        sp.set_bool(bool_types.enable_upnp.swigValue(), true)
        sp.set_bool(bool_types.enable_natpmp.swigValue(), true)
        // Netlink route sockets are restricted for apps on recent Android releases.
        sp.set_bool(bool_types.enable_ip_notifier.swigValue(), false)

        sp.set_int(int_types.download_rate_limit.swigValue(), rateLimit(config.maxDownloadBps))
        sp.set_int(int_types.upload_rate_limit.swigValue(), rateLimit(config.maxUploadBps))

        // Bounded buffers: the defaults are sized for desktops and servers.
        sp.set_int(int_types.send_buffer_watermark.swigValue(), 256 * 1024)
        sp.set_int(int_types.send_buffer_low_watermark.swigValue(), 16 * 1024)
        sp.set_int(int_types.send_buffer_watermark_factor.swigValue(), 50)
        sp.set_int(int_types.max_queued_disk_bytes.swigValue(), 1024 * 1024)
        sp.set_int(int_types.max_peer_recv_buffer_size.swigValue(), 1024 * 1024)
        sp.set_int(int_types.checking_mem_usage.swigValue(), 64)
        sp.set_int(int_types.file_pool_size.swigValue(), 16)
        sp.set_int(int_types.aio_threads.swigValue(), 2)
        sp.set_int(int_types.hashing_threads.swigValue(), 1)
        sp.set_int(int_types.max_metadata_size.swigValue(), 4 * 1024 * 1024)
        sp.set_int(int_types.stop_tracker_timeout.swigValue(), 2)

        applyProxy(sp, ProxySpec.parse(config.proxy))
        return sp
    }

    private fun applyProxy(sp: settings_pack, proxy: ProxySpec?) {
        val type = when {
            proxy == null -> settings_pack.proxy_type_t.none
            proxy.type == ProxySpec.Type.SOCKS4 -> settings_pack.proxy_type_t.socks4
            proxy.type == ProxySpec.Type.SOCKS5 && proxy.username != null -> settings_pack.proxy_type_t.socks5_pw
            proxy.type == ProxySpec.Type.SOCKS5 -> settings_pack.proxy_type_t.socks5
            proxy.username != null -> settings_pack.proxy_type_t.http_pw
            else -> settings_pack.proxy_type_t.http
        }
        sp.set_int(int_types.proxy_type.swigValue(), type.swigValue())
        sp.set_str(string_types.proxy_hostname.swigValue(), proxy?.host.orEmpty())
        sp.set_int(int_types.proxy_port.swigValue(), proxy?.port ?: 0)
        sp.set_str(string_types.proxy_username.swigValue(), proxy?.username.orEmpty())
        sp.set_str(string_types.proxy_password.swigValue(), proxy?.password.orEmpty())
        sp.set_bool(bool_types.proxy_peer_connections.swigValue(), proxy != null)
        sp.set_bool(bool_types.proxy_tracker_connections.swigValue(), proxy != null)
        sp.set_bool(bool_types.proxy_hostnames.swigValue(), proxy != null)
    }
}
