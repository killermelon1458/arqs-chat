# Files in groups

Behind the build switch `-PgroupFiles` (needs `-Pgroups`; `BuildConfig.GROUP_FILES`). A build without it neither announces, offers nor accepts them. The [transfer itself](FILE_TRANSFER_DESIGN.md) is that of a direct chat: the file goes from the sender to each member separately. There is no shared key, no server function, and members do not pass files on.

## Offer

`group.file.offer.v1`: like a direct offer, with `group_id` and `message_id`. Each member's copy has its own random `transfer_id`; the message ID is the same for all. The app announces `gfile1` in its feature list; a group can take files when every other active member has announced it.

A group offer never becomes a direct file: it has its own type and both IDs are required. The receiver takes it only from an active member of that group, over that member's own link, and refuses pieces of a group file once the group or the member's part in it has ended. An offer waits, like a group text, while the group is not active yet.

If a member's chat already has a file of somebody else with that message ID, the offer is refused, and its sender sees that member as declined. A malicious member who learned the ID early could block that one file for another member that way, but not replace it or do it unseen.

## Sending

- One message, one stored copy, and a row per member (`group_delivery`) with the transfer ID, what they accepted and a pause.
- A file up to 5 MB goes to everybody who asked at once. A larger one goes to one member at a time, in the order they asked. A member who is paused, waits for Wi-Fi or has been silent for a minute gives up the turn, and one without a working link gets none.
- The sender can pause or cancel for everybody or for one member (Message info). A member controls only their own download.
- Somebody who leaves, is blocked, or loses the group stops at once, in both directions. Files that arrived stay.
- The sender's stored copy stays with the message, as in a direct chat.

## Showing

The message carries one summary: progress of the copies that are moving, then how many have it. "Delivered" and "Read" count a member only after the whole file arrived there. Copies that ended by choice (declined, cancelled) do not make the message look failed.

## Downloads

Automatic up to 5 MB in groups on Wi-Fi and mobile data, larger files wait for a tap. Settings changes it for all groups, Group details for one group. The rule of 10% free space is the same as in direct chats.

Database version 9 adds `file_transfer.transferId` and, in `group_delivery`, `transferId`, `acceptedFrame` and `paused`.
