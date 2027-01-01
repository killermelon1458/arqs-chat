package us.voidpoint.arqs.chat.files

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.ImageWriteParam
import javax.imageio.metadata.IIOMetadataNode
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class LargeJpegTest {
    private fun picture(width: Int, height: Int, gray: Boolean = false) =
        BufferedImage(width, height, if (gray) BufferedImage.TYPE_BYTE_GRAY else BufferedImage.TYPE_INT_RGB).also {
            val random = Random(3)
            for (y in 0 until height) for (x in 0 until width) {
                fun wave(a: Int, b: Int) = (127 + 110 * sin(x / a.toDouble()) * sin(y / b.toDouble()) + random.nextInt(-12, 13)).toInt().coerceIn(0, 255)
                it.setRGB(x, y, wave(90, 70) shl 16 or (wave(50, 120) shl 8) or wave(200, 40))
            }
        }

    /** [sampling] of the brightness, and a restart every so many units. */
    private fun jpeg(image: BufferedImage, quality: Float = .9f, sampling: Pair<Int, Int> = 2 to 2, restart: Int = 0, optimized: Boolean = false, progressive: Boolean = false): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val how = writer.defaultWriteParam.apply {
            compressionMode = ImageWriteParam.MODE_EXPLICIT
            compressionQuality = quality
            if (progressive) progressiveMode = ImageWriteParam.MODE_DEFAULT
            (this as javax.imageio.plugins.jpeg.JPEGImageWriteParam).optimizeHuffmanTables = optimized
        }
        val about = writer.getDefaultImageMetadata(ImageTypeSpecifier(image), how)
        val tree = about.getAsTree("javax_imageio_jpeg_image_1.0") as IIOMetadataNode
        val frame = tree.getElementsByTagName("componentSpec")
        if (frame.length == 3) (frame.item(0) as IIOMetadataNode).apply {
            setAttribute("HsamplingFactor", "${sampling.first}"); setAttribute("VsamplingFactor", "${sampling.second}")
        }
        if (restart > 0) (tree.getElementsByTagName("markerSequence").item(0) as IIOMetadataNode).let { sequence ->
            sequence.insertBefore(IIOMetadataNode("dri").apply { setAttribute("interval", "$restart") }, sequence.getElementsByTagName("sos").item(0))
        }
        about.setFromTree("javax_imageio_jpeg_image_1.0", tree)
        val out = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(out).use { writer.output = it; writer.write(null, IIOImage(image, null, about), how) }
        writer.dispose()
        return out.toByteArray()
    }

    private class Walked(val index: List<ByteArray>, val quarter: IntArray)

    private fun LargeJpeg.walked(): Walked {
        val index = ArrayList<ByteArray>()
        val all = IntArray(quarterStride * quarterRows * rows)
        walk { row, entry, quarter -> index += entry.copyOf(); quarter.copyInto(all, row * quarter.size) }
        return Walked(index, all)
    }

    private fun apart(a: Int, b: Int) = maxOf(abs((a shr 16 and 255) - (b shr 16 and 255)), abs((a shr 8 and 255) - (b shr 8 and 255)), abs((a and 255) - (b and 255)))

    /** Java brightens gray when it makes colours of it. */
    private fun plain(image: BufferedImage): BufferedImage {
        if (image.raster.numBands != 1) return image
        return BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB).also {
            for (y in 0 until image.height) for (x in 0 until image.width) it.setRGB(x, y, image.raster.getSample(x, y, 0) * 0x010101)
        }
    }

    private fun check(what: String, bytes: ByteArray, seams: Int) {
        val whole = plain(ImageIO.read(bytes.inputStream()))
        val large = LargeJpeg.open(PhotoSource.of(bytes))!!
        assertEquals(whole.width to whole.height, large.width to large.height)
        val walked = large.walked()
        for (row in 0 until large.tilesDown) for (column in 0 until large.tilesAcross) {
            val tile = plain(ImageIO.read(large.tile(column, row) { walked.index[it] }.inputStream()))
            assertEquals(what, minOf(512, whole.width - column * 512) to minOf(512, whole.height - row * 512), tile.width to tile.height)
            for (y in 0 until tile.height) for (x in 0 until tile.width) {
                // Coarser colours are blended with their neighbours, which a tile does not have at its edges.
                val allowed = if (x < 2 || y < 2 || x >= tile.width - 2 || y >= tile.height - 2) seams else 0
                val by = apart(tile.getRGB(x, y), whole.getRGB(column * 512 + x, row * 512 + y))
                if (by > allowed) fail("$what tile $column $row at $x $y: $by")
            }
        }
        if (whole.width < 4 || whole.height < 4) return
        // A quarter of the size is about the mean of four by four pixels.
        var sum = 0L
        for (y in 0 until whole.height / 4) for (x in 0 until whole.width / 4) {
            var r = 0; var g = 0; var b = 0
            for (i in 0 until 16) whole.getRGB(4 * x + i % 4, 4 * y + i / 4).let { r += it shr 16 and 255; g += it shr 8 and 255; b += it and 255 }
            sum += apart(walked.quarter[y * large.quarterStride + x], r / 16 shl 16 or (g / 16 shl 8) or b / 16)
        }
        val mean = sum / (whole.width / 4 * (whole.height / 4)).toDouble()
        assertTrue("$what quarter $mean", mean < 6)
    }

    @Test fun tilesAreTheSameAsThoseParts() {
        val image = picture(1300, 1111)
        for (sampling in listOf(1 to 1, 2 to 1, 1 to 2, 2 to 2)) for (restart in listOf(0, 7, 82, 163)) {
            check("$sampling $restart", jpeg(image, sampling = sampling, restart = restart), if (sampling == 1 to 1) 0 else 90)
        }
        check("gray", jpeg(picture(1300, 700, gray = true)), 0)
        // Tables made for this one picture leave out what it does not need.
        for (quality in listOf(.3f, .99f)) check("own tables $quality", jpeg(image, quality, 1 to 1, optimized = true), 0)
        for (size in listOf(1 to 1, 512 to 512, 513 to 9, 7 to 1025)) check("$size", jpeg(picture(size.first, size.second), sampling = 1 to 1), 0)
    }

    @Test fun partsWalkedSideBySideGiveTheSame() {
        val image = picture(1300, 1111)
        for (restart in listOf(82, 41)) {
            val large = LargeJpeg.open(PhotoSource.of(jpeg(image, sampling = 2 to 2, restart = restart)))!!
            val whole = large.walked()
            for (parts in listOf(1, 3, 8)) {
                val starts = large.join((0 until parts).map { large.marks(it, parts) })!!
                for (first in listOf(0, 1, 9, 40)) large.walk(first, minOf(first + 20, large.rows), starts[first]) { row, entry, quarter ->
                    assertArrayEquals(whole.index[row], entry)
                    assertArrayEquals(whole.quarter.copyOfRange(row * quarter.size, (row + 1) * quarter.size), quarter)
                }
            }
        }
        assertNull("rows that need what is before them", LargeJpeg.open(PhotoSource.of(jpeg(image, restart = 7)))!!.marks(0, 1))
        assertNull(LargeJpeg.open(PhotoSource.of(jpeg(image)))!!.marks(0, 1))
    }

    @Test fun oneThatMustBeUnpackedAsAWholeIsNotTaken() {
        assertNull(LargeJpeg.open(PhotoSource.of(jpeg(picture(300, 200), progressive = true))))
        assertNull(LargeJpeg.open(PhotoSource.of("no picture".toByteArray())))
    }

    @Test fun damagedAndHostileFilesEndQuickly() {
        val whole = jpeg(picture(900, 700), sampling = 2 to 2, restart = 40)
        val random = Random(5)
        var refused = 0
        repeat(400) {
            val broken = if (it % 4 == 0) whole.copyOf(random.nextInt(whole.size)) else whole.copyOf().also { bytes ->
                repeat(random.nextInt(1, 6)) { bytes[random.nextInt(if (random.nextBoolean()) 700 else bytes.size)] = random.nextInt().toByte() }
            }
            val large = LargeJpeg.open(PhotoSource.of(broken))
            if (large == null) refused++
            // A size that the data does not fill ends with the data, however large it is said to be.
            else if (large.width.toLong() * large.height < 20_000_000) runCatching { large.walked() }.onFailure { problem ->
                refused++
                assertTrue("$problem", problem is Refused || problem is IndexOutOfBoundsException)
            }
        }
        assertTrue("$refused", refused > 150)
    }

    /** With a real one: only sizes and times are printed. */
    @Test fun aRealOne() {
        val file = System.getenv("ARQS_LARGE_JPEG")?.let(::File)
        assumeTrue(file?.isFile == true)
        RandomAccessFile(file!!, "r").use { data ->
            val large = LargeJpeg.open(object : PhotoSource {
                override val size = data.length()
                @Synchronized override fun read(at: Long, into: ByteArray, offset: Int, count: Int) { data.seek(at); data.readFully(into, offset, count) }
            })!!
            val index = File.createTempFile("index", null)
            val quarter = File(System.getenv("ARQS_PHOTO_OUTPUT")!!, "quarter.rgb").outputStream().buffered(1 shl 20)
            val start = System.nanoTime()
            index.outputStream().buffered().use { out ->
                large.walk { row, entry, pixels ->
                    out.write(entry)
                    if (row < 256) for (y in 0 until large.quarterRows) for (x in 0 until large.quarterWidth) pixels[y * large.quarterStride + x].let {
                        quarter.write(it shr 16); quarter.write(it shr 8); quarter.write(it)
                    }
                }
            }
            quarter.close()
            println("sample walk ${large.width}x${large.height}: ${(System.nanoTime() - start) / 1_000_000} ms, index ${index.length()}")
            RandomAccessFile(index, "r").use { entries ->
                val again = System.nanoTime()
                for ((column, row) in listOf(0 to 0, large.tilesAcross / 2 to large.tilesDown / 2, large.tilesAcross - 1 to large.tilesDown - 1)) {
                    val tile = large.tile(column, row) { line -> ByteArray(large.entryBytes).also { entries.seek(line.toLong() * it.size); entries.readFully(it) } }
                    File(System.getenv("ARQS_PHOTO_OUTPUT")!!, "tile$column-$row.jpg").writeBytes(tile)
                    println("sample tile $column $row: ${tile.size} bytes")
                }
                println("sample three tiles ${(System.nanoTime() - again) / 1_000_000} ms")
            }
            index.delete()
        }
    }
}
