package us.voidpoint.arqs.chat.runtime.pairing

import us.voidpoint.arqs.chat.contract.PairingMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.SerializationException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.UUID

const val PAIRING_WRAPPER_PREFIX = "arqschat1:"
const val PAIRING_WRAPPER_VERSION = 1
const val PAIRING_WRAPPER_MAX_BYTES = 16 * 1024
/** Maximum JSON nesting depth accepted by the strict duplicate-key parser. */
const val PAIRING_WRAPPER_MAX_DEPTH = 64
/** Maximum total parser work steps before the decoder aborts. */
const val PAIRING_WRAPPER_MAX_WORK = 4096

/** Canonical lowercase UUID: 8-4-4-4-12 hex, no braces or uppercase. */
internal val CANONICAL_UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

/** Strictly parses a canonical lowercase UUID (8-4-4-4-12, no braces or uppercase). */
internal fun parseCanonicalUuid(value: String?): UUID? = value?.takeIf { CANONICAL_UUID.matches(it) }?.let { UUID.fromString(it) }

/** Route section of a pairing artifact. Unsigned routing/display hints, not authoritative. */
data class RouteSection(
    /** Canonical HTTPS server origin (invitation only). */
    val origin: String?,
    /** Offered endpoint UUID. */
    val endpoint: UUID?,
    /** Full 32-byte sender fingerprint (hex). Checked against the signed or pinned identity; not a proof. */
    val fingerprint: String?,
    /** Bidirectional link code on invitation initiation only. */
    val linkCode: String?,
)

/** Parsed Chat pairing artifact. Fields are unsigned routing/display hints. */
sealed interface PairingArtifact {
    abstract val exchangeId: UUID
    abstract val mode: PairingMode
    abstract val e2eeArtifact: String?
    abstract val route: RouteSection?
    abstract val displayName: String?
    /**
     * Route-only: the unpadded Base64URL E2EE envelope that carries the whole offer or response.
     * Null for every other mode.
     */
    abstract val sealedEnvelope: String?
    data class Invitation(
        override val exchangeId: UUID,
        override val mode: PairingMode,
        override val displayName: String?,
        /** Null only for route-only offers, which establish no trust. */
        override val e2eeArtifact: String?,
        override val route: RouteSection?,
        override val sealedEnvelope: String? = null,
    ) : PairingArtifact

    data class Response(
        override val exchangeId: UUID,
        val reference: UUID?,
        override val mode: PairingMode,
        override val displayName: String?,
        override val e2eeArtifact: String?,
        override val route: RouteSection?,
        override val sealedEnvelope: String? = null,
    ) : PairingArtifact
}

class PairingArtifactException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * Encodes and decodes the `arqschat1:` bounded text wrapper.
 * Wrapper fields are unsigned routing/display hints, not authoritative over the signed E2EE artifact.
 */
class PairingArtifactCodec {

    private val json = Json { ignoreUnknownKeys = true }

    /** Encodes a pairing artifact to `arqschat1:` + unpadded Base64URL JSON. */
    fun encode(artifact: PairingArtifact): String {
        val obj = buildJsonObject {
            put("v", JsonPrimitive(PAIRING_WRAPPER_VERSION))
            put("kind", JsonPrimitive(when (artifact) {
                is PairingArtifact.Invitation -> "invitation"
                is PairingArtifact.Response -> "response"
            }))
            put("mode", JsonPrimitive(pairingModeToString(artifact.mode)))
            put("exchange_id", JsonPrimitive(artifact.exchangeId.toString()))
            artifact.displayName?.let { put("display_name", JsonPrimitive(it)) }
            when (val a = artifact) {
                is PairingArtifact.Response -> a.reference?.let { put("reference", JsonPrimitive(it.toString())) }
                is PairingArtifact.Invitation -> Unit
            }
            artifact.e2eeArtifact?.let { put("e2ee_artifact", JsonPrimitive(it)) }
            artifact.route?.let { route ->
                put("route", buildJsonObject {
                    route.origin?.let { put("origin", JsonPrimitive(it)) }
                    route.endpoint?.let { put("endpoint", JsonPrimitive(it.toString())) }
                    route.fingerprint?.let { put("fingerprint", JsonPrimitive(validateFingerprint(it))) }
                    route.linkCode?.let { put("link_code", JsonPrimitive(it)) }
                })
            }
            artifact.sealedEnvelope?.let { put("sealed", JsonPrimitive(it)) }
        }
        val jsonText = obj.toString()
        require(jsonText.byteSize() <= PAIRING_WRAPPER_MAX_BYTES) {
            "Pairing artifact exceeds $PAIRING_WRAPPER_MAX_BYTES bytes"
        }
        val base64 = Base64.getUrlEncoder().withoutPadding().encodeToString(jsonText.toByteArray(Charsets.UTF_8))
        val text = "$PAIRING_WRAPPER_PREFIX$base64"
        require(text.length <= PAIRING_WRAPPER_MAX_BYTES) {
            "Pairing artifact text exceeds $PAIRING_WRAPPER_MAX_BYTES bytes"
        }
        return text
    }

    /**
     * Decodes an `arqschat1:` artifact. Validates wrapper structure, version, kind, mode and expiry-relevant
     * fields. Does NOT validate the signed E2EE artifact or binding - that is done by [PairingCoordinator].
     */
    fun decode(text: String): PairingArtifact {
        // Reject oversized strings before allocating a substring or UTF-8/Base64 buffers.
        // The character bound also limits the allocation needed for the exact UTF-8 check.
        if (text.length > PAIRING_WRAPPER_MAX_BYTES || text.byteSize() > PAIRING_WRAPPER_MAX_BYTES) {
            throw PairingArtifactException("Pairing artifact text exceeds $PAIRING_WRAPPER_MAX_BYTES bytes")
        }
        if (!text.startsWith(PAIRING_WRAPPER_PREFIX)) {
            throw PairingArtifactException("Pairing artifact must start with prefix '$PAIRING_WRAPPER_PREFIX'")
        }
        val base64 = text.substring(PAIRING_WRAPPER_PREFIX.length)
        // Canonical base64url is unpadded: reject any padding character.
        if (base64.contains('=')) {
            throw PairingArtifactException("Pairing artifact base64url must be canonical (unpadded)")
        }
        val bytes = decodeBase64Url(base64)
        // Bound decoded bytes before UTF-8 decoding or JSON processing.
        if (bytes.size > PAIRING_WRAPPER_MAX_BYTES) {
            throw PairingArtifactException("Pairing artifact JSON exceeds $PAIRING_WRAPPER_MAX_BYTES bytes")
        }
        val jsonText = decodeStrictUtf8(bytes)
        validateStructure(jsonText)
        val element = try {
            json.parseToJsonElement(jsonText)
        } catch (e: SerializationException) {
            throw PairingArtifactException("Malformed pairing artifact JSON", e)
        }
        if (element !is JsonObject) {
            throw PairingArtifactException("Pairing artifact JSON must be an object")
        }
        val obj = element

        val versionField = obj["v"] as? JsonPrimitive
        val version = versionField?.takeUnless { it.isString }?.content?.toIntOrNull()
        if (version != PAIRING_WRAPPER_VERSION) {
            throw PairingArtifactException("Unsupported pairing wrapper version: $version")
        }

        val kind = obj.stringField("kind") ?: throw PairingArtifactException("Missing kind field")
        val mode = pairingModeFromString(obj.stringField("mode")
            ?: throw PairingArtifactException("Missing mode field"))
        val exchangeId = parseCanonicalUuid(obj.stringField("exchange_id"))
            ?: throw PairingArtifactException("Missing or non-canonical exchange_id field")
        val displayName = obj.stringField("display_name")
        val e2eeArtifact = obj.stringField("e2ee_artifact")

        val reference = obj.stringField("reference")?.let {
            parseCanonicalUuid(it) ?: throw PairingArtifactException("Non-canonical reference field")
        }
        val route = obj["route"]?.let { field ->
            val routeObj = field as? JsonObject
                ?: throw PairingArtifactException("Route field must be an object")
            val rawEndpoint = routeObj.stringField("endpoint")
            val endpoint = if (rawEndpoint == null) null else parseCanonicalUuid(rawEndpoint)
                ?: throw PairingArtifactException("Missing or non-canonical route endpoint field")
            RouteSection(
                origin = routeObj.stringField("origin"),
                endpoint = endpoint,
                fingerprint = routeObj.stringField("fingerprint")?.let(::validateFingerprint),
                linkCode = routeObj.stringField("link_code"),
            )
        }
        val sealedEnvelope = obj.stringField("sealed")
        if (mode == PairingMode.RouteOnly &&
            (sealedEnvelope == null || e2eeArtifact != null || route != null || displayName != null ||
                (kind == "response") != (reference != null))
        ) {
            throw PairingArtifactException("Route-only artifacts carry only a sealed envelope")
        }
        if (mode != PairingMode.RouteOnly && sealedEnvelope != null) {
            throw PairingArtifactException("sealed is only valid for route-only artifacts")
        }

        return when (kind) {
            "invitation" -> PairingArtifact.Invitation(
                exchangeId = exchangeId,
                mode = mode,
                displayName = displayName,
                e2eeArtifact = e2eeArtifact ?: if (mode == PairingMode.RouteOnly) null
                    else throw PairingArtifactException("Missing e2ee_artifact for invitation"),
                route = route,
                sealedEnvelope = sealedEnvelope,
            )
            "response" -> PairingArtifact.Response(
                exchangeId = exchangeId,
                reference = reference,
                mode = mode,
                displayName = displayName,
                e2eeArtifact = e2eeArtifact,
                route = route,
                sealedEnvelope = sealedEnvelope,
            )
            else -> throw PairingArtifactException("Unknown kind: $kind")
        }
    }

    /** Match the pinned E2EE IdentityId.toHex() representation without normalizing trust hints. */
    private fun validateFingerprint(value: String): String {
        if (value.length != 64 || value.any { it !in '0'..'9' && it !in 'a'..'f' }) {
            throw PairingArtifactException("Pairing fingerprint must be 32 bytes in lowercase hex")
        }
        return value
    }

    private fun JsonObject.stringField(name: String): String? {
        val field = this[name] ?: return null
        val primitive = field as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            throw PairingArtifactException("Pairing artifact field '$name' must be a string")
        }
        return primitive.content
    }

    private fun decodeBase64Url(input: String): ByteArray {
        if (input.isEmpty() || input.any {
                it !in 'A'..'Z' && it !in 'a'..'z' && it !in '0'..'9' && it != '-' && it != '_'
            }) {
            throw PairingArtifactException("Invalid pairing artifact Base64URL")
        }
        val bytes = try {
            Base64.getUrlDecoder().decode(input)
        } catch (e: IllegalArgumentException) {
            throw PairingArtifactException("Invalid pairing artifact Base64URL", e)
        }
        // Re-encoding also rejects nonzero unused bits in the final Base64 sextet.
        if (Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) != input) {
            throw PairingArtifactException("Pairing artifact base64url must be canonical (unpadded)")
        }
        return bytes
    }

    /** Strictly parses a canonical lowercase UUID (8-4-4-4-12, no braces or uppercase). */
    private fun parseCanonicalUuid(value: String?): UUID? = value?.takeIf { CANONICAL_UUID.matches(it) }?.let { UUID.fromString(it) }

    private fun pairingModeToString(mode: PairingMode): String = when (mode) {
        PairingMode.IdentityOnly -> "identity_only"
        PairingMode.Combined -> "combined"
        PairingMode.RouteOnly -> "route_only"
    }

    private fun pairingModeFromString(value: String?): PairingMode = when (value) {
        "identity_only" -> PairingMode.IdentityOnly
        "combined" -> PairingMode.Combined
        "route_only" -> PairingMode.RouteOnly
        else -> throw PairingArtifactException("Invalid pairing mode: $value")
    }

    /** UTF-8 that reports malformed/unmappable input instead of substituting replacement characters. */
    private fun decodeStrictUtf8(bytes: ByteArray): String {
        val decoder: CharsetDecoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            throw PairingArtifactException("Pairing artifact must be valid UTF-8", e)
        }
    }

    /**
     * Preflight adapted from WIRE's strict recursive-descent grammar. Only object keys are
     * materialized; the existing JSON decoder builds the tree after all structural checks.
     * Work counts values (including containers); the byte cap bounds lexical scanning.
     */
    private fun validateStructure(source: String) = validateStrictJson(source)

    internal class StructuralValidator(private val source: String) {
        private var pos = 0
        private var work = 0

        fun validate() {
            whitespace()
            value(1)
            whitespace()
            if (pos != source.length) invalid()
        }

        private fun value(depth: Int) {
            if (++work > PAIRING_WRAPPER_MAX_WORK) {
                throw PairingArtifactException("Pairing artifact JSON parser work bound exceeded")
            }
            whitespace()
            when (peek()) {
                '{' -> objectAt(depth)
                '[' -> arrayAt(depth)
                '"' -> string(false)
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                else -> number()
            }
        }

        private fun checkDepth(depth: Int) {
            if (depth > PAIRING_WRAPPER_MAX_DEPTH) {
                throw PairingArtifactException("Pairing artifact JSON nesting depth exceeded")
            }
        }

        private fun objectAt(depth: Int) {
            checkDepth(depth)
            expect('{')
            whitespace()
            if (take('}')) return
            val keys = mutableSetOf<String>()
            while (true) {
                whitespace()
                val key = string(true)!!
                if (!keys.add(key)) {
                    throw PairingArtifactException("Duplicate JSON object key")
                }
                whitespace()
                expect(':')
                value(depth + 1)
                whitespace()
                if (take('}')) return
                expect(',')
            }
        }

        private fun arrayAt(depth: Int) {
            checkDepth(depth)
            expect('[')
            whitespace()
            if (take(']')) return
            while (true) {
                value(depth + 1)
                whitespace()
                if (take(']')) return
                expect(',')
            }
        }

        private fun string(capture: Boolean): String? {
            expect('"')
            val result = if (capture) StringBuilder() else null
            while (pos < source.length) {
                val ch = source[pos++]
                when {
                    ch == '"' -> return result?.toString()
                    ch == '\\' -> {
                        val decoded = escape()
                        when (decoded.code) {
                            in 0xD800..0xDBFF -> {
                                // Match WIRE: escaped high surrogates require an escaped low surrogate.
                                expect('\\')
                                expect('u')
                                val low = hex4()
                                if (low.code !in 0xDC00..0xDFFF) invalid()
                                result?.append(decoded)?.append(low)
                            }
                            in 0xDC00..0xDFFF -> invalid()
                            else -> result?.append(decoded)
                        }
                    }
                    ch.code <= 0x1f -> invalid()
                    else -> result?.append(ch)
                }
            }
            invalid()
        }

        private fun escape(): Char {
            if (pos >= source.length) invalid()
            return when (val ch = source[pos++]) {
                '"', '\\', '/' -> ch
                'b' -> '\b'
                'f' -> '\u000c'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> hex4()
                else -> invalid()
            }
        }

        private fun hex4(): Char {
            var code = 0
            repeat(4) {
                if (pos >= source.length) invalid()
                val digit = when (val hex = source[pos++]) {
                    in '0'..'9' -> hex - '0'
                    in 'a'..'f' -> hex - 'a' + 10
                    in 'A'..'F' -> hex - 'A' + 10
                    else -> invalid()
                }
                code = (code shl 4) or digit
            }
            return code.toChar()
        }

        private fun number() {
            take('-')
            if (!take('0')) {
                if (peek() !in '1'..'9') invalid()
                digits()
            }
            if (take('.')) digits()
            if (take('e') || take('E')) {
                if (!take('+')) take('-')
                digits()
            }
        }

        private fun digits() {
            if (peek() !in '0'..'9') invalid()
            while (peek() in '0'..'9') pos++
        }

        private fun literal(text: String) {
            for (ch in text) expect(ch)
        }

        private fun whitespace() {
            while (pos < source.length && when (source[pos]) {
                ' ', '\t', '\n', '\r' -> true
                else -> false
            }) pos++
        }

        private fun peek(): Char = source.getOrNull(pos) ?: '\u0000'

        private fun take(ch: Char): Boolean {
            if (pos >= source.length || source[pos] != ch) return false
            pos++
            return true
        }

        private fun expect(ch: Char) {
            if (!take(ch)) invalid()
        }

        private fun invalid(): Nothing = throw PairingArtifactException("Malformed pairing artifact JSON")
    }

    private fun String.byteSize(): Long = toByteArray(Charsets.UTF_8).size.toLong()
}

/** Rejects duplicate keys, trailing text and anything outside the strict JSON grammar. */
internal fun validateStrictJson(source: String) = PairingArtifactCodec.StructuralValidator(source).validate()
