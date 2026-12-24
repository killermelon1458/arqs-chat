# IN-FIX · Inbound loss, early resend and error label

Owner decisions of 2026-12-24 (Agent Exchange `dd49b5c`), recorded in the technical specification. Closes the decided parts of IN-R1 and IN-R2.

**Ownership** · `core` acceptance and outbound; `android-runtime` acceptance, outbound, transport adapter and storage, with their tests; minimal callers in `runtime/platform`. Contract, schema or build changes need coordinator agreement.

**Deliverables** · (1) Deferral window at least seven days, or report the library limit. (2) Quota and clock drops recorded durably and exposed for the UI. (3) Bounded per-contact custody for paired but unpublished peers, seven days. (4) Route-pending packets stay unacknowledged. (5) One early resend per logical message after new authenticated communication from the recipient: new packet ID, same logical UUID, counted within the two automatic resubmissions. (6) The server's oversize HTTP 400 maps to `Oversize`, not `Invalid`.

**Not included** · ARQS repository or server changes. The inbox cursor or defer operation is a written proposal only.

**Validation** · Offline baseline in [build.md](../build.md), with negative, restart and bound tests; independent review.
