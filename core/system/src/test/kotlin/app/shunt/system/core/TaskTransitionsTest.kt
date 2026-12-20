package app.shunt.system.core

import app.shunt.model.DownloadTask
import app.shunt.model.ErrorCode
import app.shunt.model.RequestContext
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskTransitionsTest {
    private fun task(status: TaskStatus, kind: TaskKind = TaskKind.HTTP, completedAt: Long? = null, errorCode: ErrorCode? = null) =
        DownloadTask(
            id = "t", kind = kind, request = RequestContext("https://example.com/f"), fileName = "f.zip", directory = "/dl",
            status = status, completedAt = completedAt, errorCode = errorCode,
        )

    @Test
    fun failureOfRunningTaskIsRecorded() {
        val next = TaskTransitions.onFailed(task(TaskStatus.RUNNING), ErrorCode.HTTP_STATUS, "HTTP 500", networkAllows = true)!!
        assertEquals(TaskStatus.FAILED, next.status)
        assertEquals(ErrorCode.HTTP_STATUS, next.errorCode)
        assertEquals("HTTP 500", next.errorMessage)
    }

    @Test
    fun networkFailureWithoutNetworkWaitsInsteadOfFailing() {
        val next = TaskTransitions.onFailed(task(TaskStatus.RUNNING), ErrorCode.NETWORK, "reset", networkAllows = false)!!
        assertEquals(TaskStatus.WAITING_NETWORK, next.status)
        assertNull(next.errorCode)
        val failed = TaskTransitions.onFailed(task(TaskStatus.RUNNING), ErrorCode.NETWORK, "reset", networkAllows = true)!!
        assertEquals(TaskStatus.FAILED, failed.status)
    }

    @Test
    fun failuresOfTasksThatAreNoLongerRunningAreIgnored() {
        assertNull(TaskTransitions.onFailed(task(TaskStatus.PAUSED), ErrorCode.IO, "x", true))
        assertNull(TaskTransitions.onFailed(task(TaskStatus.QUEUED), ErrorCode.IO, "x", true))
    }

    @Test
    fun expiredLinkMovesRunningTaskToNeedsRefresh() {
        val next = TaskTransitions.onNeedsRefresh(task(TaskStatus.RUNNING), "expired")!!
        assertEquals(TaskStatus.NEEDS_REFRESH, next.status)
        assertEquals(ErrorCode.LINK_EXPIRED, next.errorCode)
        assertNull(TaskTransitions.onNeedsRefresh(task(TaskStatus.PAUSED), "expired"))
    }

    @Test
    fun metadataUpdatesSizeAndSanitisedName() {
        val next = TaskTransitions.onMetadata(task(TaskStatus.RUNNING), 1234, "a/b:c.iso")!!
        assertEquals(1234, next.totalBytes)
        assertEquals("a_b_c.iso", next.fileName)
        assertNull(TaskTransitions.onMetadata(next, -1, null))
    }

    @Test
    fun torrentMetadataNameIsTheEnginesRootVerbatim() {
        val torrent = task(TaskStatus.RUNNING, TaskKind.TORRENT)
        val next = TaskTransitions.onMetadata(torrent, 10, "Show: S01 <1080p>?")!!
        assertEquals("Show: S01 <1080p>?", next.fileName)
        // Nothing that could leave the save directory is taken over.
        assertEquals("f.zip", TaskTransitions.onMetadata(torrent, 10, "../etc")!!.fileName)
        assertEquals("f.zip", TaskTransitions.onMetadata(torrent, 10, "..")!!.fileName)
        assertNull(TaskTransitions.torrentRoot("a/b"))
        assertEquals("名字 (2020)", TaskTransitions.torrentRoot("名字 (2020)"))
    }

    @Test
    fun completionIsAcceptedOnceAndNotForRestartedSeeds() {
        assertTrue(TaskTransitions.acceptsCompletion(task(TaskStatus.RUNNING)))
        assertTrue(TaskTransitions.acceptsCompletion(task(TaskStatus.PAUSED)))
        assertFalse(TaskTransitions.acceptsCompletion(task(TaskStatus.POSTPROCESSING)))
        assertFalse(TaskTransitions.acceptsCompletion(task(TaskStatus.COMPLETED, completedAt = 1)))
        assertFalse(TaskTransitions.acceptsCompletion(task(TaskStatus.SEEDING, TaskKind.TORRENT, completedAt = 1)))
    }

    @Test
    fun completedStatusSeedsOnlyTorrents() {
        assertEquals(TaskStatus.SEEDING, TaskTransitions.completedStatus(task(TaskStatus.RUNNING, TaskKind.TORRENT), seed = true))
        assertEquals(TaskStatus.COMPLETED, TaskTransitions.completedStatus(task(TaskStatus.RUNNING, TaskKind.TORRENT), seed = false))
        assertEquals(TaskStatus.COMPLETED, TaskTransitions.completedStatus(task(TaskStatus.RUNNING, TaskKind.HTTP), seed = true))
    }

    @Test
    fun resumeTargets() {
        assertEquals(TaskStatus.QUEUED, TaskTransitions.resumeTarget(task(TaskStatus.PAUSED)))
        assertEquals(TaskStatus.QUEUED, TaskTransitions.resumeTarget(task(TaskStatus.FAILED)))
        assertEquals(TaskStatus.QUEUED, TaskTransitions.resumeTarget(task(TaskStatus.NEEDS_REFRESH)))
        assertEquals(TaskStatus.SEEDING, TaskTransitions.resumeTarget(task(TaskStatus.PAUSED, TaskKind.TORRENT, completedAt = 9)))
        assertNull(TaskTransitions.resumeTarget(task(TaskStatus.RUNNING)))
        assertNull(TaskTransitions.resumeTarget(task(TaskStatus.COMPLETED)))
    }

    @Test
    fun pauseTargets() {
        assertEquals(TaskStatus.PAUSED, TaskTransitions.pauseTarget(task(TaskStatus.RUNNING)))
        assertEquals(TaskStatus.PAUSED, TaskTransitions.pauseTarget(task(TaskStatus.QUEUED)))
        assertEquals(TaskStatus.PAUSED, TaskTransitions.pauseTarget(task(TaskStatus.SEEDING, TaskKind.TORRENT)))
        assertNull(TaskTransitions.pauseTarget(task(TaskStatus.POSTPROCESSING)))
        assertNull(TaskTransitions.pauseTarget(task(TaskStatus.COMPLETED)))
    }

    @Test
    fun checksumMismatchRestartsAndIsSkippedByResumeAll() {
        val bad = task(TaskStatus.FAILED, errorCode = ErrorCode.CHECKSUM_MISMATCH)
        assertTrue(TaskTransitions.restartsFromScratch(bad))
        assertFalse(TaskTransitions.resumableByResumeAll(bad))
        assertTrue(TaskTransitions.resumableByResumeAll(task(TaskStatus.FAILED, errorCode = ErrorCode.NETWORK)))
        assertTrue(TaskTransitions.resumableByResumeAll(task(TaskStatus.PAUSED)))
        assertFalse(TaskTransitions.resumableByResumeAll(task(TaskStatus.NEEDS_REFRESH)))
    }
}
