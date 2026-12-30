package us.voidpoint.arqs.chat.files

/** TACR's own limit: the adapter calls `Capacity.maxObjectLength`, so its formula is never copied. */
fun interface ChunkedCapacity {
    fun maxObjectLength(frameBudget: Long, chunkSize: Long): Long
}

/** How files are cut into frames on this pair of devices. */
data class ChunkPlan(val frameBudget: Long, val chunkSize: Long, val limit: FileLimit)

/** Frame budget of one packet: the largest payload less the file frame header. */
fun FileLimits.frameBudget(): Long =
    maxOf(0L, minOf(maxPacketPayload(), memoryPayloadBytes) - TACR_FRAME_HEADER_BYTES)

/**
 * The chunked-transfer limit. [peerFrameBudget] is what the receiver accepts, once known.
 * [destinationFree] and [sourceCopyFree] are what may still be written without using the reserve
 * (null when not known, or when no source copy is made). Null when no frame can hold a chunk.
 */
fun FileLimits.chunkPlan(
    capacity: ChunkedCapacity,
    peerFrameBudget: Long? = null,
    destinationFree: Long? = null,
    sourceCopyFree: Long? = null,
): ChunkPlan? {
    val own = frameBudget()
    val budget = if (peerFrameBudget != null) minOf(own, peerFrameBudget) else own
    val chunk = budget - TACR_CHUNK_OVERHEAD
    if (chunk <= 0) return null
    val protocol = capacity.maxObjectLength(budget, chunk)
    val memoryBound = memoryPayloadBytes < maxPacketPayload() ||
        (peerFrameBudget != null && peerFrameBudget < own)
    var limit = FileLimit(protocol, if (memoryBound) LimitCause.Memory else LimitCause.PacketLimit)
    val storage = listOfNotNull(
        destinationFree?.let { largestStorable(it, chunk) },
        sourceCopyFree?.let { maxOf(0L, it) },
    ).minOrNull()
    if (storage != null && storage < limit.bytes) limit = FileLimit(storage, LimitCause.Storage)
    return ChunkPlan(budget, chunk, limit)
}

/** Space a file of [size] takes on the receiver: the file, transfer state and replay records. */
fun storageNeeded(size: Long, chunkSize: Long): Long {
    require(size >= 0 && chunkSize > 0)
    val chunks = size / chunkSize + if (size % chunkSize > 0) 1 else 0
    val extra = saturatingMultiply(chunks, STATE_BYTES_PER_CHUNK)
    return if (size > Long.MAX_VALUE - extra) Long.MAX_VALUE else size + extra
}

/** The largest file whose [storageNeeded] fits in [free]. */
fun largestStorable(free: Long, chunkSize: Long): Long {
    var low = 0L
    var high = maxOf(0L, free)
    while (low < high) {
        val middle = low + (high - low - 1) / 2 + 1
        if (storageNeeded(middle, chunkSize) <= free) low = middle else high = middle - 1
    }
    return low
}

/**
 * Chunks outstanding per receiving device: what the sender may send in a quarter of its window, and
 * no more than two inbox batches, so that requests stay ahead of arrivals.
 */
fun chunkWindow(fileSends: Int, inboxBatch: Int): Int = maxOf(2, minOf(fileSends / 4, inboxBatch * 2))

/** The least that is kept asked for, about 3 MB whatever the chunk size. */
fun leastQueued(chunkSize: Long): Int = chunksIn(3_200_000, chunkSize).coerceIn(2, 16)

/** The first request, while the speed of the link is unknown: a text may have to wait behind all of it. */
fun firstQueued(chunkSize: Long): Int = maxOf(leastQueued(chunkSize), chunksIn(24_000_000, chunkSize))

private fun chunksIn(bytes: Long, chunkSize: Long): Int =
    (bytes / maxOf(1, chunkSize)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

private fun saturatingMultiply(a: Long, b: Long): Long = if (a > Long.MAX_VALUE / b) Long.MAX_VALUE else a * b

/** Kind and length header of a TACR file frame (design section 4: `B = Pmax - 6`). */
const val TACR_FRAME_HEADER_BYTES = 6L
const val TACR_CHUNK_OVERHEAD = 36L
/** An estimate (replay record about 300 bytes, TACR state); to be measured in C1a. */
const val STATE_BYTES_PER_CHUNK = 400L
