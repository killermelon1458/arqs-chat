package us.voidpoint.arqs.chat.svg

import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream

/** Drawings for the tests on the computer and on a device. */
object SvgSamples {
    private const val NAMES = """xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink""""

    fun svg(inside: String, size: String = """viewBox="0 0 200 100"""") = "<svg $NAMES $size>$inside</svg>".toByteArray()

    /** Left half red, right half see-through with a small black square in its middle. */
    val plain = svg("""<rect width="100" height="100" fill="red"/><rect x="145" y="45" width="10" height="10"/>""")

    /** What drawing programs write: styles, gradients, clips, masks, patterns, see-through groups, text and a picture. */
    val rich = svg(
        """<title>All kinds</title><style>.a { fill: url(#g); stroke: #333 } text { font-family: sans-serif }</style>
        <defs><linearGradient id="g"><stop offset="0" stop-color="orange"/><stop offset="1" stop-color="blue"/></linearGradient>
        <clipPath id="c"><circle cx="50" cy="50" r="40"/></clipPath>
        <clipPath id="c2" clip-path="url(#c)"><rect width="60" height="60"/></clipPath>
        <mask id="m"><rect width="200" height="100" fill="white"/><circle cx="150" cy="50" r="10"/></mask>
        <pattern id="p" width="10" height="10" patternUnits="userSpaceOnUse"><rect width="5" height="5" fill="green"/></pattern>
        <symbol id="s" viewBox="0 0 10 10"><path d="M0 0L10 10H0Z"/></symbol></defs>
        <g clip-path="url(#c)"><rect class="a" width="100" height="100"/></g>
        <rect width="60" height="60" clip-path="url(#c2)" fill="purple"/>
        <g mask="url(#m)" opacity=".6"><rect x="110" y="10" width="80" height="80" fill="url(#p)"/></g>
        <use xlink:href="#s" x="100" y="70" width="20" height="20"/><text x="10" y="95" font-size="12">Text</text>
        <image x="180" y="0" width="20" height="20" xlink:href="data:image/png;base64,${png(8, 8)}"/>""",
    )

    val icon = """<?xml version="1.0" encoding="UTF-8"?>
        <!-- Made with a drawing program -->
        <!DOCTYPE svg PUBLIC "-//W3C//DTD SVG 1.1//EN" "http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd">
        <svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24">
        <path fill="none" stroke="#000" stroke-width="2" d="M3 12l2-2m0 0l7-7 7 7M5 10v10h14V10"/></svg>""".toByteArray()

    val hugeCanvas = svg("""<circle cx="500000000" cy="500000000" r="400000000" fill="blue"/>""", """width="1000000000" height="1000000000"""")

    fun nested(depth: Int, tag: String = "g") = svg("<$tag>".repeat(depth) + """<rect width="9" height="9"/>""" + "</$tag>".repeat(depth))
    fun many(elements: Int) = svg("<path d=\"M0 0\"/>".repeat(elements))

    /** Ten references to ten references, and so on: each drawing of the last is 10^9 squares. */
    val manyReferences = svg(
        "<defs><rect id=\"r0\" width=\"9\" height=\"9\"/>" + (1..9).joinToString("") { level ->
            "<g id=\"r$level\">" + "<use xlink:href=\"#r${level - 1}\"/>".repeat(10) + "</g>"
        } + "</defs><use xlink:href=\"#r9\"/>",
    )
    val refersToItself = svg("""<g id="a"><use xlink:href="#b"/></g><g id="b"><use xlink:href="#a"/></g>""")
    val patternOfItself =
        svg("""<pattern id="p" width="9" height="9" patternUnits="userSpaceOnUse"><rect width="9" height="9" fill="url(#p)"/></pattern><rect width="99" height="99" fill="url(#p)"/>""")
    val clipOfItself = svg("""<clipPath id="c" clip-path="url(#c)"><rect width="9" height="9"/></clipPath><rect width="99" height="99" clip-path="url(#c)"/>""")
    val manyLayers = svg("<g opacity=\".9\">".repeat(90) + "<rect width=\"200\" height=\"100\"/>" + "</g>".repeat(90))

    val entities = """<?xml version="1.0"?><!DOCTYPE svg [<!ENTITY a "aaaaaaaaaa">${
        ('b'..'j').joinToString("") { "<!ENTITY $it \"${"&${it - 1};".repeat(10)}\">" }
    }]><svg $NAMES viewBox="0 0 9 9"><text>&j;</text></svg>""".toByteArray()
    val outsideEntity =
        """<!DOCTYPE svg [<!ENTITY x SYSTEM "file:///proc/self/maps">]><svg $NAMES viewBox="0 0 9 9"><text>&x;</text></svg>""".toByteArray()

    val outside = mapOf(
        "picture" to svg("""<image width="9" height="9" xlink:href="https://example.org/a.png"/>"""),
        "file" to svg("""<image width="9" height="9" href="file:///sdcard/a.png"/>"""),
        "use" to svg("""<use xlink:href="other.svg#a"/>"""),
        "link" to svg("""<a href="https://example.org"><rect width="9" height="9"/></a>"""),
        "import" to svg("""<style>@import url("https://example.org/a.css");</style>"""),
        "font" to svg("""<style><![CDATA[@font-face { src: url( 'https://example.org/a.ttf') }]]></style>"""),
        "fill" to svg("""<rect width="9" height="9" style="fill:url(https://example.org/a.svg#b)"/>"""),
        "stylesheet" to ("<?xml-stylesheet href=\"https://example.org/a.css\"?>".toByteArray() + plain),
    )

    val broken = mapOf(
        "cut off" to plain.copyOf(plain.size - 20),
        "not closed" to svg("<g><rect></g>"),
        "negative" to svg("", """viewBox="0 0 -5 5""""),
        "a line" to svg("", """viewBox="0 0 10000 1""""),
        "nonsense" to "<svg ".toByteArray() + ByteArray(5_000) { (it * 31).toByte() },
        "another document" to """<html xmlns="http://www.w3.org/1999/xhtml"><svg/></html>""".toByteArray(),
    )

    /** A small file that would need 3.6 GB as a picture: 30000 by 30000, told by its header alone. */
    val hugePicture: ByteArray get() {
        val small = Base64.decode(png(8, 8), Base64.DEFAULT)
        for (at in listOf(16, 20)) byteArrayOf(0, 0, 0x75, 0x30).copyInto(small, at)
        val crc = java.util.zip.CRC32().apply { update(small, 12, 17) }.value
        for (byte in 0..3) small[29 + byte] = (crc shr (24 - 8 * byte)).toByte()
        return svg("""<image width="9" height="9" xlink:href="data:image/png;base64,${Base64.encodeToString(small, Base64.NO_WRAP)}"/>""")
    }

    private fun png(width: Int, height: Int): String {
        val out = ByteArrayOutputStream()
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF00FFFF.toInt()) }
            .compress(Bitmap.CompressFormat.PNG, 100, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
