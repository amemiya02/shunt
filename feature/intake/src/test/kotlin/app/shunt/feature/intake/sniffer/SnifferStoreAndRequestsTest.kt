package app.shunt.feature.intake.sniffer

import app.shunt.model.DownloadTask
import app.shunt.model.RequestContext
import app.shunt.model.TaskKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureStoreTest {
    private fun resource(url: String, kind: ResourceKind = ResourceKind.VIDEO, fromDownload: Boolean = false, name: String = url.substringAfterLast('/')) =
        SniffedResource(
            id = 0,
            request = RequestContext(url),
            pageUrl = "https://example.com/page",
            kind = kind,
            fileName = name,
            host = "example.com",
            fromDownload = fromDownload,
        )

    @Test
    fun `new captures get ids and appear newest first`() {
        var now = 100L
        val store = CaptureStore(clock = { now++ })
        val a = store.add(resource("https://example.com/a.mp4"))!!
        val b = store.add(resource("https://example.com/b.mp4"))!!
        assertEquals(1L, a.id)
        assertEquals(2L, b.id)
        assertEquals(100L, a.capturedAt)
        assertEquals(listOf("b.mp4", "a.mp4"), store.items.value.map { it.fileName })
    }

    @Test
    fun `duplicates differing only by fragment are dropped`() {
        val store = CaptureStore()
        assertNotNull(store.add(resource("https://example.com/a.mp4")))
        assertNull(store.add(resource("https://example.com/a.mp4#t=30")))
        assertEquals(1, store.items.value.size)
    }

    @Test
    fun `a download listener hit upgrades an earlier capture and moves it to the front`() {
        val store = CaptureStore()
        val first = store.add(resource("https://example.com/a.mp4"))!!
        store.add(resource("https://example.com/b.mp4"))
        val upgraded = store.add(resource("https://example.com/a.mp4", fromDownload = true))
        assertEquals(first.id, upgraded!!.id)
        assertEquals(listOf("a.mp4", "b.mp4"), store.items.value.map { it.fileName })
        assertEquals(true, store.items.value.first().fromDownload)
        assertNull(store.add(resource("https://example.com/a.mp4", fromDownload = true)))
    }

    @Test
    fun `the store is bounded and evicts the oldest`() {
        val store = CaptureStore(capacity = 3)
        (1..5).forEach { store.add(resource("https://example.com/$it.mp4")) }
        assertEquals(listOf("5.mp4", "4.mp4", "3.mp4"), store.items.value.map { it.fileName })
    }

    @Test
    fun `clear empties the list`() {
        val store = CaptureStore()
        store.add(resource("https://example.com/a.mp4"))
        store.clear()
        assertEquals(emptyList<SniffedResource>(), store.items.value)
        assertNotNull(store.add(resource("https://example.com/a.mp4")))
    }

    @Test
    fun `refresh candidate prefers non-rejected captures matching the task`() {
        val task = DownloadTask(
            id = "t1",
            kind = TaskKind.HTTP,
            request = RequestContext("https://old.example.com/movie.mkv"),
            fileName = "movie.mkv",
            directory = "/storage/emulated/0/Download/Shunt",
        )
        val unrelated = resource("https://example.com/thumb.mp3", kind = ResourceKind.AUDIO).copy(id = 4)
        val sameExtension = resource("https://cdn.example.com/x/movie-new.mkv").copy(id = 3)
        val otherVideo = resource("https://cdn.example.com/x/trailer.mp4").copy(id = 2)
        val captures = listOf(unrelated, sameExtension, otherVideo)

        assertEquals(3L, LinkRefresher.candidate(task, captures, rejected = emptySet())?.id)
        assertEquals(2L, LinkRefresher.candidate(task, captures, rejected = setOf(3L))?.id)
        assertNull(LinkRefresher.candidate(task, captures, rejected = setOf(2L, 3L)))

        val download = resource("https://cdn.example.com/get?id=9", kind = ResourceKind.FILE, fromDownload = true, name = "get").copy(id = 5)
        assertEquals(5L, LinkRefresher.candidate(task, listOf(download) + captures, rejected = emptySet())?.id)
    }

    @Test
    fun `stream tasks match captures of the same stream kind`() {
        val task = DownloadTask(
            id = "t2",
            kind = TaskKind.HLS,
            request = RequestContext("https://old.example.com/master.m3u8"),
            fileName = "Keynote.mp4",
            directory = "/storage/emulated/0/Download/Shunt",
        )
        val playlist = resource("https://cdn.example.com/live/index.m3u8", kind = ResourceKind.HLS).copy(id = 7)
        val audio = resource("https://cdn.example.com/a.mp3", kind = ResourceKind.AUDIO).copy(id = 8)
        assertEquals(7L, LinkRefresher.candidate(task, listOf(audio, playlist), emptySet())?.id)
    }
}

class SnifferRequestsTest {
    @Test
    fun `browser-only headers are dropped and names canonicalised`() {
        val request = SnifferRequests.build(
            url = "https://cdn.example.com/a.mp4",
            requestHeaders = mapOf("range" to "bytes=0-", "accept-language" to "en", "IF-NONE-MATCH" to "\"x\"", "x-blank" to " "),
            cookie = null,
            pageUrl = null,
            userAgent = null,
        )
        assertEquals(mapOf("Accept-Language" to "en"), request.headers)
    }

    @Test
    fun `cookie, referer and user agent are filled in`() {
        val request = SnifferRequests.build(
            url = "https://cdn.example.com/a.mp4",
            requestHeaders = emptyMap(),
            cookie = "sid=1",
            pageUrl = "https://example.com/watch",
            userAgent = "Mozilla/5.0 Test",
        )
        assertEquals("sid=1", request.header("cookie"))
        assertEquals("https://example.com/watch", request.header("Referer"))
        assertEquals("Mozilla/5.0 Test", request.header("User-Agent"))
    }

    @Test
    fun `headers the page already sent win`() {
        val request = SnifferRequests.build(
            url = "https://cdn.example.com/a.mp4",
            requestHeaders = mapOf("referer" to "https://example.com/embed", "user-agent" to "Page UA"),
            cookie = "",
            pageUrl = "https://example.com/watch",
            userAgent = "WebView UA",
        )
        assertEquals("https://example.com/embed", request.header("Referer"))
        assertEquals("Page UA", request.header("User-Agent"))
        assertNull(request.header("Cookie"))
    }

    @Test
    fun `a page is not its own referer, and non-http pages are never referers`() {
        val self = SnifferRequests.build("https://example.com/a.pdf", emptyMap(), null, "https://example.com/a.pdf", null)
        assertNull(self.header("Referer"))
        val local = SnifferRequests.build("https://example.com/a.pdf", emptyMap(), null, "about:blank", null)
        assertNull(local.header("Referer"))
    }

    @Test
    fun `canonical header names`() {
        assertEquals("Sec-Fetch-Dest", SnifferRequests.canonical("sec-fetch-dest"))
        assertEquals("Etag", SnifferRequests.canonical("ETAG"))
    }
}

class SnifferUrlsTest {
    @Test
    fun `typed text becomes a page load, a magnet or a search`() {
        assertEquals(AddressInput.Load("https://example.com/x"), SnifferUrls.parse(" https://example.com/x "))
        assertEquals(AddressInput.Load("https://example.com"), SnifferUrls.parse("example.com"))
        assertEquals(AddressInput.Load("https://例子.测试/路径"), SnifferUrls.parse("例子.测试/路径"))
        assertEquals(AddressInput.Load("https://192.168.1.10:8080/files"), SnifferUrls.parse("192.168.1.10:8080/files"))
        assertEquals(AddressInput.Load("https://localhost:3000"), SnifferUrls.parse("localhost:3000"))
        assertEquals(AddressInput.Magnet("magnet:?xt=urn:btih:abc"), SnifferUrls.parse("magnet:?xt=urn:btih:abc"))
        assertEquals(AddressInput.Load(SnifferUrls.SEARCH_URL + "big+buck+bunny"), SnifferUrls.parse("big buck bunny"))
        assertEquals(AddressInput.Load(SnifferUrls.SEARCH_URL + "readme"), SnifferUrls.parse("readme"))
        assertNull(SnifferUrls.parse("   "))
    }
}
