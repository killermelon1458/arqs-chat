# Fix link

A trusted contact can lose its server link: it was revoked, the server forgot it, or one person got a new ARQS account with the same identity. Fix link makes a new one without pairing again. It replaces the route repair of PAIR-R5, which was never switched on and is removed. Since 0.29.0. Not yet covered by an independent security review.

## For the user

The chat says that the link is broken and offers **Fix link**, which is also in the contact's details. One person taps **Get a code** and tells it to the other, who opens the same chat, taps **Enter a code** and then **Connect**. Both apps check each other, say "Link fixed", and waiting messages go out.

## Steps

`LinkFixer` (`android-runtime/.../links`) keeps one `link_fix` row per contact and writes every step there before acting on it.

1. **Get a code.** Links of this contact that were given up but that the server still lists are revoked. The list of links is noted, then an ordinary ARQS link code is requested: six characters, ten minutes, one use.
2. **Enter a code.** The other app does the same clean-up and redeems the code. A lost answer is resolved from the list of links. If the server refuses because the two already have a link, that link is checked instead.
3. **Challenge.** That app sends a challenge over the new link.
4. **Response.** The app that made the code accepts the challenge only while the code is open and only from the contact it was made for. It asks the server whether the named link exists between exactly these two ends, sends the response and makes the link active.
5. The first app makes the link active in the same transaction that accepts the response. Both retire the old link in the usual way.

Challenge and response are sealed with the existing E2EE relationship. Inside they are `arqschat-link1\n`, one byte for the kind, 32 random bytes, the link ID and both endpoint IDs, 96 bytes in all. A message that names another link or other ends than those it came over, or an answer to a question that was not asked, is refused. A repeated challenge is answered again, so a lost response does no harm.

## What it relies on

The code gives no trust. Whoever redeems it gets a server link and nothing more: the link becomes a contact's route only after a valid message under the relationship the two people approved when they paired. Neither message changes trust, creates a contact or appears in a chat. A contact that is blocked, or whose trust is gone, has to be paired again.

## When it does not work

| Case | What happens |
| --- | --- |
| Somebody else used the code | Known at once if they are another contact or their packets cannot be read, otherwise after two minutes of silence. Their link is revoked and the user is told. |
| Code ran out, unknown, used, or made on this device | Said on the screen; nothing else changes. |
| No valid response in ten minutes | The new link is revoked, the contact stays as it was. An unread inbox is looked through first. |
| Code cancelled | The server cannot take it back, so a link still made with it is revoked. |
| Restart on either side | The row continues where it was. |

A link that a pairing attempt might own is left alone by Fix link, and the other way round.

## Waiting messages

Queued messages used to stop when a contact's route was replaced. Now they stay with the identity and relationship they were written for, and go over the new link, in order and with the same sealed bytes. Messages that the user's own Disconnect stopped still need a tap on Retry.
