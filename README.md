# ARQS Chat

ARQS Chat is an Android app for private, end-to-end encrypted chats with people you add yourself. It needs no phone number, e-mail address, password or user directory. You add someone by scanning a code on each other's phones, and you decide whom you trust.

**Status: public beta.** It works, but expect rough edges, and read the [known limits](#known-limits) first: there is no backup, and chats cannot move to another phone. The app has not had a professional security audit. Independent AI-assisted reviews have looked at it; they are useful, but they are not an audit. Do not rely on it where your safety depends on it.

## What it does

- Messages with replies, emoji reactions, delivery and read marks, drafts and search
- Voice messages
- Photos, videos, audio and files of any type, never shrunk or compressed. The location is removed from photos before they are sent. A file of 1.3 GB has been sent between real phones. Transfers can be paused, go on after an interruption, and follow the limits you set for Wi-Fi and mobile data
- Photos up to about 200 megapixels, sharp when enlarged, and raw photos (DNG) with the picture the camera stored in them. Even larger JPEGs open after a tap on **View picture**
- Video and audio playback inside the app
- SVG drawings, shown like pictures
- Group chats of 3 to 16 people, with everything above, and who has read a message
- Sharing text, pictures and files into a chat from other apps
- A profile picture, of which only the part you choose is sent, and only if you share it
- Color themes, light and dark, mute, block, nicknames and pictures of contacts that stay on your phone
- **Fix link**, which reconnects two people who already trust each other, without pairing again

## Install

You need Android 8.0 or later.

Download the newest `arqs-chat-<version>.apk` from the [releases page](https://github.com/killermelon1458/arqs-chat/releases) and open it; Android asks once whether your browser may install apps. The app can tell you about newer versions: at most once a day it asks GitHub for the list of releases. You can turn that off in Settings.

Every release is signed with the same key. Its certificate has this SHA-256 fingerprint:

`62:B4:9F:E6:92:72:4C:7D:36:9A:1F:AA:4C:F0:B6:36:43:6B:CC:1F:E4:DB:50:EC:B9:29:E6:CF:45:6F:1B:4B`

To build it yourself, see the [build instructions](docs/implementation/build.md).

## Set up and pair

1. Enter the name your contacts will see. Leave the server address as it is, unless someone gave you another one. Both people need the same server.
2. On one phone, tap plus, **New contact**, then **Show invitation**. On the other, tap **Scan invitation** and scan it.
3. The second phone shows a response. Scan that with the first phone.
4. On each phone, look at the fingerprint and tap **I trust this fingerprint** if the code came from the person you expect.

If you cannot meet, save the invitation as a file and send it over a channel you already trust. An invitation works for ten minutes.

If messages stop arriving because the server link is gone, the chat offers **Fix link**: one of you gets a short code, the other enters it. Your trust and your chat stay as they are.

## How trust works

Each phone creates its own identity key. Its fingerprint is a short form of it. When you pair, you approve the other person's key, and from then on your phone accepts messages for that chat only from that key.

ARQS Chat cannot tell you who holds a key. It says so when you pair. You decide, based on where the code came from, and you can compare fingerprints in Settings. No server or company can approve or replace a contact for you.

## What the server can and cannot see

Messages travel through an ARQS relay server. The default is a public test server run by the developer.

| The server cannot see | The server can see |
| --- | --- |
| What you write, your files, photos and videos, and file names | That two accounts are linked, and when they exchange data |
| Your name, picture and group names | How much data, which can show that a file was sent |
| Which messages belong to a group, although sending the same amount to several people at once may suggest it | Your internet address, as any server can |
| Who you are; it knows only a random account number | The fingerprint of the key a message is for |

It keeps encrypted data until the other phone fetches it, for up to seven days. After that, an unfetched message is gone from the server; the sender's phone shows that it was not confirmed.

## Known limits

- One phone per identity. There is no backup, and no way to move an identity or your chats to another phone. If you delete the app, you pair with everyone again.
- Google's push service is not used. With the app closed, messages can arrive late, unless you turn on instant delivery, which uses more battery.
- A group's members must all be paired with each other, and nobody can be added later. A file sent to a group goes to each member separately, so it uses that much more data.
- Deleting a message deletes your copy only.
- Whoever can unlock your phone can read your chats.
- The encryption protects what you say, not the fact that you are talking to someone.
- No calls. Android only.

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

## License

ARQS Chat is free software under the [GNU General Public License, version 3 only](LICENSE) (`GPL-3.0-only`). That includes 0.37.5, whose tag is older than the license file. It comes without any warranty.

The libraries in the app keep their own licenses, listed in [THIRD-PARTY-NOTICES.txt](THIRD-PARTY-NOTICES.txt). The bundled Gradle wrapper (`gradlew`, `gradlew.bat`, `gradle/wrapper/`) is third-party code under Apache-2.0.

## More

[Documentation](docs/README.md) · [Changelog](CHANGELOG.md) · [User-controlled identity trust](docs/architecture/USER_CONTROLLED_IDENTITY_TRUST.md)
