package us.voidpoint.arqs.chat.runtime.pairing

import java.time.Instant
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingBytes
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.runtime.pairing.v0375.PairingArtifact as OldArtifact
import us.voidpoint.arqs.chat.runtime.pairing.v0375.PairingArtifactCodec as OldCodec

/** The end of the invitation in the unsigned wrapper: only ever shown, and unknown to 0.37.5. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class StatedEndTest {
    private val alice = TestParty()
    private val bob = TestParty()
    private val lifetime = 600_000L

    @After fun tearDown() { alice.close(); bob.close() }

    private fun json(bytes: PairingBytes) =
        String(Base64.getUrlDecoder().decode(pairingText(bytes).removePrefix(PAIRING_WRAPPER_PREFIX)), Charsets.UTF_8)

    private fun wrap(json: String) =
        pairingBytes(PAIRING_WRAPPER_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray()))

    private val invitation by lazy { json(alice.export(alice.start(PairingMode.Combined))) }

    /** Alice's invitation, saying [value] about its end, or nothing. */
    private fun saying(value: String?): PairingBytes {
        val text = invitation
        val said = Regex(""","ends":\d+\}$""")
        assertTrue(text, said.containsMatchIn(text))
        return wrap(text.replace(said, if (value == null) "}" else ""","ends":$value}"""))
    }

    @Test
    fun theInvitationSaysItsEndAndStaysTheSameData() {
        val session = alice.start(PairingMode.Combined)
        val first = alice.export(session)
        alice.clock.nowMillis += 60_000
        alice.restart()
        assertEquals(pairingText(first), pairingText(alice.export(session)))
        val seen = bob.import(first)
        assertEquals(session.expiresAt!!.epochSecond, seen.statedEnd!!.epochSecond)
        bob.restart()
        assertEquals("kept", seen.statedEnd, bob.session(seen).statedEnd)
        val answer = PairingArtifactCodec().decode(pairingText(bob.export(bob.approve(seen, alice))))
        assertTrue(answer is PairingArtifact.Response)
        assertEquals(PairingStage.Paired, alice.approve(alice.import(bob.export(seen)), bob).stage)
    }

    @Test
    fun theFirstReleaseReadsTheNewInvitationAndTheOtherWayRound() {
        val invitation = pairingText(alice.export(alice.start(PairingMode.Combined)))
        val old = OldCodec().decode(invitation) as OldArtifact.Invitation
        val new = PairingArtifactCodec().decode(invitation) as PairingArtifact.Invitation
        assertEquals(new.exchangeId, old.exchangeId)
        assertEquals(new.e2eeArtifact, old.e2eeArtifact)
        assertEquals(new.displayName, old.displayName)
        assertEquals(new.route!!.fingerprint, old.route!!.fingerprint)
        // What 0.37.5 writes has no end, and is a complete invitation here.
        val written = OldCodec().encode(old)
        assertNull((PairingArtifactCodec().decode(written) as PairingArtifact.Invitation).endsAt)
        val seen = bob.import(pairingBytes(written))
        assertNull(seen.statedEnd)
        // The responses are the same bytes in both versions.
        val response = pairingText(bob.export(bob.approve(seen, alice)))
        assertEquals(response, OldCodec().encode(OldCodec().decode(response)))
        assertEquals(PairingStage.Paired, alice.approve(alice.import(pairingBytes(response)), bob).stage)
    }

    @Test
    fun onlyAPlausibleEndIsBelievedAndTheOwnLimitNeverFollowsIt() {
        val now = bob.clock.nowMillis
        fun seconds(fromNow: Long) = ((now + fromNow) / 1000).toString()
        val shown = mapOf(
            "same clock" to seconds(lifetime - 5_000), "nearly over" to seconds(2_000),
            "clocks slightly apart" to seconds(-20_000), "this clock two minutes ahead" to seconds(lifetime - 120_000),
        )
        val refused = mapOf(
            "this clock two minutes behind" to seconds(lifetime + 120_000), "in the past" to seconds(-120_000),
            "a day ahead" to seconds(-86_400_000), "a day behind" to seconds(86_400_000 + lifetime),
            "missing" to null, "text" to "\"${seconds(300_000)}\"", "null" to "null", "fraction" to "1.5",
            "exponent" to "1e9", "negative" to "-1", "zero" to "0", "too large" to "9".repeat(40),
            "largest" to Long.MAX_VALUE.toString(), "smallest" to Long.MIN_VALUE.toString(), "object" to "{}", "list" to "[1]",
        )
        for ((name, value) in shown + refused) {
            val session = bob.import(saying(value))
            assertEquals(name, Instant.ofEpochMilli(now + lifetime), session.expiresAt)
            assertEquals(name, if (name in shown) Instant.ofEpochSecond(value!!.toLong()) else null, session.statedEnd)
        }
        // A little late by this clock: shown, but never as more than the full time.
        assertEquals(Instant.ofEpochMilli(now + lifetime), bob.import(saying(seconds(lifetime + 20_000))).statedEnd)
    }

    @Test
    fun anEndThatHasPassedStopsNothingHere() {
        val session = bob.import(saying(((bob.clock.nowMillis + 5_000) / 1000).toString()))
        bob.clock.nowMillis += 60_000
        assertEquals(listOf(session.id), bob.coordinator.recoverPending().sessions.map { it.id })
        assertEquals(PairingStage.Paired, bob.approve(bob.session(session), alice).stage)
    }

    @Test
    fun theInvitingPhoneAloneDecidesWhetherItIsOver() {
        val invitation = alice.start(PairingMode.Combined)
        val text = json(alice.export(invitation))
        // Changed on the way to say that there is plenty of time.
        val later = (invitation.expiresAt!!.epochSecond + 25).toString()
        val seen = bob.import(wrap(text.replace(Regex(""""ends":\d+"""), """"ends":$later""")))
        val answer = bob.export(bob.approve(seen, alice))
        alice.clock.nowMillis = invitation.expiresAt!!.toEpochMilli()
        assertEquals(ErrorCode.Expired, alice.coordinator.importPairing(answer, us.voidpoint.arqs.chat.contract.PairingSource.Paste).rejected().code)
    }

    @Test
    fun anApprovalBeingRecordedIsToldApart() {
        val session = bob.import(alice.export(alice.start(PairingMode.Combined)))
        assertEquals(false, session.toView().approvalRecorded)
        assertEquals(true, session.copy(approval = ApprovalIntent(null, null, emptySet())).toView().approvalRecorded)
        assertEquals(false, bob.approve(session, alice).toView().approvalRecorded)
    }
}
