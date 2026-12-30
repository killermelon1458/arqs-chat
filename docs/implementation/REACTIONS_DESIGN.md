# Emoji reactions

Behind the build switch `-Preactions` (`BuildConfig.REACTIONS`). A build without it neither announces, sends nor shows them.

## Event

`reaction.v1` (direct chat) and `group.reaction.v1` (group), protected like a text and sent through the normal queue:

- `message_id` and `author`: the message, named as in a reply. `author` is the fingerprint of who wrote it.
- `seq`: counts one person's reactions to one message. A lower or equal number changes nothing.
- `emoji`: exactly one emoji, at most 64 bytes, or empty to remove the reaction.
- `group_id`: groups only.

Who reacted is always the authenticated sender. The app announces `react1` in its feature list and sends reactions only to contacts who have announced it.

## Rules

- One reaction per person and message. The row stays after a removal, so that an older one arriving late cannot bring it back.
- In a direct chat the author must be one of the two people, in a group a member, and the reacting person must be an active member. Anything else is dropped.
- Of several waiting changes to one reaction only the last is sent.
- One that arrives before its message is held: 64 per sender, 512 in total, 7 days. For a deleted message it is ignored. Reactions are deleted with their message and chat.
- In a group each member gets its own copy. A member without a link right now gets the current state once there is one.
- A reaction to an own message gives a silent notification that follows mute and preview. It is not unread and does not move the chat.
- Reactions have no receipt. One is lost if the other device stays offline longer than the server keeps packets (7 days), or if it was still at the server for a link that was replaced. Reacting again sends it anew.

## Drawing

Emoji come from the phone's font, and where Google services offer it, Android's downloadable emoji font. The picker is `androidx.emoji2:emoji2-emojipicker` (about 360 KB, offline); it leaves out what the phone cannot draw. A received emoji the phone cannot draw is shown as a neutral face.

Database version 8 adds the table `reaction`.
