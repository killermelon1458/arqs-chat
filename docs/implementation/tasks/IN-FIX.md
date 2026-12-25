# IN-FIX · Inbound loss, early resend and error label

Owner decisions of 2026-12-24 (Agent Exchange `dd49b5c`), recorded in the technical specification. Closes the decided parts of IN-R1 and IN-R2.

**Ownership** · `core` acceptance and outbound; `android-runtime` acceptance, outbound, transport adapter and storage, with their tests; minimal callers in `runtime/platform`. Contract, schema or build changes need coordinator agreement.

**Deliverables** · (1) Deferral window at least seven days, or report the library limit. (2) Quota and clock drops recorded durably and exposed for the UI. (3) Bounded per-contact custody for paired but unpublished peers, seven days. (4) Route-pending packets stay unacknowledged. (5) One early resend per logical message after new authenticated communication from the recipient: new packet ID, same logical UUID, counted within the two automatic resubmissions. (6) The server's oversize HTTP 400 maps to `Oversize`, not `Invalid`.

**Not included** · ARQS repository or server changes. The inbox cursor or defer operation is a written proposal only.

**Validation** · Offline baseline in [build.md](../build.md), with negative, restart and bound tests; independent review.

## Development acceptance (2026-12-24)

Review of `d74b48f1fd26fb43cf2ba72a4eb74bce7bc7758f`: no blocking findings, by inspection. Offline merged gate passed; integrated at `944f15cc25e62bde6483a652b14feceea5ce1e15`. No device or live-server run.

**Recorded choices** · No reseal is needed for resends (shown by test). The early resend waits until a message is 60 s old, and also applies to uncertain retries-exhausted messages.

**Follow-ups** · A returning peer's first receipt can trigger early resends for a whole backlog. A held message already accepted can be counted as lost if releasing its row fails. Packets from a superseded relationship are held, then reported expired. A rare nested-transaction path can acknowledge without a loss record. Held expiry trusts the wall clock. The cap is per relationship, not per contact. No test covers the 7-day config wiring.
