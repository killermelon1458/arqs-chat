package us.voidpoint.arqs.chat.core.ports

import java.security.MessageDigest
import java.util.UUID

/** Advertised by a build that understands group protocol 1. Not in [CHAT_FEATURES] while groups are gated off. */
const val GROUP_FEATURE = "group1"

const val GROUP_MIN_MEMBERS = 3
const val GROUP_MAX_MEMBERS = 16

/** Longest group name and longest member name in an invitation, in UTF-8 bytes. */
const val GROUP_NAME_MAX_BYTES = 128

/** Longest encoded invitation, vote, end or control acknowledgement. */
const val GROUP_CONTROL_MAX_BYTES = 16 * 1024

private val HEX64 = Regex("[0-9a-f]{64}")

/** A full identity fingerprint, and also the form of a group ID. */
fun isFingerprint(value: String): Boolean = HEX64.matches(value)

/**
 * The immutable roster of a group. It exists only when valid: [groupId] is derived from the other
 * fields, [members] are sorted, unique and include [creator], and [nonce] is a random UUID.
 */
class GroupDescriptor private constructor(
    val creator: String,
    val nonce: UUID,
    val members: List<String>,
    val groupId: String,
) {
    override fun equals(other: Any?): Boolean = other is GroupDescriptor && other.groupId == groupId
    override fun hashCode(): Int = groupId.hashCode()
    override fun toString(): String = "GroupDescriptor(members=${members.size})"

    companion object {
        /** A new roster in canonical order, or null when it is not a valid one. */
        fun create(creator: String, members: Collection<String>, nonce: UUID = UUID.randomUUID()): GroupDescriptor? =
            of(creator, nonce, members.sorted())

        /** [members] exactly as given, which must already be canonical; null otherwise. */
        fun of(creator: String, nonce: UUID, members: List<String>): GroupDescriptor? {
            if (nonce.version() != 4 || nonce.variant() != 2) return null
            if (members.size !in GROUP_MIN_MEMBERS..GROUP_MAX_MEMBERS || creator !in members) return null
            if (!members.all(::isFingerprint)) return null
            if (members.zipWithNext().any { (a, b) -> a >= b }) return null
            val canonical = buildString {
                append("arqs-chat/group/v1\n").append(creator).append('\n').append(nonce).append('\n')
                members.forEach { append(it).append('\n') }
            }
            val id = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.US_ASCII))
                .joinToString("") { "%02x".format(it) }
            return GroupDescriptor(creator, nonce, members.toList(), id)
        }
    }
}
