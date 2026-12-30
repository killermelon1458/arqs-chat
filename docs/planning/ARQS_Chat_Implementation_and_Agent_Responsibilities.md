# ARQS Chat — Implementation Planning and Agent Responsibilities (V1)

> **Planning document from before the app existed.** Kept for its reasons and limits. The app has since gained groups, files, photos, video, audio and [Fix link](../implementation/FIX_LINK_DESIGN.md). What it does now is in the [README](../../README.md).

**Date:** 2026-12-21  
**Status:** Coordination design only. No implementation instructions, work orders, execution, repository creation, build, commit in another repository, or release authorization. This document describes the intended split after the owner explicitly launches future work.

## Planning set / reading order
1. [Architectural direction](../architecture/ARQS_Chat_Architectural_Direction.md) and [Pumping Tracker reuse audit](../architecture/ARQS_Chat_Pairing_Reuse_Audit.md): architectural intent and referenced evidence.
2. [V1 product requirements](../product/ARQS_Chat_V1_Product_Requirements.md): agreed feature behavior, exclusions and defaults.
3. [Technical specification](../technical/ARQS_Chat_V1_Technical_Specification.md), [Messaging protocol](../technical/ARQS_Chat_Messaging_Protocol_V1.md), [Pairing and identity](../technical/ARQS_Chat_Pairing_and_Identity_Specification.md): factual interfaces, proposed protocol choices and technical planning gates.
4. [UI specification](../ui/ARQS_Chat_UI_Specification.md), [UI/engine interface contract](../ui/ARQS_Chat_UI_Engine_Contract.md): interaction and shared state/action semantics.
5. [Validation plan](ARQS_Chat_V1_Validation_Plan.md): expected evidence and gates.
This set resolves V1 decisions where previous direction was tentative; underlying library protocol remains authoritative for crypto. Any conflict or unverified technical choice is a review item, not permission to improvise around safety/identity guarantees.

## Intended responsibility split
- Claude: native Compose user-facing design and UX, screen/navigation hierarchy, Material 3 Expressive styling, theme/selection/accessibility, scanner/QR/file selection presentation, onboarding, conversation list/detail, composer/reply/context menus, pairing presentation, settings/contact details, UI states and UI tests. Visual discretion within product requirements. No transport/crypto/persistence implementation or direct mutation.
- Codex: shared app scaffold/dependency compatibility and engine-facing typed models/interfaces, messaging engine/outbox/inbox/database/transactions/replay/receipts, contact/trust and routing lifecycle, E2EE and ARQS library integration, enrollment, protected storage, protocol codecs, retry/custody/cleanup, encrypted display-name update and local-only image persistence, background/notifications, integration/unit/device testing and final functional assembly. No discretionary changes to visual requirements.
- Shared: actual project scaffold/namespace, typed contract and deterministic fake, interface review, cross-boundary lifecycle/permissions/error states, end-to-end validation. A single owner of shared declarations and build files per phase with explicit coordination. UI fake is not cryptography and never ships as functional real engine.
- Owner: finalize unresolved requirements/assumptions, authorize each future execution assignment, approve target implementation repo, branches/merges/releases under that repo's rules, resolve scope changes. Agent Exchange is documentation/coordination, not permanent project authority or deployment service.

## Proposed sequencing / dependencies (not an assignment)
1. Planning readiness: approve eight-document set, confirm release inputs and technical gates. No work starts from publishing this document.
2. Shared baseline: mutually agreed target repository, pinned dependencies, actual Kotlin contract and matching fake; contract review before parallel lanes. Freeze wire context/schema, server assumptions, ownership of shared files. 
3. Parallel lanes: UI may use fake to exercise states while backend may test real engine independently, against common contract. No duplicated architecture or speculative feature work; no dual ownership of shared build/contract files.
4. Integration readiness: engine/fake conformance, real wiring, physical-device validation, security and durability review; limitations documented. No release implied.
Proposed branch strategy: isolated UI and engine work branches based on the same agreed scaffold revision; shared changes negotiated and versioned; avoid concurrent edits to project setup or shared definitions. Integration ownership Codex with owner-approved repository workflow; no direct push authority to any implementation repo from Agent Exchange. Exact branch names, paths, environments, build commands and trigger prompts intentionally omitted until actual assignments.

## Unresolved inputs and decisions
- Exact public test server HTTPS origin and deployment version, public enrollment policy, packet accounting/TTL/error mappings; test server authorization and physical devices.
- Future implementation repository name/location/branch/AGENTS.md and dependency sources, compatible Kotlin/Compose/Android library version pins.
- Review proposed app context and payload schema/type values, wrapper limits/route-only binding, reasonable local image bounds (not a wire-format limit) and confirmed encrypted packet size policy; prefer Android 8.0/API 26 unless a documented constraint requires higher. These are planning recommendations, not externally frozen interoperable formats.
- Confirm shared E2EE/app storage transaction strategy and adapter compatibility (preview libraries, no audit claim), deferral/receipt rearming and durable cleanup/retry policy details; specify exact typed contract and fake before parallel work.
- Future private enrollment (eight-digit provision code), multi-server redundancy, other routes, TACR, audio, profile-picture synchronization and automatic avatar downscaling remain expressly out of required V1. Simple direct-file attachments are optional only if engineering review finds negligible incremental effort and no impact on core requirements; a separate reviewed extension and validation is required before inclusion. Profile picture sharing is deferred until file sending exists, not a V1 dependency. No automatic enrollment protocol for unbuilt features, dummy implementations or dead UI controls.

## Completion evidence
[Validation plan](ARQS_Chat_V1_Validation_Plan.md) defines acceptance, not a test report. Future individual assignments specify target, scope, allowed actions, revisions and report destinations; no work starts without owner's explicit instruction. Transfer adopted planning docs to the actual project repo through separately authorized workflow when appropriate.
