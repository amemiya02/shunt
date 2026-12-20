package app.shunt.system.core

import app.shunt.engine.DownloadEngine
import app.shunt.model.DownloadTask
import app.shunt.model.Links
import app.shunt.model.TaskKind

/** Picks the engine for a link: the engine whose [DownloadEngine.kinds] match the link's type wins. */
class EngineRouter(private val engines: List<DownloadEngine>) {
    fun preferredKind(url: String): TaskKind = when {
        Links.isMagnet(url) || Links.isTorrentFile(url) -> TaskKind.TORRENT
        Links.isHls(url) -> TaskKind.HLS
        Links.isDash(url) -> TaskKind.DASH
        else -> TaskKind.HTTP
    }

    fun forUrl(url: String): DownloadEngine? {
        val kind = preferredKind(url)
        return engines.firstOrNull { kind in it.kinds && it.accepts(url) } ?: engines.firstOrNull { it.accepts(url) }
    }

    fun forKind(kind: TaskKind, url: String): DownloadEngine? =
        engines.firstOrNull { kind in it.kinds && it.accepts(url) } ?: engines.firstOrNull { kind in it.kinds }

    fun forTask(task: DownloadTask): DownloadEngine? = forKind(task.kind, task.request.url)
}
