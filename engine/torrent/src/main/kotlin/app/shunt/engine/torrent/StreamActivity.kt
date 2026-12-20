package app.shunt.engine.torrent

/**
 * Which tasks a player is reading through the stream server. Players open a new connection for every seek and
 * the stream server answers one request per connection, so a task stays active for [graceMs] after its last
 * stream closed; otherwise the gap between two requests would look like the end of playback.
 */
internal class StreamActivity(private val graceMs: Long, private val clock: () -> Long) {
    private val open = HashMap<String, Int>()
    private val lastClosed = HashMap<String, Long>()

    @Synchronized
    fun opened(taskId: String) {
        open[taskId] = (open[taskId] ?: 0) + 1
    }

    @Synchronized
    fun closed(taskId: String) {
        val left = (open[taskId] ?: return) - 1
        if (left > 0) open[taskId] = left else open.remove(taskId)
        lastClosed[taskId] = clock()
    }

    @Synchronized
    fun isActive(taskId: String): Boolean {
        if ((open[taskId] ?: 0) > 0) return true
        val closedAt = lastClosed[taskId] ?: return false
        if (clock() - closedAt < graceMs) return true
        lastClosed.remove(taskId)
        return false
    }
}
