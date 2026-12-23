package us.voidpoint.arqs.chat.runtime.pairing

import java.time.Instant

/** Clock abstraction for pairing operations so tests can control time. */
interface PairingClock {
    fun nowMillis(): Long
    fun nowInstant(): Instant
}

class SystemPairingClock : PairingClock {
    override fun nowMillis(): Long = System.currentTimeMillis()
    override fun nowInstant(): Instant = Instant.now()
}

class FakePairingClock(var nowMillis: Long) : PairingClock {
    override fun nowMillis(): Long = nowMillis
    override fun nowInstant(): Instant = Instant.ofEpochMilli(nowMillis)
}
