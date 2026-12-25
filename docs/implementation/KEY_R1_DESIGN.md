# KEY-R1 design: one Keystore key for pairing-session rows

Status: **design only, not implemented.** Independent review and the decisions at the end come first. Base `cb89cba`; E2EE pinned at `8c83d1ae19816c28aa39c059b15addfeae95ae92`.

## Problem

`ChatStorePairingSessionStore` wraps every row with the identity's `AndroidKeystoreKeyProtector`. That protector creates a new key on every `wrap` (`arqs-e2ee.identity.<32 hex>`), its deletion is internal to the library, and the identity key has the same prefix.

The identity keeps that protector unchanged. Session rows get their own app-owned `KeyProtector`. No library change, no schema change.

## Key

- **Alias:** `arqs-chat.pairing-session.<32 lowercase hex>`, 16 random bytes from `SecureRandom`. It neither starts with nor is a prefix of `arqs-e2ee.`. One alias is *current*; all rows are wrapped with it.
- **Never a fixed alias.** `KeyGenerator` silently replaces an existing entry under the same alias. A replacement under a fixed name could destroy a key that the daemon merely failed to report, and would turn old rows into authentication failures (permanent) instead of "key not found".
- **Parameters** (the library defaults): AndroidKeyStore AES-256, encrypt and decrypt, GCM, no padding, randomized encryption required (Keystore picks the 12-byte IV), 128-bit tag. No user authentication, no unlocked-device requirement, no StrongBox.
- **Current-alias record:** session-table row `key:current`, plaintext `{alias, state}`. It holds an identifier only. `isSessionRow` must exclude the `key:` prefix.
- **Creation,** serialized within the process: commit `{new alias, creating}`, generate the key, commit `ready`. On finding `creating`, mark it `ready` if the alias exists, otherwise generate under it. No row can reference a `creating` key, so this is safe even if "does not exist" was wrong, and a crash leaves no orphan.
- **A `ready` key is never regenerated.** If it is not found, `wrap` and `unwrap` fail; see "Lost key".
- A missing or unparseable `key:current` gets a new random alias. Nothing is overwritten, and rows name their own alias.

## Cipher and row binding

Standard Keystore AES-GCM, with the same construction as the library and no new protocol.

- Blob: `0xC1 | aliasLen u8 | alias | ivLen u8 (=12) | iv | ciphertext||tag`. The first byte separates it from library blobs (`0x01`).
- GCM AAD: `"arqs-chat.pairing-session" | 0x00 | 0xC1 | aliasLen | alias | adLen u32 | associatedData`. `associatedData` stays the row's session UUID string, as today. Moving a blob to another row, or editing the version or alias, cannot yield plaintext.
- `unwrap` accepts any alias matching `^arqs-chat\.pairing-session\.[0-9a-f]{32}$`, not only the current one, so that rows written under an earlier key read again if that key returns.

## Failure classification

The protector reports failures exactly as the store already reads them (`KeyUnavailableException`, with `KeystoreKeyException.keyNotFound` as cause), so `UnreadableSession`, the missing-key markers and both quarantine calls keep their behavior.

| Observation | Exception | Store result |
| --- | --- | --- |
| Alias absent, or `getKey` returns null | temporary, `keyNotFound` | `Unavailable`; counts toward confirmation (3 observations, 5 minutes apart) |
| Load, lookup, init or cipher error other than those below | temporary | `Unavailable`; no count |
| `KeyPermanentlyInvalidatedException` | permanent | `KeyRejected` |
| `AEADBadTagException`; malformed blob; unknown version; alias outside the pattern | permanent | `KeyRejected` |
| Authenticated but undecodable | (store) | `Corrupt` |

Anything ambiguous is temporary. Generation failure is temporary.

**API 26 and 34.** One code path, no version branches.

- API 26: a busy or restarting keystore daemon can answer "not found" (library AR-05), so one such answer proves nothing. `UnrecoverableKeyException` and `ProviderException` are ambiguous and therefore temporary.
- API 34 (keystore2): the same rule holds. The newer public `android.security.KeyStoreException` detail (API 33+) is not used to declare permanence.
- The key is not authentication-bound, so lock-screen changes should not invalidate it on either level. This is expected platform behavior, not measured here; the device tests cover what they can.

## Lost key: one key affects every row

**What is affected:** every row under that key, including pending invitations and responses, route offers, pending cleanup and retained link IDs. Identity, trust, contacts, routes and history are stored elsewhere and are unaffected. Until resolved, saves fail and route cleanup stays outstanding.

**Detection.** Unchanged per-row counting. One scan reads every row, so the rows reach `keyMissingConfirmed` together. Nothing is quarantined automatically.

**Resolution in one explicit action,** `quarantineLostSessionKey(consequence)`, under the coordinator lock:

1. Take the rows that are not already quarantined and whose blob names the current alias K. The alias is read from the blob header.
2. Require a non-empty set in which every row, read again now, fails with `keyNotFound` and is confirmed. If any row reads, or fails in another temporary way, refuse and change nothing.
3. In one transaction, write the usual quarantine record (`KeyMissing`, contested relationships, contemporary sessions) for every row in the set, and set `key:current` to `{new alias, creating}`.
4. Generate the new key. If this fails, the `creating` state is resumed later.

The UI shows the number of affected pairings and the existing `LostKeyConsequence` text once. Row bytes are never changed, K is never deleted, and if K returns the rows read again and their records stop applying (existing behavior). The single-row `quarantineLostKeySession` stays.

**Replacement without user action** is allowed only when no unquarantined row names K (nothing stored, or every such row already set aside). `wrap` failing with `keyNotFound` then starts a new alias. Nothing is discarded: no readable or unresolved evidence depends on K, and K is not deleted. In every other case only the explicit action replaces the key.

**Lasting effect, unchanged rules applied to more rows:** relationships that existed at quarantine stay contested, and under R5 each quarantined row may hold an outstanding offer, so candidate links are retained and disclosed rather than revoked.

## Deletion

**The new code cannot delete any key.** Its key-source interface has only `exists`, `get` and `generate`; V1 never deletes a session key, including retired ones. `generate` rejects aliases outside the pattern above, so it cannot overwrite an identity key. No code enumerates or deletes by prefix. The library keeps sole control of `arqs-e2ee.*`.

Cost: at most one unused key per replacement. Uninstalling or clearing app data removes all of them.

## Migration and leftover keys

No release has shipped, but development installs hold rows wrapped as `arqs-e2ee.identity.*`.

- **Read-only fallback:** `unwrap` passes blobs starting `0x01` to the existing library protector. `wrap` always writes the new format, so a row moves when it is next saved. No eager rewrite. Failures keep their current classification. Rows that are never saved again keep their old key.
- Old rows do not take part in the bulk action (each has its own alias); the single-row call covers them.
- **Leftover per-row keys stay.** Superseded aliases are recorded nowhere, share the identity prefix, and have no public deletion. Deleting them would add the capability this design removes. Clearing app data is the cleanup for a development install.
- An older APK cannot read new rows; do not downgrade a development install without clearing it.

## Tests

JVM, with an in-memory key source behind the same interface, so the real framing and classification run:

1. Round trip; many saves create exactly one key.
2. Swapped row ID, edited alias, version, IV or ciphertext: no plaintext, expected classification.
3. Each table line: temporary errors change no row and add no count; `keyNotFound` counts.
4. Creation interrupted after each step, then resumed; concurrent first saves give one key.
5. Lost key with several rows: saves fail and no key is made; the bulk action refuses before confirmation, or if one row reads or fails otherwise; after confirmation it quarantines all rows once, keeps their bytes, creates one new key, and a new pairing works. Repeating it is rejected without change.
6. Lost key with no unquarantined rows: replaced automatically. With one: not replaced.
7. Old key returns: rows readable, then rewrapped with the current key on save.
8. Legacy `0x01` row reads and is rewrapped; legacy missing key still counts.
9. The source sees no alias outside the prefix; existing quarantine and recovery tests pass.

Device, API 26 and API 34:

1. Real Keystore round trip across process restart; alias count grows by exactly one over a full two-party pairing, and `arqs-e2ee.identity.*` does not grow from session saves.
2. Test deletes the session alias: rows report `keyNotFound`, the identity still loads, the bulk action (test clock) recovers.
3. The identity alias set is unchanged by every case above.

A genuine daemon failure cannot be produced reliably; record that as untested.

## Files to change

Paths are under `android-runtime/src/main/kotlin/us/voidpoint/arqs/chat/runtime/`.

| File | Change | Owner |
| --- | --- | --- |
| `security/PairingSessionKeyProtector.kt` (new) | Framing, classification, key source, `key:current`, legacy fallback | PAIR |
| `pairing/PairingSessionStore.kt` | Exclude `key:` rows; bulk quarantine and replacement rules | PAIR |
| `pairing/PairingCoordinator.kt` | Explicit action; pass the session protector to the store | PAIR |
| `platform/ChatRuntime.kt`, `platform/AndroidChatRuntime.kt` | Separate `sessionKeyProtector` dependency | Coordinator |
| `src/test`, `src/androidTest` | Tests above | PAIR |
| Pairing and Identity Specification | State that one explicit action may set aside every row of one confirmed-missing key | Coordinator |

The UI surface for the action belongs to UI/WIREUP. Until it exists, a lost key is reported but cannot be resolved by the user.

## Decisions needing the owner

1. **One action for all rows** of a confirmed-missing key, and automatic replacement only when no unquarantined row names it. Recommended: yes.
2. **Development installs:** keep the read-only legacy fallback (recommended), or drop it and clear app data, which also resets identity and pairings.
3. **Leftover per-row keys:** leave them until app data is cleared. Recommended: yes.
