User-Controlled Identity Trust

Architectural intent

ARQS Chat deliberately places authority over interpersonal identity trust in the hands of the user rather than a centralized service, relay operator, account provider or automated identity-verification system.

This is an intentional product and security feature, not merely a limitation arising from the absence of centralized identity infrastructure.

The application establishes and verifies cryptographic identities. The user establishes whether a cryptographic identity belongs to the person or entity they intend to trust.

These responsibilities must remain distinct.

Application responsibilities

ARQS Chat is responsible for:

- Generating and protecting cryptographic identity material.
- Verifying cryptographic signatures, proofs of key possession and authenticated protocol data.
- Binding approved relationships to the correct cryptographic identities.
- Preserving the integrity of established trust relationships.
- Preventing unauthorized or silent identity replacement.
- Providing clear information and explicit approval mechanisms for trust establishment and replacement.
- Maintaining end-to-end encryption independently of the selected transport.

The application must not represent cryptographic verification as proof of a person's real-world identity.

User responsibilities and authority

The user determines whether the origin of an exchanged pairing artifact is sufficiently trustworthy.

Supported trust-establishment methods may include direct QR scanning, manually exchanged artifacts and exchange through an independently trusted communication channel.

When a user confirms that they directly scanned another person's device, the application accepts that statement as a user assertion. It is not required to independently establish physical proximity.

When a user receives an artifact through an external communication channel, the user may choose to trust that channel and approve the associated identity.

Independent comparison of the full cryptographic fingerprint remains an available trust-establishment method, but it is not mandatory solely because an artifact arrived remotely. Regardless of the selected method, the user must receive clear information and explicitly approve; receiving or importing an artifact never establishes trust.

The application should clearly communicate what the user is approving without unnecessarily restricting legitimate trust-establishment methods.

The inability to independently authenticate a person's real-world identity is not, by itself, a defect in this architecture.

Independence from transport

Established cryptographic trust must remain independent of transport availability, configuration and lifecycle.

An unavailable, expired, disconnected or replaced ARQS route must not inherently invalidate an established identity relationship.

Transport repair must preserve existing cryptographic trust unless the user explicitly authorizes identity replacement or revocation.

Transparency and independent verification

ARQS Chat favors transparent, inspectable implementations that allow users and independent reviewers to evaluate its security properties.

Public source availability enables technical inspection, independent security review and AI-assisted analysis.

Source availability does not constitute proof of implementation correctness or guarantee that a distributed binary corresponds to the published source. Such assurances require additional verification mechanisms.

Implementation and review guidance

Implementation agents and reviewers must distinguish between:

- Cryptographic authenticity.
- Real-world identity authentication.
- Explicit user authorization.
- Transport authenticity and availability.

Review findings must identify failures against the actual trust model.

The absence of programmatically verified physical proximity, centralized identity authentication or automated verification of an external communication channel must not be treated as an architectural defect merely because these guarantees are unavailable.

Do not introduce centralized identity authorities, mandatory external accounts or speculative proximity-verification mechanisms to compensate for intentional user-controlled trust establishment.

Security improvements should strengthen cryptographic integrity, informed user approval and preservation of established trust without unnecessarily transferring identity authority away from the user.