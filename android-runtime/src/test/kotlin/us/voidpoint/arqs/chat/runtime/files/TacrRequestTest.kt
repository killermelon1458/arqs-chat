package us.voidpoint.arqs.chat.runtime.files

import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test
import us.voidpoint.arqs.chat.files.transfer.EngineEvent
import us.voidpoint.arqs.chat.files.transfer.FrameKind

class TacrRequestTest {
    @Test fun whatASecondRequestDoesToChunksNotYetSent() {
        val root = Files.createTempDirectory("tacr").toFile()
        fun engine(name: String) = TacrTransferEngine(File(root, "$name/state"), File(root, "$name/src"), File(root, "$name/obj"), 1L shl 20)
        val a = engine("a")
        val b = engine("b")
        File(root, "a/src/f").writeBytes(ByteArray(160_000) { it.toByte() })
        val id = UUID.randomUUID()
        val key = a.send("ctx", id, "f", 4_096, 4_132)!!
        repeat(100) { a.work() }
        fun move(from: TacrTransferEngine, to: TacrTransferEngine, max: Int = 100): List<Int> {
            val chunks = ArrayList<Int>()
            for (n in 0 until max) {
                repeat(10) { from.work() }
                val frame = from.poll("ctx") ?: break
                if (frame.kind == FrameKind.Chunk) chunks += frame.chunkIndex!!
                for (event in to.receive("ctx", frame.bytes)) if (event is EngineEvent.Offered) to.accept(event.offer, "d")
                repeat(10) { to.work() }
            }
            return chunks
        }
        move(a, b)
        b.requestMissing(key, 0, 10)
        // The sender reads from the request itself which chunks it asks for.
        repeat(10) { b.work() }
        val request = b.poll("ctx")!!
        val asked = a.requestedChunks(request.bytes)!!
        assertEquals(id, asked.first)
        assertEquals((0..9).toList(), asked.second.toList())
        a.receive("ctx", request.bytes)
        val first = move(a, b, 3)
        b.requestMissing(key, 10, 10)
        move(b, a)
        val rest = move(a, b)
        println("TACR first=$first rest=$rest")
        assertEquals((3..19).toList(), rest.sorted())
        root.deleteRecursively()
    }
}
