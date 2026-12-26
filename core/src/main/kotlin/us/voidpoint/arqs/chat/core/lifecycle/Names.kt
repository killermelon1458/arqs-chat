package us.voidpoint.arqs.chat.core.lifecycle

import java.text.Normalizer
import java.util.Locale

/** Longest local nickname or own display name, matching the profile wire bound. */
const val MAX_NAME_BYTES = 256

private const val FINGERPRINT_PREFIX = 8

/** A shared name is cut to this when a fingerprint follows it, so that the fingerprint stays on screen. */
private const val SHOWN_NAME = 24

/** Characters that reorder or hide text, which could make one label look like another. */
private val HIDDEN = Regex("[\\u061C\\u200B\\u200E\\u200F\\u2028-\\u202E\\u2060\\u2066-\\u2069\\uFEFF]")

private fun shortened(name: String): String {
    if (name.length <= SHOWN_NAME) return name
    val end = if (Character.isHighSurrogate(name[SHOWN_NAME - 2])) SHOWN_NAME - 2 else SHOWN_NAME - 1
    return name.substring(0, end).trimEnd() + "\u2026"
}

/** Case-insensitive, trimmed, normalized comparison key. The chosen spelling is what is displayed. */
fun nameKey(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFKC)
    .uppercase(Locale.ROOT).lowercase(Locale.ROOT).trim()

data class NamedContact(val id: String, val identity: String, val peerName: String?, val nickname: String?)

/**
 * Effective local label per contact ID. A nickname is shown as chosen. Supplied names that clash
 * with each other or with a nickname get a fingerprint prefix, extended until unique; the prefix is
 * a display aid, not authentication.
 */
fun effectiveLabels(contacts: List<NamedContact>): Map<String, String> {
    val labels = HashMap<String, String>()
    val automatic = ArrayList<NamedContact>()
    for (contact in contacts) {
        val nickname = contact.nickname
        if (nickname != null) labels[contact.id] = nickname else automatic += contact
    }
    val nicknames = labels.values.mapTo(HashSet()) { nameKey(it) }
    val base = automatic.associate { it.id to it.peerName?.replace(HIDDEN, "")?.trim()?.ifEmpty { null } }
    val shared = base.values.filterNotNull().groupingBy { nameKey(it) }.eachCount()
    val length = HashMap<String, Int>()
    for (contact in automatic) {
        val name = base[contact.id]
        if (name == null) length[contact.id] = FINGERPRINT_PREFIX
        else if (shared.getValue(nameKey(name)) > 1 || nameKey(name) in nicknames) {
            length[contact.id] = FINGERPRINT_PREFIX
        }
    }
    fun label(contact: NamedContact): String {
        val name = base[contact.id]
        val prefix = length[contact.id]?.let { contact.identity.take(it) } ?: return checkNotNull(name)
        return if (name == null) prefix else "${shortened(name)} ($prefix)"
    }
    while (true) {
        automatic.forEach { labels[it.id] = label(it) }
        val counts = labels.values.groupingBy { nameKey(it) }.eachCount()
        var extended = false
        for (contact in automatic) {
            if (counts.getValue(nameKey(labels.getValue(contact.id))) == 1) continue
            val current = length[contact.id]
            if (current != null && current >= contact.identity.length) continue
            length[contact.id] = current?.plus(4) ?: FINGERPRINT_PREFIX
            extended = true
        }
        if (!extended) return labels
    }
}

/**
 * True when [nickname] would not be unique for [contactId]: it matches another contact's nickname,
 * supplied name or current label.
 */
fun nicknameTaken(contacts: List<NamedContact>, contactId: String, nickname: String): Boolean {
    val key = nameKey(nickname)
    val labels = effectiveLabels(contacts.filter { it.id != contactId })
    return contacts.any {
        it.id != contactId &&
            (nameKey(it.nickname ?: it.peerName.orEmpty()) == key || nameKey(labels.getValue(it.id)) == key)
    }
}

/** Who a history entry belongs to. Past identities stay distinguishable from the current one. */
sealed interface Attribution {
    data object Own : Attribution
    data object Contact : Attribution
    data class PreviousIdentity(val fingerprintPrefix: String) : Attribution
}

fun attribute(senderIdentity: String, localIdentity: String, contactIdentity: String): Attribution = when (senderIdentity) {
    localIdentity -> Attribution.Own
    contactIdentity -> Attribution.Contact
    else -> Attribution.PreviousIdentity(senderIdentity.take(FINGERPRINT_PREFIX))
}
