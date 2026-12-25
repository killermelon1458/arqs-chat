# UI · Build production Compose UI


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Claude / UI and accessibility reviewer. Allowed files: :app ui/** and corresponding UI tests. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, or deployment. Publication follows the Git publication policy in AGENTS.md.

**Canonical references** · UI Specification: Screen/navigation requirements and Interaction and accessibility acceptance. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Use accepted contract and deterministic fake. Test selection, lifecycle, accessibility, pairing review and uncertainty states. Production wiring and final acceptance require INT; hand wiring to WIREUP. **PAIR integration I2/I3/I7/I8:** dismissing inviter-side response review makes no engine call and preserves the invitation; display the responder QR before awaiting route/network work; explain replacement as an explicit identity-continuity decision and do not imply any unrelated contact is a valid target; report the actual acquisition source and never log sessions, artifacts or link codes. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.

## Development acceptance (2026-12-24)

Head `b90af59`, integrated at `3bf6a9e5fe46b7d404ee46581e9051c629dc6dbd`; review re-check: accept, by inspection. Offline gate: contract 3, core 98, runtime 355 (1 live test skipped), app 34; debug and release assembled. Physical devices, fake engine: S21 12/12; S7 12/12 on one run and 11/12 on the next ("no compose hierarchies", inferred to be its 15 s screen timeout).

**Not covered or open** · Route repair hidden; pictures show as initials; previews are on/off only; strings are hard-coded English; no large-font, landscape, keyboard, scroll or camera check by hand. Screenshots are deliberately not blocked (owner decision 2026-12-24; not a defect).

**Seams for contract/engine and WIREUP** · Resolve `AvatarRef` to image data; three-value preview preference; `PairingView` route-attempted flag, created contact and replacement target; list recoverable pairing sessions; latest send status in `ConversationSummary`; ordering of `SetServer`, `Initialize` and `ConfirmServerSwitch`; prepare the route offer inside `StartPairing` or `exportPairing`; hide identity-only Discard once published; remove the fake engine and its test-fixtures dependency; dispatch engine calls off the main thread.
