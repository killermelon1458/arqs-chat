package us.voidpoint.arqs.chat.runtime.security

import us.voidpoint.arqs.e2ee.ApplicationContext
import us.voidpoint.arqs.e2ee.E2ee
import us.voidpoint.arqs.e2ee.E2eeClock
import us.voidpoint.arqs.e2ee.E2eeConfig
import us.voidpoint.arqs.e2ee.E2eeException
import us.voidpoint.arqs.e2ee.ErrorCategory
import us.voidpoint.arqs.e2ee.android.AndroidE2ee
import us.voidpoint.arqs.e2ee.android.AndroidKeystoreKeyProtector
import us.voidpoint.arqs.e2ee.android.IdentityLoadException

/** Loading, creation and reset of the one local identity. All methods block. */
interface IdentityLifecycle {
    fun load(config: E2eeConfig): E2ee

    fun initialize(context: ApplicationContext, config: E2eeConfig): E2ee

    fun reset(context: ApplicationContext, config: E2eeConfig): E2ee
}

/**
 * The Android helpers of the pinned library: a missing Keystore key is only reported as lost after
 * spaced observations, and replaced wrapping keys are pruned from its own registry.
 */
class AndroidIdentityLifecycle(
    private val store: ChatE2eeSecurityStore,
    private val protector: AndroidKeystoreKeyProtector,
    private val clock: E2eeClock,
) : IdentityLifecycle {
    override fun load(config: E2eeConfig): E2ee = try {
        AndroidE2ee.load(store.store, protector, config, clock)
    } catch (e: IdentityLoadException) {
        // The engines classify [E2eeException]; a confirmed permanent key failure is identity loss.
        val cause = e.cause as? E2eeException
        if (e.keyFailure?.reason?.permanent == true) {
            throw E2eeException(ErrorCategory.IDENTITY_UNAVAILABLE, "identity key lost", e)
        }
        throw cause ?: E2eeException(e.category, "identity unavailable", e)
    }

    override fun initialize(context: ApplicationContext, config: E2eeConfig): E2ee =
        AndroidE2ee.initialize(store.store, protector, context, config, clock)

    // Nothing has to be redelivered: the application disables all old contacts itself after a reset.
    override fun reset(context: ApplicationContext, config: E2eeConfig): E2ee =
        AndroidE2ee.reset(store.store, protector, context, { }, config, clock)
}
