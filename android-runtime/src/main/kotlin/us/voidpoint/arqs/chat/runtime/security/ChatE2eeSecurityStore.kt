package us.voidpoint.arqs.chat.runtime.security

import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.e2ee.android.SupportSqliteStores
import us.voidpoint.arqs.e2ee.store.SecurityStore
import us.voidpoint.arqs.e2ee.store.TransactionBody

/**
 * E2EE security store backed by the application's shared Room database. Shares the
 * [ChatStore.supportDatabase] connection and [ChatStore.e2eeTransactionRunner] transaction boundary
 * so [us.voidpoint.arqs.e2ee.E2ee.acceptVerified] and the application's DAO writes commit in ONE
 * transaction. Creates (idempotently) the `arqs_e2ee_*` tables outside the Room schema; Room owns
 * schema version 1 and is unaware of these tables, so no shared schema change is required.
 */
class ChatE2eeSecurityStore(private val chatStore: ChatStore) : SecurityStore {
    internal val store: us.voidpoint.arqs.e2ee.android.AndroidSqliteSecurityStore by lazy {
        SupportSqliteStores.create(chatStore.supportDatabase(), chatStore.e2eeTransactionRunner())
    }

    override fun <T> inTransaction(body: TransactionBody<T>): T = store.inTransaction(body)
}
