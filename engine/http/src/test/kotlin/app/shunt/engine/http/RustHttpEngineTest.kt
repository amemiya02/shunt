package app.shunt.engine.http

import app.shunt.engine.http.ffi.NativeErrorCode
import app.shunt.engine.http.ffi.NativeProbeResult
import app.shunt.engine.http.ffi.NativeRequest
import app.shunt.engine.http.ffi.NativeTaskKind
import app.shunt.model.ErrorCode
import app.shunt.model.RequestContext
import app.shunt.model.TaskKind
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Host JVM tests; they must not touch the native library, which only exists for Android ABIs. */
class RustHttpEngineTest {

    @Test
    fun errorCodesMapOneToOne() {
        val mapped = NativeErrorCode.entries.map { it.toModel() }
        assertEquals(ErrorCode.entries.toSet(), mapped.toSet())
        NativeErrorCode.entries.forEach { assertEquals(it.name, it.toModel().name) }
    }

    @Test
    fun acceptsOnlyHttpUrls() {
        val engine = RustHttpEngine()
        assertEquals(setOf(TaskKind.HTTP, TaskKind.HLS, TaskKind.DASH), engine.kinds)
        assertTrue(engine.accepts("https://example.com/a.zip"))
        assertTrue(engine.accepts("HTTP://example.com/live.m3u8"))
        assertFalse(engine.accepts("magnet:?xt=urn:btih:abc"))
        assertFalse(engine.accepts("ftp://example.com/a"))
        assertFalse(engine.accepts("https://"))
    }

    @Test
    fun probeKeepsTheOriginalRequestAfterARedirect() {
        val original = RequestContext(
            url = "https://site.example/get?id=7",
            headers = mapOf("Cookie" to "session=1", "Authorization" to "Bearer t"),
        )
        val native = NativeProbeResult(
            kind = NativeTaskKind.HTTP,
            request = NativeRequest(url = "https://cdn.example/file.bin?sig=abc", headers = emptyMap()),
            fileName = "file.bin",
            totalBytes = 42,
            resumable = true,
            mimeType = null,
            etag = null,
            lastModified = null,
            variants = emptyList(),
        )
        val result = native.toModel(original)
        assertEquals(original, result.request)
        assertEquals("file.bin", result.fileName)
        assertEquals(42L, result.totalBytes)
    }

    @Test
    fun idleEngineDoesNotLoadNativeCode() = runTest {
        val engine = RustHttpEngine()
        assertTrue(engine.snapshots().isEmpty())
        engine.pause("missing")
        engine.flush()
    }
}
