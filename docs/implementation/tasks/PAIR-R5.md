# PAIR-R5 · Qualify authenticated route repair

> **Historical.** This route repair was never switched on and was removed in 0.29.0. [Fix link](../FIX_LINK_DESIGN.md) replaces it.

**Prerequisite** · PAIR-R12 and PAIR-R3 integrated (R5 needs published contacts, recovery and route generations); route-offer wire shape and shared seams reviewed. The wire-shape design and its review can start before R3 is accepted. Nothing from UI, INT or WIREUP is required.

**Ownership** · PAIR route coordinator, pairing/session/artifact code and tests. Shared contract/schema changes require coordinator approval. Independent security reviewer must not implement the change being reviewed.

**Scope** · Resolve review finding R5. After combined identity approval, route failure or link-code expiry must be recoverable without replacing cryptographic identity trust. Complete authenticated route repair or an equivalent authenticated re-offer. Require user approval of the exact offer/response, pinned identity binding, expected exchange/mode, expiry, configured origin, endpoint pair, active bidirectional link ID and current route/contact generation. Fingerprint comparison alone does not authenticate unsigned route fields.

**Acceptance** · Test both parties, lost/expired redemption, duplicate/uncertain outcomes, wrong origin/endpoint/link/direction, stale generation, restart, block/disconnect/remove, cancellation and ownership-safe cleanup. Trust remains intact on route failure. No new trust, identity rotation or queued-send release based only on relay state. Use fake transport for bounded qualification; any additional live/device test requires recorded authorization and cleanup procedures.

**Release gate** · Mandatory V1 release requirement. Keep `routeOnlyEnabled` false until the implementation passes the complete targeted suite and a separate independent security review records qualification. No development acceptance or compile/test count alone enables it.

**Design proposal** · [PAIR_R5_DESIGN.md](../PAIR_R5_DESIGN.md), awaiting owner decisions and review.
