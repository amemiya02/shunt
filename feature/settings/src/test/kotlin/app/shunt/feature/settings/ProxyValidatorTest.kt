package app.shunt.feature.settings

import app.shunt.feature.settings.ProxyCheck.Reason
import org.junit.Assert.assertEquals
import org.junit.Test

class ProxyValidatorTest {
    private fun valid(input: String) = (ProxyValidator.check(input) as ProxyCheck.Valid).normalized
    private fun reason(input: String) = (ProxyValidator.check(input) as ProxyCheck.Invalid).reason

    @Test
    fun `empty means a direct connection`() {
        assertEquals(ProxyCheck.Direct, ProxyValidator.check(""))
        assertEquals(ProxyCheck.Direct, ProxyValidator.check("   "))
    }

    @Test
    fun `supported proxies are normalised`() {
        assertEquals("socks5://127.0.0.1:1080", valid("socks5://127.0.0.1:1080"))
        assertEquals("http://proxy.example.com:8080", valid(" HTTP://Proxy.Example.com:8080/ "))
        assertEquals("socks5h://user:p@ss@gw.example.net:1080", valid("socks5h://user:p@ss@gw.example.net:1080"))
        assertEquals("https://[2001:db8::1]:443", valid("https://[2001:db8::1]:443"))
        assertEquals("socks4a://localhost:9050", valid("socks4a://localhost:9050"))
    }

    @Test
    fun `scheme problems`() {
        assertEquals(Reason.MISSING_SCHEME, reason("127.0.0.1:1080"))
        assertEquals(Reason.MISSING_SCHEME, reason("://127.0.0.1:1080"))
        assertEquals(Reason.UNSUPPORTED_SCHEME, reason("ftp://127.0.0.1:21"))
    }

    @Test
    fun `host problems`() {
        assertEquals(Reason.MISSING_HOST, reason("http://:8080"))
        assertEquals(Reason.INVALID_HOST, reason("http://300.1.1.1:8080"))
        assertEquals(Reason.INVALID_HOST, reason("http://bad_host:8080"))
        assertEquals(Reason.INVALID_HOST, reason("http://-lead.example.com:8080"))
        assertEquals(Reason.INVALID_HOST, reason("http://[::1:8080"))
        assertEquals(Reason.INVALID_HOST, reason("http://[zz]:8080"))
        assertEquals(Reason.INVALID_HOST, reason("http://@host:8080"))
    }

    @Test
    fun `port problems`() {
        assertEquals(Reason.MISSING_PORT, reason("socks5://127.0.0.1"))
        assertEquals(Reason.MISSING_PORT, reason("socks5://127.0.0.1:"))
        assertEquals(Reason.MISSING_PORT, reason("socks5://[::1]"))
        assertEquals(Reason.INVALID_PORT, reason("socks5://127.0.0.1:0"))
        assertEquals(Reason.INVALID_PORT, reason("socks5://127.0.0.1:65536"))
        assertEquals(Reason.INVALID_PORT, reason("socks5://127.0.0.1:+80"))
        assertEquals(Reason.INVALID_PORT, reason("socks5://127.0.0.1:http"))
    }

    @Test
    fun `paths are not part of a proxy address`() {
        assertEquals(Reason.UNEXPECTED_PATH, reason("http://proxy.example.com:8080/pac"))
        assertEquals(Reason.UNEXPECTED_PATH, reason("http://proxy.example.com:8080?x=1"))
    }
}
