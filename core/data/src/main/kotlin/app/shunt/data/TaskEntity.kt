package app.shunt.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One row per [app.shunt.model.DownloadTask]. Request headers are stored as an AES-GCM sealed blob
 * (see [HeaderCipher]); enums are stored by name so that reordering them never corrupts rows.
 * Entities are never compared, so the array field keeps identity equality.
 */
@Suppress("ArrayInDataClass")
@Entity(tableName = "tasks", indices = [Index(value = ["queueOrder"])])
data class TaskEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val url: String,
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val sealedHeaders: ByteArray?,
    val pageUrl: String?,
    val fileName: String,
    val directory: String,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val status: String,
    val errorCode: String?,
    val errorMessage: String?,
    val resumable: Boolean,
    val connections: Int,
    val wifiOnly: Boolean,
    val mimeType: String?,
    val etag: String?,
    val lastModified: String?,
    val expectedChecksum: String?,
    val actualChecksum: String?,
    val variantId: String?,
    /** Comma-separated indices; null = all files. */
    val selectedFiles: String?,
    val sequential: Boolean,
    val createdAt: Long,
    val completedAt: Long?,
    val queueOrder: Long,
)
