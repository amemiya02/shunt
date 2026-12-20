package app.shunt.data

import app.shunt.model.DownloadTask

/** Durable storage of task rows. Implementations must be safe to call from any coroutine. */
interface TaskStore {
    suspend fun loadAll(): List<DownloadTask>
    suspend fun upsert(task: DownloadTask)
    suspend fun upsertAll(tasks: List<DownloadTask>)

    /** Cheap progress-only write that leaves every other column untouched. */
    suspend fun updateProgress(id: String, downloadedBytes: Long, totalBytes: Long)
    suspend fun delete(id: String)
}
