package us.voidpoint.arqs.chat.runtime.pairing

import java.util.Locale

/** Accept the spacing, separators and case people use when copying a fingerprint. */
internal fun normalizeFingerprint(typed: String): String =
    typed.filterNot { it.isWhitespace() || it == ':' || it == '-' }.lowercase(Locale.ROOT)
