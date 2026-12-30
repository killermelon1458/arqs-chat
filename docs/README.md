# ARQS Chat documentation

This directory holds the design, the rules and the working records of ARQS Chat. For what the app is and does, start with the [README](../README.md).

Most planning documents were written before the app existed. They still give the reasons and the limits that apply, but where they differ from the app, these describe it as it is now:

- [User-controlled identity trust](architecture/USER_CONTROLLED_IDENTITY_TRUST.md), the governing principle
- [Pairing and identity](technical/ARQS_Chat_Pairing_and_Identity_Specification.md) and [Fix link](implementation/FIX_LINK_DESIGN.md)
- [Group messaging](technical/ARQS_Chat_Group_Messaging_V1.md) and [file transfer](implementation/FILE_TRANSFER_DESIGN.md)
- [Building](implementation/build.md), [making a release](implementation/RELEASING.md) and the [changelog](../CHANGELOG.md)

The original planning set is retained in the [Agent Exchange snapshot](https://github.com/killermelon1458/agent-exchange/tree/db1bbb0e392e666a58acecc3f62650b7834ff7bd/projects/arqs-chat).

## 1. Architecture and reuse

- [User-controlled identity trust](architecture/USER_CONTROLLED_IDENTITY_TRUST.md). Establishes the authoritative user-controlled identity trust model, separation from real-world identity, transport independence and related security-review guidance.
- [Architectural direction](architecture/ARQS_Chat_Architectural_Direction.md). Sets the project objective, architectural boundaries, and development sequence.
- [Pumping Tracker reuse audit](architecture/ARQS_Chat_Pairing_Reuse_Audit.md). Records which pairing and relay components can be reused and which assumptions need to change for Chat.

## 2. Product scope

- [V1 product requirements](product/ARQS_Chat_V1_Product_Requirements.md). Defines required behavior, defaults, exclusions, and exit criteria.

## 3. Technical design

- [V1 technical specification](technical/ARQS_Chat_V1_Technical_Specification.md). Defines component ownership, persistence, transport, engine semantics, and lifecycle constraints.
- [V1 messaging protocol](technical/ARQS_Chat_Messaging_Protocol_V1.md). Describes protected payloads, delivery constraints, and inbound message handling.
- [Pairing and identity specification](technical/ARQS_Chat_Pairing_and_Identity_Specification.md). Describes enrollment, trust and routing, the pairing flow, and recovery.

## 4. User interface

- [V1 UI specification](ui/ARQS_Chat_UI_Specification.md). Describes screens, navigation, interactions, and accessibility criteria.
- [UI and messaging engine contract](ui/ARQS_Chat_UI_Engine_Contract.md). Defines the read models, actions, feedback, and fake engine behavior shared by UI and engine work.

## 5. Validation and coordination

- [V1 validation plan](planning/ARQS_Chat_V1_Validation_Plan.md). Lists qualification gates, test cases, pass conditions, and reporting evidence.
- [Implementation planning and agent responsibilities](planning/ARQS_Chat_Implementation_and_Agent_Responsibilities.md). Records proposed responsibilities, sequencing, dependencies, and open decisions.

## Implementation planning

- [Gate A decision record and task registry](implementation/README.md). Records the proposed shared foundation, package dependencies, and acceptance gates.
