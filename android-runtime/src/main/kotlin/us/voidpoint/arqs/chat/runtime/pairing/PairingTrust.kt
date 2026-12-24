package us.voidpoint.arqs.chat.runtime.pairing

import us.voidpoint.arqs.chat.contract.Verification
import java.util.Locale

/**
 * How the user decided that the identity in an artifact belongs to the person they mean. Every
 * method is the user's own assertion and needs an explicit approval. None of them replaces the
 * signature, expiry, identity-binding or route checks.
 *
 * The shared [Verification] value maps each user-selected method into this PAIR policy type.
 */
enum class TrustMethod {
    /** The user scanned the code from the intended person's device. Proximity is not verified. */
    DirectDevice,

    /** The user chooses to trust the external channel that delivered the artifact. */
    TrustedChannel,

    /** The user compared the complete fingerprint obtained independently of the artifact. */
    IndependentFingerprint,
    ;

    companion object {
        fun of(verification: Verification): TrustMethod = when (verification) {
            Verification.InPerson -> DirectDevice
            Verification.TrustedChannel -> TrustedChannel
            Verification.IndependentFingerprint -> IndependentFingerprint
        }
    }
}

/** Accept the spacing, separators and case people use when copying a fingerprint. */
internal fun normalizeFingerprint(typed: String): String =
    typed.filterNot { it.isWhitespace() || it == ':' || it == '-' }.lowercase(Locale.ROOT)
