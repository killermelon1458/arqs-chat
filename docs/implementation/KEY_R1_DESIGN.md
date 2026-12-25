# KEY-R1 design: one Keystore key for pairing-session rows

Status: **design only, not implemented.** Independent review and the decisions at the end come first. Base `cb89cba`; revised after independent review of `d898d24`; E2EE pinned at `8c83d1ae19816c28aa39c059b15addfeae95ae92`.

## Problem

`ChatStorePairingSessionStore` wraps every row with the identity's `AndroidKeystoreKeyProtector`. That protector creates a new key on every `wrap` (`arqs-e2ee.identity.<32 hex>`), its deletion is internal to the library, and the identity key has the same prefix.

The identity keeps that protector unchanged. Session rows get their own app-owned `KeyProtector`. No library change, no schema change.

## Key

- **Alias:** `arqs-chat.pairing-session.<32 lowercase hex>`, 16 random bytes from `SecureRandom`. It neither starts with nor is a prefix of `arqs-e2ee.`. One alias is *current*; all rows are wrapped with it.
- **Never a fixed alias.** `KeyGenerator` silently replaces an existing entry under the same alias. A replacement under a fixed name could destroy a key that the daemon merely failed to report, and would turn old rows into authentication failures (permanent) instead of "key not found".
- **Parameters** (the library defaults): AndroidKeyStore AES-256, encrypt and decrypt, GCM, no padding, randomized encryption required (Keystore picks the 12-byte IV), 128-bit tag. No user authentication, no unlocked-device requirement, no StrongBox.
- **Current-alias record:** session-table row `key:current`, the plaintext alias. `isSessionRow` must exclude the `key:` prefix. The value is untrusted: it is used only after a full match of `^arqs-chat\.pairing-session\.[0-9a-f]{32}$`, checked again inside each of `exists`, `get` and `generate`, so it can never name an identity key. A missing or non-matching value means "no current key".
- **Key source:** `exists` throws on any error that surfaces, but this is best effort: Android's `containsAlias` may answer false on a keystore daemon error, so "false" does not prove absence. Spaced confirmation and random aliases cover that case. `generate` refuses an alias that already exists (or whose existence cannot be checked).
- **Creation:** with no current key, a save generates a new random alias and records it, in one Room transaction. A rollback or crash can leave an unused key; no committed row names it. There is no half-created state to resume, so `generate` is never called for a recorded alias.
- **Locking:** the Room write transaction is the only lock for `key:current`, generation, wrapping and replacement. The protector has no monitor of its own, because `save` can already run inside an outer transaction and a second lock could deadlock. Order: coordinator lock, then Room transaction. `save` therefore wraps inside its transaction.
- **A recorded key is never regenerated.** See "Unusable key" for when a different alias replaces it.

## Cipher and row binding

Standard Keystore AES-GCM, with the same construction as the library and no new protocol.

- Blob: `0xC1 | aliasLen u8 | alias | ivLen u8 (=12) | iv | ciphertext||tag`. The first byte separates it from library blobs (`0x01`).
- GCM AAD: `"arqs-chat.pairing-session" | 0x00 | 0xC1 | aliasLen | alias | adLen u32 | associatedData`. `associatedData` stays the row's session UUID string, as today. Moving a blob to another row, or editing the version or alias, cannot yield plaintext.
- `unwrap` accepts any alias matching `^arqs-chat\.pairing-session\.[0-9a-f]{32}$`, not only the current one, so that rows written under an earlier key read again if that key returns.

## Failure classification

The protector reports failures as the store already reads them (`KeyUnavailableException`, with `KeystoreKeyException.keyNotFound` as cause), so `UnreadableSession`, the missing-key markers and both single-row quarantine calls keep their behavior.

| Observation | Exception | Store result on read |
| --- | --- | --- |
| Alias absent, or `getKey` returns null | temporary, `keyNotFound` | `Unavailable`; counts toward confirmation (3 observations, 5 minutes apart) |
| `UnrecoverableKeyException`, `ProviderException`, or any other load, lookup, init or cipher error | temporary | `Unavailable`; no count |
| `KeyPermanentlyInvalidatedException` (decrypt or encrypt init) | permanent | `KeyRejected` |
| `AEADBadTagException`; malformed blob; unknown version; alias outside the pattern | permanent | `KeyRejected` |
| Authenticated but undecodable | (store) | `Corrupt` |

Anything ambiguous is temporary. Generation failure is temporary.

**API 26 and 34.** One code path, no version branches.

- API 26: a busy or restarting keystore daemon can answer "not found" (library AR-05), so one such answer proves nothing.
- API 34 (keystore2): the same rule holds. The newer public `android.security.KeyStoreException` detail (API 33+) is not used to declare permanence.
- The key is not authentication-bound, so lock-screen changes should not invalidate it on either level. This is expected platform behavior, not measured here.

## Unusable key: one key affects every row

**What is affected:** every row under that key, including pending invitations and responses, route offers, pending cleanup and retained link IDs. Identity, trust, contacts, routes and history are stored elsewhere and are unaffected. Until resolved, saves fail and route cleanup stays outstanding.

**Probe.** A key is *missing* if it is absent, and *invalidated* if encrypt init throws `KeyPermanentlyInvalidatedException`. Every other failure is uncertain.

**Replacement without user action.** When a save finds the current key K missing or invalidated, and no unquarantined row with a UUID identifier names K in its header, it records a new alias. Nothing readable or unresolved depends on K. Otherwise the save fails and only the explicit action below can unblock it.

**Explicit action,** `quarantineLostSessionKey(rowIds, consequence)`, under the coordinator lock, in one transaction. `rowIds` is the set returned by the preview `lostSessionKeyPairings()`; if the rows that qualify differ from it in any way, refuse and set nothing aside:

1. Group the unquarantined UUID rows by the session alias in their blob header (the current one or an earlier one).
2. An alias K is eligible if either:
   - **confirmed missing:** at least one of its rows is `keyMissingConfirmed`, and every one either fails now with `keyNotFound` and is confirmed, or fails permanently; or
   - **invalidated:** the probe reports K invalidated, and every row fails permanently.

   Permanently failing rows never cause a refusal. A row that reads, fails in another temporary way, or is not yet confirmed makes its alias ineligible.
3. If no alias is eligible, refuse and change nothing.
4. For each row of each eligible alias, write the usual quarantine record (`KeyMissing` for confirmed-missing rows, `KeyRejected` for permanent failures; contested relationships, contemporary sessions).
5. If the current alias was eligible, remove `key:current`. The next save creates a new key, so setting rows aside does not depend on generation working.

The UI shows the number of affected pairings and the `LostKeyConsequence` text once. Row bytes are never changed, **no key is deleted**, and if a missing key returns its rows read again and their records stop applying (existing behavior). Non-UUID rows and legacy rows use the existing single-row calls.

**Accepted limit (V1): persistent uncertain failures.** If a key exists but Keystore keeps failing ambiguously (`UnrecoverableKeyException`, `ProviderException`), nothing proves it is lost. It stays temporary: saves fail, pairing is blocked for as long as the failure lasts, rows are kept, and no replacement or bulk action applies. A reboot or system update may clear it; otherwise the only remedy is clearing app data, which also resets identity. An explicit "replace the failing key" action is left until such a failure is observed.

**Lasting effect of quarantine,** existing rules applied to more rows: relationships that existed at quarantine stay contested, and under R5 each quarantined row may hold an outstanding offer, so candidate links are retained and disclosed rather than revoked.

## Errors shown to the user

Today a permanent `wrap` failure reaches `PairingCoordinator.toChatError` as `KeyUnavailableException` and becomes `IdentityLost`. That must not happen for the session key. The store converts every session-key `wrap` failure to its own `PairingSessionKeyException(resolutionNeeded)`, with no `KeyUnavailableException` passing through.

| Case | Code | Retryable | Next action |
| --- | --- | --- | --- |
| Save fails, resolution needed: key invalidated, or missing with a confirmed row | `KeyUnavailable` | no | `Review` |
| Save fails otherwise | `KeyUnavailable` | yes | `Retry` |
| Unreadable row, `keyMissingConfirmed` | `KeyUnavailable` | no | `Review` |
| Unreadable row, otherwise | unchanged | | |

`IdentityLost` remains for identity-protector failures only. Coordinator tests cover each row of the table.

## Deletion

**The new code cannot delete any key.** Its key-source interface has only `exists`, `get` and `generate`; V1 never deletes a session key, including retired ones. `generate` rejects aliases outside the pattern and existing aliases, so it cannot overwrite an identity key. No code enumerates or deletes by prefix. A build check (a JVM test scanning `app` and `android-runtime` main sources) fails on any `deleteEntry`. The library keeps sole control of `arqs-e2ee.*`.

Cost: an unused key per replacement or rolled-back creation. Uninstalling or clearing app data removes all of them.

## Migration and leftover keys

No release has shipped, but development installs hold rows wrapped as `arqs-e2ee.identity.*`.

- **Read-only fallback:** `unwrap` passes blobs starting `0x01` to the existing library protector. The session protector is given only that protector's `unwrap` function, not the object, so it cannot wrap with it. `wrap` always writes the new format, so a row moves when it is next saved. No eager rewrite. Failures keep their current classification. Rows that are never saved again keep their old key.
- Old rows do not take part in the bulk action (not a session alias); the single-row calls cover them.
- **Leftover per-row keys stay.** Superseded aliases are recorded nowhere, share the identity prefix, and have no public deletion. Deleting them would add the capability this design removes. Clearing app data is the cleanup for a development install.
- An older APK cannot read new rows; do not downgrade a development install without clearing it.

## Tests

JVM, with an in-memory key source behind the same interface, so the real framing and classification run:

1. Round trip; many saves create exactly one key. Saves inside an outer transaction and concurrent first saves give one key and do not deadlock; a rolled-back first save leaves no record.
2. Swapped row ID, edited alias, version, IV or ciphertext: no plaintext, expected classification. A `0xC1` to `0x01` flip reaches the legacy unwrap and is rejected as permanent.
3. Each classification line: temporary errors change no row and add no count; `keyNotFound` counts.
4. Tampered `key:current` (identity alias, other text, another well-formed session alias): the identity alias never reaches the source; no key is overwritten. `generate` refuses an existing alias; `exists` errors do not read as absent.
5. Missing key with several rows: saves fail and no key is made; the bulk action refuses before confirmation; a readable or temporarily failing row blocks its alias, a corrupt or non-UUID row does not; after confirmation it quarantines once, keeps bytes, and a new pairing works. Repeating it is refused without change. Also for a confirmed-missing alias that is no longer current.
6. Invalidated current key: with no unquarantined row naming it, replaced by the next save; with rows, saves report `Review`, the bulk action sets them aside, then pairing works.
7. Persistent `UnrecoverableKeyException`/`ProviderException`: `Retry`, no replacement, bulk action refused, rows unchanged.
8. Coordinator error mapping, never `IdentityLost`.
9. Old key returns: rows readable, then rewrapped with the current key on save.
10. Legacy row reads and is rewrapped; legacy missing key still counts.
11. No-`deleteEntry` check; existing quarantine and recovery tests pass.

Device, API 26 and API 34:

1. Real Keystore round trip across process restart; alias count grows by exactly one over a full two-party pairing, and `arqs-e2ee.identity.*` does not grow from session saves.
2. Test deletes the session alias: rows report `keyNotFound`, the identity still loads, the bulk action (test clock) recovers. The androidTest delete helper refuses any alias outside the session pattern or not created by that test.
3. The identity alias set is unchanged by every case above.

Real daemon failures and invalidation of this key cannot be produced reliably on a device; record them as covered by JVM tests only.

## Files to change

Paths are under `android-runtime/src/main/kotlin/us/voidpoint/arqs/chat/runtime/`.

| File | Change | Owner |
| --- | --- | --- |
| `security/PairingSessionKeyProtector.kt` (new) | Framing, classification, probe, key source, `key:current`, legacy unwrap | PAIR |
| `pairing/PairingSessionStore.kt` | Exclude `key:` rows; wrap inside the transaction; bulk quarantine and replacement rules; `PairingSessionKeyException` | PAIR |
| `pairing/PairingCoordinator.kt` | Explicit action; error mapping; pass the session protector to the store | PAIR |
| `platform/ChatRuntime.kt`, `platform/AndroidChatRuntime.kt` | Separate `sessionKeyProtector` dependency | Coordinator |
| `src/test`, `src/androidTest` | Tests above | PAIR |
| Pairing and Identity Specification | Cover the one explicit action that may set aside many rows of confirmed-missing or invalidated keys, and replacement of such a key without user action when no unquarantined row names it | Coordinator |

The UI surface for the action belongs to UI/WIREUP. Until it exists, a lost key is reported but cannot be resolved by the user.

## Decisions needing the owner

The independent review of `d898d24` agreed with the recommendation on 1 to 3.

1. **One action for all rows** of confirmed-missing or invalidated keys, showing the affected count, and replacement without user action only when no unquarantined row names the key; amend the specification to cover both. Recommended: yes.
2. **Development installs:** keep the read-only legacy fallback (recommended), or drop it and clear app data, which also resets identity and pairings.
3. **Leftover per-row keys:** leave them until app data is cleared. Recommended: yes.
4. **Accepted limit:** a Keystore key that keeps failing ambiguously blocks pairing until the platform recovers or app data is cleared. Recommended: accept for V1.
