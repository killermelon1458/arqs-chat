# Room schema export (ChatDatabase)

This directory holds the generated, committed Room schema for the DB assignment
(`android-runtime/src/main/kotlin/us/voidpoint/arqs/chat/runtime/storage/ChatDatabase`).

## Schema version

- `databaseVersion = 1`. There is no prior app schema to migrate; no `Migration` is
  registered and destructive fallback is deliberately **not** enabled
  (`fallbackToDestructiveMigration` is never called). Opening a database whose
  `user_version` differs from 1 is rejected by Room rather than rebuilt.

## Owned tables (13)

`installation`, `contact`, `conversation`, `message`, `message_dedup`,
`message_tombstone`, `outbox`, `outbox_attempt`, `receipt_intent`, `server`,
`route`, `quarantine`, `cleanup_task`.

Key constraints, all enforced by the generated schema:

- `installation`: single row (`id = 1`).
- `contact`: `UNIQUE(activeIdentityId)` (nullable) gives one active contact per
  pinned identity; retired contacts keep `activeIdentityId = NULL`. `UNIQUE(conversationId)`.
- `message`: `UNIQUE(senderIdentityId, id)` gives identity-scoped logical message
  identity; `localOrder` is `INTEGER PRIMARY KEY AUTOINCREMENT` for stable local
  ordering.
- `message_dedup`: composite primary key
  `(recipientIdentityId, senderIdentityId, messageId)` scopes logical dedup to the
  local identity and authenticated sender identity only.
- `message_tombstone`: composite primary key `(senderIdentityId, messageId)`;
  tombstones outlive the deleted message row so deleted history never reappears.
- `outbox`: `UNIQUE(recipientIdentityId, kind, dedupeKey)` makes receipt/profile
  work items independently deduplicated. `outbox_attempt` keys `(outboxId,
  attemptNumber)` and records the exact sealed envelope, packet id, serialized
  submission, acceptance evidence, retry schedule/error and terminal condition per
  attempt.
- `receipt_intent`: `UNIQUE(recipientIdentityId, kind, targetMessageId)`.
- `server`: `UNIQUE(activeKey)` (nullable) gives one active configured server; the
  `credentialRef` column holds a reference only, never credential material.
- `route`: `UNIQUE(linkId)` and `UNIQUE(activeKey)` (nullable); V1 one active route
  per contact; `credentialRef`-style endpoint fields hold expected endpoints only.
- `quarantine`: bounded app-owned custody of encrypted bytes plus minimal metadata
  (received/deadline timestamps, contact/relationship hints, terminal flag). Capacity
  and expiry bookkeeping are enforced by `ChatStore` on top of this table; replay
  records are never evicted by this table.
- `cleanup_task`: durable route/server/contact/quarantine cleanup work items.

## DAO transaction seam (for the IN package)

`ChatStore` exposes synchronous DAOs plus the transaction seam:

- `ChatStore.inTransaction { ... }` — Room `runInTransaction`; all compound app
  writes (message + dedup + tombstone + outbox attempt + receipt intent) must be
  composed inside it so they are atomic.
- `ChatStore.supportDatabase(): SupportSQLiteDatabase` — `database.openHelper.writableDatabase`,
  for building the upstream E2EE `SupportSqliteStores` security store inside the same
  connection.
- `ChatStore.e2eeTransactionRunner(): TransactionRunner` — an adapter whose
  `runInTransaction(Callable)` delegates to `database.runInTransaction`, so the IN
  worker can pass it to the actual upstream E2EE transaction runner.

The synchronous DAOs (`AppDao`, `MessageDao`, `OutboxDao`, `TransportDao`) do not open
their own transactions; they join the caller's transaction. `insertMessageIfAbsent`,
`recordEvidence`, `recordOutboxAcceptance`, `recordReceiptIntentIfAbsent` and
`addQuarantine` are callable inside a transaction and are the durable receive-custody,
outbox, receipt-intent and quarantine primitives. DB alone does not execute the E2EE
runner; it only provides the seam above.

Generated code (`ChatDatabase_Impl`) and this version-1 schema are produced by Room KSP
and committed here so schema validation is reproducible.

Message rows and tombstones share the same local-identity, sender and logical-ID scope as dedup. Dedup records the generated message order in the caller transaction. Quarantine admission checks actual bytes, preserves an existing deadline on redelivery, and never evicts rows. The custody owner must establish safe release before calling the explicit removal method. Late outbox outcomes retain newer and terminal item state.
