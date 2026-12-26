package us.voidpoint.arqs.chat.core.lifecycle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NamesTest {
    private fun fp(prefix: String) = prefix.padEnd(64, '0')
    private fun contact(id: String, peer: String?, nickname: String? = null, identity: String = fp(id)) =
        NamedContact(id, identity, peer, nickname)

    @Test fun distinctSuppliedNamesAreShownAsSupplied() {
        assertEquals(mapOf("a" to "Bob", "b" to "Carol"), effectiveLabels(listOf(contact("a", " Bob "), contact("b", "Carol"))))
    }

    @Test fun duplicatesAreDisambiguatedAndThePrefixGrows() {
        val labels = effectiveLabels(
            listOf(contact("a", "Bob", identity = fp("aaaaaaaa1")), contact("b", "bob", identity = fp("aaaaaaaa2"))),
        )
        assertEquals("Bob (aaaaaaaa1000)", labels["a"])
        assertEquals("bob (aaaaaaaa2000)", labels["b"])
    }

    @Test fun aRemoteRenameNeverOverwritesANickname() {
        val labels = effectiveLabels(listOf(contact("a", "Dan", "Sam"), contact("b", "SAM")))
        assertEquals("Sam", labels["a"])
        assertEquals("SAM (b0000000)", labels["b"])
    }

    @Test fun unnamedContactsUseTheirFingerprintPrefix() {
        assertEquals("c0000000", effectiveLabels(listOf(contact("c", "  ")))["c"])
    }

    @Test fun nicknameComparisonIgnoresCaseSpaceAndNormalForm() {
        val contacts = listOf(contact("a", "Zoé"), contact("b", "Dan"), contact("c", "Robert", "Bert"))
        assertTrue(nicknameTaken(contacts, "b", "  ZOE\u0301 "))
        assertTrue(nicknameTaken(contacts, "b", "bert"))
        assertFalse("a supplied name hidden by a nickname is free", nicknameTaken(contacts, "b", "Robert"))
        assertFalse("own name", nicknameTaken(contacts, "a", "zoé"))
    }

    @Test fun pastIdentitiesStayDistinguishable() {
        assertEquals(Attribution.Own, attribute(fp("1"), fp("1"), fp("2")))
        assertEquals(Attribution.Contact, attribute(fp("2"), fp("1"), fp("2")))
        assertEquals(Attribution.PreviousIdentity("30000000"), attribute(fp("3"), fp("1"), fp("2")))
    }

    @Test
    fun directionControlsDoNotMakeANameDifferent() {
        val labels = effectiveLabels(
            listOf(
                NamedContact("a", "aaaaaaaa11111111", "x", "Sam"),
                NamedContact("b", "bbbbbbbb22222222", "\u200eSa\u200bm\u202c", null),
            ),
        )
        assertEquals("Sam (bbbbbbbb)", labels["b"])
    }

    @Test
    fun aLongSharedNameStillShowsWhatTellsItApart() {
        val long = "Alexandra ".repeat(10).trim()
        val labels = effectiveLabels(
            listOf(NamedContact("a", "aaaaaaaa11111111", long, null), NamedContact("b", "bbbbbbbb22222222", long, null)),
        )
        assertTrue(labels.getValue("b"), labels.getValue("b").length <= 36 && labels.getValue("b").endsWith("(bbbbbbbb)"))
    }
}
