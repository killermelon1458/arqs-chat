# ARQS Chat

**Development status:** ARQS Chat is an engineering proof of concept under active development. The architectural direction is agreed guidance, not a technical specification. The commitments below describe intended behavior; they do not establish that the current implementation has completed security qualification. See the [user-controlled identity trust architecture](docs/architecture/USER_CONTROLLED_IDENTITY_TRUST.md) and [V1 validation plan](docs/planning/ARQS_Chat_V1_Validation_Plan.md) for the governing principles and acceptance gates. The validation plan makes no claim of audited production security.

## Privacy, Trust and User Control

ARQS Chat is built around a simple principle: you should decide whom you trust.

End-to-end encryption protects your conversations, but meaningful privacy goes beyond encryption alone. It also means having control over who you communicate with, how you establish trust, and what services you rely on.

### Trust on your terms

ARQS Chat puts identity verification in your hands. Rather than relying on a centralized authority to establish who someone is, you explicitly approve the cryptographic identities of the people you communicate with.

Whether you scan a QR code directly from someone's device or exchange pairing information through a channel you already trust, the decision remains yours.

ARQS Chat handles the cryptography. You decide whom to trust.

### Your connections belong to you

Your trusted relationships are independent of the servers that carry your messages. Changing or repairing a transport connection does not require you to establish trust all over again.

The infrastructure delivers your messages. It does not determine whom you trust or hold the keys needed to read your conversations.

### Transparency over blind trust

Privacy should not require blind faith in a software provider.

ARQS Chat is open source, allowing anyone to inspect its implementation, independently evaluate its security, and understand how their information is handled.

You don't have to be a software developer to benefit from that transparency. Independent reviewers, security researchers and AI-assisted analysis can help make the underlying technology more accessible.

Open source is not a guarantee of perfect security, but it provides a foundation for accountability, independent verification and informed decisions.

### Privacy by design. Trust by choice.

ARQS Chat aims to give users greater control over their private communications through end-to-end encryption, explicit identity approval, transparent software and independence from centralized trust authorities.

Your conversations. Your connections. Your choice.
