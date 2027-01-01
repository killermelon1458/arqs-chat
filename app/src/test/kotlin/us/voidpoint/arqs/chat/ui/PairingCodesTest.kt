package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.util.Base64
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.ui.logic.PairingCodeReader
import us.voidpoint.arqs.chat.ui.logic.pairingCode
import us.voidpoint.arqs.chat.ui.logic.pairingCodes

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PairingCodesTest {
    /** Generated data of the size and shape of a real invitation. */
    private fun pairing(seed: Int, name: String = "Zoë 🙂"): String {
        val random = Random(seed)
        val signed = Base64.getUrlEncoder().withoutPadding().encodeToString(random.nextBytes(300))
        val print = random.nextBytes(32).joinToString("") { "%02x".format(it) }
        val json = """{"v":1,"kind":"invitation","mode":"combined","exchange_id":"0b7e${1000 + seed}-1111-4222-8333-444455556666",""" +
            """"display_name":"$name","e2ee_artifact":"e2ee1:$signed","route":{"origin":"https://chat.example.org",""" +
            """"endpoint":"9c1d0000-1111-4222-8333-444455556666","fingerprint":"$print","link_code":"ABCD-EFGH-JKLM"}}"""
        return "arqschat1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
    }

    private fun scan(image: Bitmap): String {
        val pixels = IntArray(image.width * image.height)
        image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(image.width, image.height, pixels)))).text
    }

    /** The width of a code in modules, without its quiet zone. */
    private fun modules(text: String, level: ErrorCorrectionLevel) = pairingQr(text, 1, level)!!.width - 8

    @Test fun theCodesGiveBackTheExactTextInAnyOrder() {
        val text = pairing(1)
        val codes = pairingCodes(text)!!
        val reader = PairingCodeReader()
        // A single drawing may be one that the reader cannot take; see pairingImages.
        val scanned = codes.map { code -> pairingImages(listOf(code)).firstNotNullOf { runCatching { scan(it!!) }.getOrNull() } }
        assertEquals(codes, scanned)
        (scanned.reversed().dropLast(1) + scanned.last()).forEach { assertNull(reader.add(it)) }
        assertEquals(text, reader.add(scanned.first()))
    }

    @Test fun everyCodeCanBeReadInOneOfItsDrawings() {
        (10..40).flatMap { pairingCodes(pairing(it))!! }.forEach { code ->
            assertTrue(code, pairingImages(listOf(code)).any { runCatching { scan(it!!) }.getOrNull() == code })
        }
    }

    @Test fun eachCodeIsMuchCoarserThanTheSingleOne() {
        val text = pairing(2)
        val codes = pairingCodes(text)!!
        assertTrue("${codes.size} codes", codes.size in 2..4)
        codes.forEach { assertTrue(modules(it, ErrorCorrectionLevel.M) <= 53) }
        assertTrue("the text itself", modules(text, ErrorCorrectionLevel.L) >= 105)
        val single = modules(pairingCode(text)!!, ErrorCorrectionLevel.L)
        println("single code: $single modules, ${pairingCode(text)!!.length} characters")
        assertTrue("$single", single <= 81)
    }

    /** 0.38.0 added the end of the invitation. The figures are for the server nearly everyone uses. */
    @Test fun theEndOfTheInvitationMakesTheCodeHardlyFiner() {
        val lines = listOf(0, 4, 8, 16, 32, 64).flatMap { length ->
            (1..5).map { seed ->
                val before = pairing(seed * 100 + length, "n".repeat(length)).let { old ->
                    val json = String(Base64.getUrlDecoder().decode(old.removePrefix("arqschat1:"))).replace("https://chat.example.org", "https://arqs.voidpoint.us")
                    json
                }
                val after = before.removeSuffix("}") + ""","ends":${1_798_718_400 + seed * 7_919}}"""
                fun text(json: String) = "arqschat1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
                val (old, new) = text(before) to text(after)
                fun size(t: String) = Triple(pairingCode(t)!!.length, modules(pairingCode(t)!!, ErrorCorrectionLevel.L), pairingCodes(t)!!.size)
                Triple(length, size(old), size(new))
            }
        }
        lines.forEach { println("end of invitation: name of ${it.first}: characters, modules, series ${it.second} -> ${it.third}") }
        lines.forEach { (_, old, new) ->
            assertTrue("at most one QR version", new.second - old.second in 0..4)
            assertTrue(new.second <= 81)
        }
    }

    @Test fun theSingleCodeIsDrawnSoThatItCanBeRead() {
        var plain = 0
        (100..220).forEach { seed ->
            val text = pairing(seed)
            val code = pairingCode(text)!!
            if (!reads(pairingQr(code)!!, code)) plain++
            assertTrue("$seed", reads(singlePairingImage(code)!!, code))
            assertEquals(text, PairingCodeReader().add(code))
        }
        println("$plain of 121 first drawings could not be read")
    }

    @Test fun aSeriesAndTheSingleCodeOfTheSamePairingDoNotMix() {
        val text = pairing(7)
        val reader = PairingCodeReader()
        assertNull(reader.add(pairingCodes(text)!![0]))
        assertEquals(text, reader.add(pairingCode(text)!!))
    }

    @Test fun codesOfAnotherPairingStartAnew() {
        val first = pairingCodes(pairing(3))!!
        val text = pairing(4)
        val second = pairingCodes(text)!!
        val reader = PairingCodeReader()
        reader.add(first[0])
        assertNull(reader.add(second[1]))
        assertEquals(1, reader.read)
        assertEquals(text, second.filterIndexed { i, _ -> i != 1 }.mapNotNull(reader::add).single())
    }

    @Test fun whatIsNoPairingCodeIsPassedOnToBeRefused() {
        assertEquals("https://example.org", PairingCodeReader().add("https://example.org"))
    }

    @Test fun damagedCodesNeverGiveAWrongText() {
        val codes = pairingCodes(pairing(6))!!
        val random = Random(9)
        repeat(300) {
            val reader = PairingCodeReader()
            val broken = codes.toMutableList()
            val at = random.nextInt(broken.size)
            val place = random.nextInt(20, broken[at].length)
            val char = "0123456789ABCDEF%:/".random(random)
            if (broken[at][place] == char) return@repeat
            broken[at] = broken[at].replaceRange(place, place + 1, char.toString())
            assertTrue(broken.all { reader.add(it) == null })
        }
        listOf("AQ2:", "AQ2:00000000:1/1:A", "AQ2:00000000:0/1:AB", "AQ2:00000000:2/1:AB", "AQ2:00000000:1/99:AB", "AQ2:00000000:1/1::::")
            .forEach { assertNull(PairingCodeReader().add(it)) }
    }

    @Test fun otherDataHasNoCode() {
        assertNull(pairingCodes("hello"))
        assertNull(pairingCode("hello"))
        assertNull(pairingCodes("arqschat1:not base64!"))
        assertNull(pairingCodes("arqschat1:" + "A".repeat(20_000)))
    }
}
