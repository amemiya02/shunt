package app.shunt.data

import android.content.Context
import app.shunt.model.DownloadTask
import app.shunt.model.ErrorCode
import app.shunt.model.RequestContext
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Maps [DownloadTask] to [TaskEntity] and back. Sealing goes through the Keystore (a binder call), so the
 * last sealed blob of each task is cached and reused while its headers and the key stay the same.
 *
 * When the cipher regenerates its key, every row whose headers are still known in plaintext is sealed again,
 * so only headers that were already undecryptable are lost.
 */
class TaskRepository(
    private val dao: TaskDao,
    private val cipher: HeaderCipher,
) : TaskStore {
    private class Sealed(val headers: Map<String, String>, val blob: ByteArray?, val keyGeneration: Int)

    private val sealedCache = ConcurrentHashMap<String, Sealed>()
    private val writes = Mutex()
    private var sealedGeneration = cipher.keyGeneration

    fun observeAll(): Flow<List<DownloadTask>> =
        dao.observeAll().map { rows -> rows.map(::toModel) }.flowOn(Dispatchers.Default)

    override suspend fun loadAll(): List<DownloadTask> {
        val rows = dao.getAll()
        return withContext(Dispatchers.Default) { rows.map(::toModel) }
    }

    override suspend fun upsert(task: DownloadTask) = writes.withLock {
        val entity = withContext(Dispatchers.Default) { toEntity(task) }
        dao.upsert(entity)
        resealIfKeyChanged()
    }

    override suspend fun upsertAll(tasks: List<DownloadTask>) {
        if (tasks.isEmpty()) return
        writes.withLock {
            val entities = withContext(Dispatchers.Default) { tasks.map(::toEntity) }
            dao.upsertAll(entities)
            resealIfKeyChanged()
        }
    }

    /** Call with [writes] held. */
    private suspend fun resealIfKeyChanged() {
        val generation = cipher.keyGeneration
        if (generation == sealedGeneration) return
        sealedGeneration = generation
        for ((id, sealed) in sealedCache.entries.toList()) {
            if (sealed.keyGeneration == generation || sealed.headers.isEmpty()) continue
            val fresh = withContext(Dispatchers.Default) {
                val (blob, sealedUnder) = cipher.sealTracked(sealed.headers)
                Sealed(sealed.headers, blob, sealedUnder)
            }
            if (sealedCache.replace(id, sealed, fresh)) dao.updateSealedHeaders(id, fresh.blob)
        }
    }

    override suspend fun updateProgress(id: String, downloadedBytes: Long, totalBytes: Long) =
        dao.updateProgress(id, downloadedBytes, totalBytes)

    override suspend fun delete(id: String) = writes.withLock {
        sealedCache.remove(id)
        dao.delete(id)
    }

    companion object {
        /** Opens (lazily) the app database and returns its task store. */
        fun create(context: Context): TaskRepository =
            TaskRepository(ShuntDatabase.create(context).taskDao(), HeaderCipher(context))
    }

    private fun toEntity(task: DownloadTask): TaskEntity {
        val headers = task.request.headers
        val cached = sealedCache[task.id]
        val blob = if (cached != null && cached.headers == headers && cached.keyGeneration == cipher.keyGeneration) {
            cached.blob
        } else {
            val (sealed, generation) = cipher.sealTracked(headers)
            sealedCache[task.id] = Sealed(headers, sealed, generation)
            sealed
        }
        return TaskEntity(
            id = task.id,
            kind = task.kind.name,
            url = task.request.url,
            sealedHeaders = blob,
            pageUrl = task.pageUrl,
            fileName = task.fileName,
            directory = task.directory,
            totalBytes = task.totalBytes,
            downloadedBytes = task.downloadedBytes,
            status = task.status.name,
            errorCode = task.errorCode?.name,
            errorMessage = task.errorMessage,
            resumable = task.resumable,
            connections = task.connections,
            wifiOnly = task.wifiOnly,
            mimeType = task.mimeType,
            etag = task.etag,
            lastModified = task.lastModified,
            expectedChecksum = task.expectedChecksum,
            actualChecksum = task.actualChecksum,
            variantId = task.variantId,
            selectedFiles = task.selectedFiles?.joinToString(","),
            sequential = task.sequential,
            createdAt = task.createdAt,
            completedAt = task.completedAt,
            queueOrder = task.queueOrder,
        )
    }

    private fun toModel(row: TaskEntity): DownloadTask {
        val cached = sealedCache[row.id]
        val headers = if (cached != null && cached.blob.contentEqualsNullable(row.sealedHeaders)) {
            cached.headers
        } else {
            val generation = cipher.keyGeneration
            cipher.open(row.sealedHeaders).also { sealedCache[row.id] = Sealed(it, row.sealedHeaders, generation) }
        }
        val status = enumOrNull<TaskStatus>(row.status) ?: TaskStatus.FAILED
        return DownloadTask(
            id = row.id,
            kind = enumOrNull<TaskKind>(row.kind) ?: TaskKind.HTTP,
            request = RequestContext(row.url, headers),
            pageUrl = row.pageUrl,
            fileName = row.fileName,
            directory = row.directory,
            totalBytes = row.totalBytes,
            downloadedBytes = row.downloadedBytes,
            status = status,
            errorCode = row.errorCode?.let { enumOrNull<ErrorCode>(it) ?: ErrorCode.UNKNOWN },
            errorMessage = row.errorMessage,
            resumable = row.resumable,
            connections = row.connections,
            wifiOnly = row.wifiOnly,
            mimeType = row.mimeType,
            etag = row.etag,
            lastModified = row.lastModified,
            expectedChecksum = row.expectedChecksum,
            actualChecksum = row.actualChecksum,
            variantId = row.variantId,
            selectedFiles = row.selectedFiles?.split(',')?.mapNotNull { it.trim().toIntOrNull() },
            sequential = row.sequential,
            createdAt = row.createdAt,
            completedAt = row.completedAt,
            queueOrder = row.queueOrder,
        )
    }

    private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean =
        if (this == null) other == null else other != null && contentEquals(other)

    private inline fun <reified E : Enum<E>> enumOrNull(name: String): E? =
        enumValues<E>().firstOrNull { it.name == name }
}
