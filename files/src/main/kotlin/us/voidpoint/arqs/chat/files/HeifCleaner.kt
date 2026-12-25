package us.voidpoint.arqs.chat.files

/**
 * Removes metadata from a HEIF image (HEIC, AVIF) in place: the file keeps its length, so no offset
 * moves and the coded picture is untouched. Kept are the image items, their properties (including
 * the irot and imir that orient the picture) and an Exif item holding only the orientation.
 * Everything else is zeroed. Null when the layout is one this cannot account for completely.
 */
internal object HeifCleaner {
    private val IMAGE_ITEMS = setOf("hvc1", "hev1", "lhv1", "av01", "grid", "iovl", "iden", "tmap")
    private val META_CHILDREN = setOf("hdlr", "pitm", "iinf", "iloc", "iprp", "iref", "idat", "dinf", "grpl", "free", "skip")
    private val PROPERTIES = setOf(
        "colr", "ispe", "irot", "imir", "pixi", "hvcC", "lhvC", "av1C", "auxC", "clap", "pasp", "clli",
        "mdcv", "cclv", "rloc", "lsel", "oinf", "tols", "a1op", "a1lx",
    )

    private class Box(val type: String, val start: Int, val body: Int, val end: Int)
    private class Extent(val from: Int, val to: Int)
    private class Refused : RuntimeException()

    fun clean(bytes: ByteArray): ByteArray = Cleaning(bytes.copyOf()).run()

    private class Cleaning(private val b: ByteArray) {
        fun run(): ByteArray {
            val top = boxes(0, b.size, tolerateTail = true)
            if (top.firstOrNull()?.type != "ftyp" || top.any { it.type == "moov" }) throw Refused()
            val meta = top.singleOrNull { it.type == "meta" } ?: throw Refused()
            val children = boxes(meta.body + 4, meta.end)
            fun child(type: String) = children.singleOrNull { it.type == type } ?: throw Refused()
            val items = itemTypes(child("iinf"))
            val idat = children.filter { it.type == "idat" }.also { if (it.size > 1) throw Refused() }.firstOrNull()
            val data = top.filter { it.type == "mdat" }
            val locations = locations(child("iloc"), idat)
            if (locations.keys.any { it !in items }) throw Refused()

            val kept = ArrayList<Extent>()
            val removed = ArrayList<Extent>()
            val exif = ArrayList<List<Extent>>()
            for ((id, extents) in locations) {
                for (extent in extents) {
                    val inside = data.any { extent.from >= it.body && extent.to <= it.end } ||
                        idat != null && extent.from >= idat.body && extent.to <= idat.end
                    if (!inside) throw Refused()
                }
                when (val type = items.getValue(id)) {
                    in IMAGE_ITEMS -> kept += extents
                    // A JPEG item carries metadata of its own.
                    "jpeg" -> throw Refused()
                    else -> {
                        removed += extents
                        if (type == "Exif") exif += extents
                    }
                }
            }
            if (removed.any { r -> kept.any { r.from < it.to && it.from < r.to } }) throw Refused()

            val replacements = exif.map { it to minimalExif(it) }
            kept.sortBy { it.from }
            for (box in data + listOfNotNull(idat)) zeroExcept(box, kept)
            for ((extents, block) in replacements) write(extents, block)
            blank(child("hdlr"), from = 24)
            for (property in properties(child("iprp"))) if (property.type !in PROPERTIES) erase(property)
            for (box in children) if (box.type !in META_CHILDREN) erase(box) else if (box.type in setOf("free", "skip")) zero(box.body, box.end)
            for (box in top) when (box.type) {
                "ftyp", "meta", "mdat" -> Unit
                else -> erase(box)
            }
            // Anything after the last whole box is dropped.
            return b.copyOf(top.last().end)
        }

        private fun u8(at: Int) = b[at].toInt() and 0xff

        private fun number(at: Int, length: Int): Long = (0 until length).fold(0L) { v, i -> v shl 8 or u8(at + i).toLong() }

        private fun int(at: Int, length: Int): Int = number(at, length).also { if (it < 0 || it > Int.MAX_VALUE) throw Refused() }.toInt()

        private fun text(at: Int) = String(b, at, 4, Charsets.ISO_8859_1)

        private fun boxes(from: Int, to: Int, tolerateTail: Boolean = false): List<Box> {
            val found = ArrayList<Box>()
            var at = from
            while (at < to) {
                var size = if (to - at >= 8) number(at, 4) else -1L
                var header = 8
                if (size == 1L && to - at >= 16) {
                    size = number(at + 8, 8)
                    header = 16
                } else if (size == 0L) {
                    size = (to - at).toLong()
                }
                if (size < header || size > to - at) {
                    // Appended data that is not a box, such as a vendor trailer.
                    if (tolerateTail && found.any { it.type == "mdat" }) break
                    throw Refused()
                }
                found += Box(text(at + 4), at, at + header, at + size.toInt())
                at += size.toInt()
            }
            return found
        }

        private fun zero(from: Int, to: Int) = b.fill(0, from, to)

        /** Turns a box into free space of the same length, so that nothing moves. */
        private fun erase(box: Box) {
            "free".forEachIndexed { i, c -> b[box.start + 4 + i] = c.code.toByte() }
            zero(box.body, box.end)
        }

        private fun blank(box: Box, from: Int) {
            if (box.body + from < box.end) zero(box.body + from, box.end)
        }

        private fun zeroExcept(box: Box, kept: List<Extent>) {
            var at = box.body
            for (extent in kept) {
                if (extent.to <= at || extent.from >= box.end) continue
                if (extent.from > at) zero(at, extent.from)
                at = maxOf(at, extent.to)
            }
            if (at < box.end) zero(at, box.end)
        }

        private fun itemTypes(iinf: Box): Map<Long, String> {
            val wide = u8(iinf.body) != 0
            val entries = boxes(iinf.body + if (wide) 8 else 6, iinf.end)
            val types = HashMap<Long, String>()
            for (entry in entries) {
                if (entry.type != "infe") throw Refused()
                val version = u8(entry.body)
                if (version !in 2..3) throw Refused()
                val idSize = if (version == 2) 2 else 4
                val id = number(entry.body + 4, idSize)
                val typeAt = entry.body + 4 + idSize + 2
                types[id] = text(typeAt)
                // Item names may hold file names.
                var at = typeAt + 4
                while (at < entry.end && b[at] != 0.toByte()) b[at++] = ' '.code.toByte()
            }
            return types
        }

        private fun locations(iloc: Box, idat: Box?): Map<Long, List<Extent>> {
            val version = u8(iloc.body)
            if (version > 2) throw Refused()
            var at = iloc.body + 4
            val offsetSize = u8(at) shr 4
            val lengthSize = u8(at) and 0x0f
            val baseSize = u8(at + 1) shr 4
            val indexSize = if (version > 0) u8(at + 1) and 0x0f else 0
            at += 2
            fun next(length: Int): Long = number(at, length).also {
                if (at + length > iloc.end) throw Refused()
                at += length
            }
            val idLength = if (version < 2) 2 else 4
            val count = next(idLength)
            val found = HashMap<Long, List<Extent>>()
            for (i in 0 until count) {
                val id = next(idLength)
                val method = if (version > 0) (next(2) and 0x0f).toInt() else 0
                if (method > 1 || next(2) != 0L) throw Refused()
                val base = next(baseSize)
                val origin = if (method == 1) (idat ?: throw Refused()).body.toLong() else 0L
                found[id] = (0 until next(2)).map {
                    next(indexSize)
                    val from = origin + base + next(offsetSize)
                    val length = next(lengthSize)
                    if (length <= 0 || from < 0 || length > b.size - from) throw Refused()
                    Extent(from.toInt(), (from + length).toInt())
                }
            }
            return found
        }

        private fun properties(iprp: Box): List<Box> =
            boxes(iprp.body, iprp.end).filter { it.type == "ipco" }.flatMap { boxes(it.body, it.end) }

        /** The Exif item with nothing but the orientation, padded with zeros to its old length. */
        private fun minimalExif(extents: List<Extent>): ByteArray {
            val old = ByteArray(extents.sumOf { it.to - it.from })
            var at = 0
            for (extent in extents) {
                b.copyInto(old, at, extent.from, extent.to)
                at += extent.to - extent.from
            }
            val block = ByteArray(old.size)
            val orientation = runCatching {
                val header = (0 until 4).fold(0) { v, i -> v shl 8 or (old[i].toInt() and 0xff) }
                PhotoCleaner.orientation(old.copyOfRange(4 + header, old.size))
            }.getOrNull()
            // Four bytes of TIFF header offset, zero, then the TIFF block.
            val tiff = PhotoCleaner.tiff(orientation ?: 1)
            if (block.size >= 4 + tiff.size) tiff.copyInto(block, 4)
            return block
        }

        private fun write(extents: List<Extent>, block: ByteArray) {
            var at = 0
            for (extent in extents) {
                val length = extent.to - extent.from
                block.copyInto(b, extent.from, at, at + length)
                at += length
            }
        }
    }
}
