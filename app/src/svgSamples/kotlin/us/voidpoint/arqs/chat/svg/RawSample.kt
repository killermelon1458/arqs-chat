package us.voidpoint.arqs.chat.ui

import java.nio.ByteBuffer

/** A raw photo with nothing but the picture for showing; the raw data itself is not needed for that. */
fun rawSample(preview: ByteArray?, orientation: Int = 6): ByteArray {
    val fields = listOfNotNull(
        preview?.let { intArrayOf(259, 3, 1, 7 shl 16) }, preview?.let { intArrayOf(273, 4, 1, 100) },
        intArrayOf(274, 3, 1, orientation shl 16), preview?.let { intArrayOf(279, 4, 1, it.size) }, intArrayOf(50706, 1, 4, 0x01040000),
    )
    val out = ByteBuffer.allocate(100 + (preview?.size ?: 0)).put("MM\u0000*".toByteArray()).putInt(8).putShort(fields.size.toShort())
    fields.forEach { out.putShort(it[0].toShort()).putShort(it[1].toShort()).putInt(it[2]).putInt(it[3]) }
    out.putInt(0).position(100)
    preview?.let { out.put(it) }
    return out.array()
}
