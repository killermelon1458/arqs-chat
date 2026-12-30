package us.voidpoint.arqs.chat.ui.logic

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater

/*
 * Pairing data on screen. The text form, which files and copying use, is about 1,000 characters. Here it
 * is packed into one code, or for a camera that finds that too fine, spread over a few coarser ones that
 * are shown in turn. Each code reads
 *
 *   AQ2:<checksum of the text>:<number>/<count>:<base 45 data>
 *
 * in the characters QR codes hold most tightly. Scanning gives back the exact text form; nothing about
 * its meaning or its checks changes.
 */

private const val CODE_PREFIX = "AQ2:"
private const val TEXT_PREFIX = "arqschat1:"
private const val MAX_TEXT_BYTES = 16 * 1024
private const val MAX_CODES = 16

/** Data in one code: a version 9 code at medium error correction, 53 modules wide, holds 262 characters. */
private const val CODE_CHARS = 238

private const val BASE45 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:"

/** What nearly every pairing contains, so that it costs next to nothing. Part of the format: never change it. */
private val DICTIONARY = (
    """{"v":1,"kind":"invitation","kind":"response","mode":"identity-only","mode":"combined","exchange_id":"""" +
        """","display_name":"","reference":"","e2ee_artifact":"e2ee1:","route":{"origin":"https://arqs.voidpoint.us",""" +
        """"endpoint":"","fingerprint":"","link_code":""}}"""
    ).toByteArray(Charsets.UTF_8)

/** All of [text] in one code, or null when it is not pairing data. */
fun pairingCode(text: String): String? = codes(text, Int.MAX_VALUE)?.single()

/** The series of smaller codes for [text], or null when it is not pairing data. */
fun pairingCodes(text: String): List<String>? = codes(text, CODE_CHARS)

private fun codes(text: String, chars: Int): List<String>? {
    if (!text.startsWith(TEXT_PREFIX) || text.length > MAX_TEXT_BYTES) return null
    val body = text.substring(TEXT_PREFIX.length)
    val bytes = runCatching { Base64.getUrlDecoder().decode(body) }.getOrNull() ?: return null
    // Only what comes back exactly as it was.
    if (textOf(bytes) != text) return null
    val data = base45(deflate(bytes)).chunked(chars)
    if (data.size > MAX_CODES) return null
    val check = checksum(text)
    return data.mapIndexed { index, part -> "$CODE_PREFIX$check:${index + 1}/${data.size}:$part" }
}

/** Puts scanned codes together. Codes may come in any order and repeat; another pairing's start anew. */
class PairingCodeReader {
    private var check = ""
    private var count = 0
    private val parts = sortedMapOf<Int, String>()

    val read: Int get() = parts.size
    val expected: Int get() = count

    /**
     * The complete text once every code was read, or null to go on scanning. What is no pairing code is
     * returned as it is, to be refused with a reason.
     */
    fun add(code: String): String? {
        if (!code.startsWith(CODE_PREFIX)) return code
        val match = CODE.matchEntire(code) ?: return null
        val (sum, number, total, data) = match.destructured
        if (total.toInt() !in 1..MAX_CODES || number.toInt() !in 1..total.toInt()) return null
        if (sum != check || total.toInt() != count) {
            parts.clear()
            check = sum
            count = total.toInt()
        }
        parts[number.toInt()] = data
        if (parts.size < count) return null
        val text = unbase45(parts.values.joinToString(""))?.let(::inflate)?.let(::textOf)
        if (text != null && checksum(text) == check) return text
        parts.clear()
        return null
    }

    private companion object {
        val CODE = Regex("AQ2:([0-9A-F]{8}):([0-9]{1,2})/([0-9]{1,2}):([0-9A-Z $%*+\\-./:]+)")
    }
}

private fun textOf(bytes: ByteArray) = TEXT_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

private fun checksum(text: String) = "%08X".format(java.util.Locale.ROOT, CRC32().apply { update(text.toByteArray(Charsets.UTF_8)) }.value)

private fun deflate(bytes: ByteArray): ByteArray {
    val deflater = Deflater(Deflater.BEST_COMPRESSION)
    try {
        deflater.setDictionary(DICTIONARY)
        deflater.setInput(bytes)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        return out.toByteArray()
    } finally {
        deflater.end()
    }
}

/** Null for anything that is not whole, or that grows beyond what pairing data can be. */
private fun inflate(bytes: ByteArray): ByteArray? {
    val inflater = Inflater()
    try {
        inflater.setInput(bytes)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        while (!inflater.finished()) {
            val size = inflater.inflate(buffer)
            if (size > 0) out.write(buffer, 0, size)
            else if (inflater.needsDictionary()) inflater.setDictionary(DICTIONARY)
            else if (!inflater.finished()) return null
            if (out.size() > MAX_TEXT_BYTES) return null
        }
        return out.toByteArray()
    } catch (_: Exception) {
        return null
    } finally {
        inflater.end()
    }
}

private fun base45(bytes: ByteArray) = buildString {
    for (i in bytes.indices step 2) {
        var value = bytes[i].toInt() and 255
        val pair = i + 1 < bytes.size
        if (pair) value = value * 256 + (bytes[i + 1].toInt() and 255)
        repeat(if (pair) 3 else 2) {
            append(BASE45[value % 45])
            value /= 45
        }
    }
}

private fun unbase45(text: String): ByteArray? {
    if (text.length % 3 == 1) return null
    val out = ByteArrayOutputStream()
    for (group in text.chunked(3)) {
        val value = group.foldRight(0) { char, sum -> sum * 45 + BASE45.indexOf(char) }
        if (group.length == 3) {
            if (value > 0xFFFF) return null
            out.write(value shr 8)
        } else if (value > 0xFF) return null
        out.write(value and 255)
    }
    return out.toByteArray()
}
