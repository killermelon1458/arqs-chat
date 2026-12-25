// Standalone TACR V1 check: two engines in one process, no server and no ARQS Chat code.
// Usage: transfer <dir> <bytes> <haltAfterChunks|0> | resume <dir> | poll-loss <dir>
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlin.system.exitProcess
import tacr.store.DirectoryStorage
import tacr.store.FileStateStore
import tacr.v1.*

private const val BUDGET = 196_059L
private const val CHUNK = 131_072L

private class Side(root: File, sources: File) {
    val engine = TacrEngine.open(FileStateStore(File(root, "state")), DirectoryStorage(sources, File(root, "objects")))
}

private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun generate(file: File, bytes: Long) {
    val random = java.util.Random(7)
    val block = ByteArray(1 shl 16)
    file.outputStream().use { out ->
        var left = bytes
        while (left > 0) { random.nextBytes(block); val n = minOf(left, block.size.toLong()).toInt(); out.write(block, 0, n); left -= n }
    }
}

/** Moves frames between the engines until the receiver is CONFIRMED, halting the process if asked. */
private fun pump(dir: File, sender: Side, receiver: Side, key: TransferKey, haltAfter: Int): Int {
    val receiverKey = TransferKey("sender", key.transferId)
    var dataFrames = 0
    var round = 0
    while (receiver.engine.status(receiverKey)?.phase != Phase.CONFIRMED) {
        check(++round < 1_000_000) { "did not complete: ${receiver.engine.status(receiverKey)} ${sender.engine.status(key)}" }
        sender.engine.work(); receiver.engine.work()
        repeat(4) {
            sender.engine.poll("receiver")?.let { out ->
                if (out.type == MessageType.DATA) dataFrames++
                for (event in receiver.engine.receive("sender", out.frame).events) {
                    if (event is TacrEvent.OfferReceived) {
                        check(receiver.engine.accept(event.offer, "received.bin") is AcceptResult.Accepted)
                    }
                }
            }
        }
        repeat(4) { receiver.engine.poll("sender")?.let { sender.engine.receive("receiver", it.frame) } }
        val status = receiver.engine.status(receiverKey)
        if (haltAfter > 0 && status != null && status.validatedCount >= haltAfter) {
            println("halting with ${status.validatedCount}/${status.chunkCount} chunks validated, $dataFrames data frames sent")
            System.out.flush()
            Runtime.getRuntime().halt(137) // no close(), no finalizers: what a killed process leaves behind
        }
        // The application owns retries; reassert outstanding obligations now and then.
        if (round % 50 == 0) { sender.engine.retry(key); receiver.engine.retry(receiverKey) }
    }
    return dataFrames
}

private fun sides(dir: File) = Side(File(dir, "sender"), File(dir, "src")) to Side(File(dir, "receiver"), File(dir, "src"))

fun main(args: Array<String>) {
    val mode = args[0]
    val dir = File(args[1]).apply { mkdirs() }
    val source = File(dir, "src/source.bin")
    val start = System.nanoTime()
    fun seconds() = "%.1f".format((System.nanoTime() - start) / 1e9)
    when (mode) {
        "transfer", "poll-loss" -> {
            source.parentFile!!.mkdirs()
            generate(source, if (mode == "transfer") args[2].toLong() else 4L * CHUNK)
            val (sender, receiver) = sides(dir)
            val key = (sender.engine.send("receiver", "source.bin", CHUNK, BUDGET) as SendResult.Created).key
            File(dir, "transfer-id").writeBytes(key.transferId.toByteArray())
            println("source sha256 ${sha256(source)}")
            if (mode == "poll-loss") {
                while (sender.engine.status(key)!!.phase == Phase.PREPARING) sender.engine.work()
                val manifest = sender.engine.poll("receiver")!!
                val offer = receiver.engine.receive("sender", manifest.frame).events
                    .filterIsInstance<TacrEvent.OfferReceived>().single().offer
                check(receiver.engine.accept(offer, "received.bin") is AcceptResult.Accepted)
                sender.engine.receive("receiver", receiver.engine.poll("sender")!!.frame)
                RandomAccessFile(source, "rw").use { it.setLength(1) } // the source changes under the sender
                val out = sender.engine.poll("receiver")
                val status = sender.engine.status(key)!!
                println("poll() returned ${out?.type}; status is now ${status.phase}/${status.reason}")
                val work = sender.engine.work()
                println("events from the next work(): ${work.events}")
                return
            }
            println("chunks ${sender.engine.status(key)!!.chunkCount}")
            val frames = pump(dir, sender, receiver, key, args[3].toInt())
            report(dir, source, frames, seconds())
        }
        "resume" -> {
            val (sender, receiver) = sides(dir)
            val key = TransferKey("receiver", TransferId(File(dir, "transfer-id").readBytes()))
            val receiverKey = TransferKey("sender", key.transferId)
            val before = receiver.engine.status(receiverKey)!!
            println("restored receiver ${before.phase}, sender ${sender.engine.status(key)!!.phase}")
            while (receiver.engine.status(receiverKey)!!.restoring) receiver.engine.work()
            println("validated after restore ${receiver.engine.status(receiverKey)!!.validatedCount}/${before.chunkCount}")
            sender.engine.retry(key); receiver.engine.retry(receiverKey)
            val frames = pump(dir, sender, receiver, key, 0)
            report(dir, source, frames, seconds())
        }
        else -> exitProcess(2)
    }
}

private fun report(dir: File, source: File, frames: Int, seconds: String) {
    val received = File(dir, "receiver/objects/received.bin")
    println("data frames sent in this process $frames, $seconds s")
    println("received sha256 ${sha256(received)}")
    println(if (sha256(received) == sha256(source)) "MATCH" else "MISMATCH")
}
