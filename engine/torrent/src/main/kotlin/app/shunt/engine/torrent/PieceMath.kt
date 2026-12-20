package app.shunt.engine.torrent

/** Pure piece arithmetic for snapshots and the stream server. Offsets are in torrent byte space. */
internal object PieceMath {
    const val MAX_BITMAP = 512
    private const val WINDOW_TARGET_BYTES = 8L * 1024 * 1024
    private const val WINDOW_MIN_PIECES = 4
    private const val WINDOW_MAX_PIECES = 32

    fun pieceAt(fileOffset: Long, position: Long, pieceLength: Int): Int =
        ((fileOffset + position) / pieceLength).toInt()

    /** Pieces covering bytes [start, endInclusive] of a file that begins at [fileOffset]. */
    fun pieceSpan(fileOffset: Long, start: Long, endInclusive: Long, pieceLength: Int): IntRange {
        require(pieceLength > 0 && start >= 0 && endInclusive >= start)
        return pieceAt(fileOffset, start, pieceLength)..pieceAt(fileOffset, endInclusive, pieceLength)
    }

    /** Exclusive file position at which [piece] ends, for a file that begins at [fileOffset]. */
    fun pieceEndInFile(fileOffset: Long, piece: Int, pieceLength: Int): Long =
        (piece.toLong() + 1) * pieceLength - fileOffset

    /** Pieces to keep prioritised ahead of the reader: ~8 MiB, at least 4 and at most 32 pieces. */
    fun windowSize(pieceLength: Int): Int {
        require(pieceLength > 0)
        val pieces = (WINDOW_TARGET_BYTES + pieceLength - 1) / pieceLength
        return pieces.coerceIn(WINDOW_MIN_PIECES.toLong(), WINDOW_MAX_PIECES.toLong()).toInt()
    }

    /** The window that starts at the piece being read, clipped to the last piece the request needs. */
    fun window(currentPiece: Int, lastPiece: Int, size: Int): IntRange =
        currentPiece..minOf(lastPiece, currentPiece + size - 1)

    /**
     * Shrinks a piece bitmap to at most [max] buckets. A bucket is set only when every piece in it is present,
     * so the bar never claims data that is missing.
     */
    fun downsample(have: BooleanArray, max: Int = MAX_BITMAP): BooleanArray {
        require(max > 0)
        val n = have.size
        if (n <= max) return have.copyOf()
        val out = BooleanArray(max)
        for (bucket in 0 until max) {
            val from = (bucket.toLong() * n / max).toInt()
            val to = ((bucket + 1).toLong() * n / max).toInt()
            var all = true
            for (i in from until to) {
                if (!have[i]) {
                    all = false
                    break
                }
            }
            out[bucket] = all
        }
        return out
    }
}
