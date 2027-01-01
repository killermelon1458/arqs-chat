# Changelog

One entry per APK given out. Each version from 0.6.0 is the commit tagged `v<version>` (`git rev-list -n1 v0.6.0`); its hash is also shown in Settings and filled in here by the next commit. Versions 0.1.0 to 0.5.0 were numbered afterwards: those APKs say `0.0.0`, have the commit hash in their file names and were not rebuilt or renamed.

## 0.43.5 (2026-12-31, `4c679cb`)

- The same for a wide photo on an upright screen and a tall one on a wide screen: 0.43.4 pulled it to the middle while it was enlarged.

## 0.43.4 (2026-12-31, `ee7dc4e`)

- In the photo viewer two fingers enlarge what is between them, and a double tap the place that was tapped. The picture can be moved to each of its edges and not past them.

## 0.43.3 (2026-12-31, `4c3e71e`)

- Quotation marks inside a name can no longer make one reader look like several.

## 0.43.2 (2026-12-31, `dd30619`)

Fixes from the review before the release:

- A damaged or hostile picture can no longer hold up a chat or fill the memory when the chat is opened.
- A raw photo shared from another app loses its location, or is asked about, whatever type the other app gives.
- With full storage no damaged preview is kept, and each very large picture checks the free storage before it starts.
- A very large HEIC as a profile picture needs enough free memory.
- A name like "everyone" stands in quotation marks in the line that says who has read a message.
- JPEGs with stray bytes between their parts are shown again.

## 0.43.1 (2026-12-31, `ae650d6`)

- A very large HEIC photo is only shown while the phone has enough free memory for it.
- Very large pictures become sharp faster at medium zoom.

## 0.43.0 (2026-12-31, `865bd3e`)

- A very large JPEG gets **View picture**. It is prepared only then, with progress and Cancel, also in the background, and can afterwards be enlarged down to each pixel.
- What was prepared can be deleted under the message, in its menu, in the viewer and in Settings, Files and playback.
- Photos appear before their previews are written.

## 0.42.1 (2026-12-31, `2000828`)

- The question about a location shows both answers in full.
- Large photos appear faster.

## 0.42.0 (2026-12-31, `58769fd`)

- Photos up to 210 megapixels are shown by themselves, and what is on the screen is loaded in full detail when enlarged.
- Previews are made once and kept, and deleted with the message.
- Raw photos (DNG) are sent, shown with the picture the camera stored inside, and saved unchanged except for the location.
- Photos are cleaned and sent without reading them into memory. When a location cannot be removed, the app asks.

## 0.41.1 (2026-12-31, `90a205c`)

- Picture editor: the picture keeps up with fast fingers.

## 0.41.0 (2026-12-31, `0873fda`)

- Profile pictures: choose which part is in the circle, by moving and zooming. "Adjust picture" changes it later. The same for a contact's picture on this device and in the first setup.
- Only the part in the circle is sent. The whole picture stays on the phone, for adjusting it.
- Large photos can be used. Until now more than 8 MB or 4096 pixels was refused.

## 0.40.1 (2026-12-31, `35f7398`)

- Settings: clearer icons on what needs your attention, and no broken words at large text on a narrow phone.

## 0.40.0 (2026-12-31, `1019c40`)

- The gear in a chat opens its settings at once; tapping the name or picture opens the contact. Groups work the same way.
- Chat settings, contact, connection, group and group settings are pages of their own, in the look of the new settings.
- Unblock, Fix link and Details lead to the page where the problem is solved.

## 0.39.0 (2026-12-31, `9df73c3`)

- New settings: the first page is a list of rows with their present state, and each opens a page of its own. What needs you stands at the top.
- Leaving a page with text that was not saved asks first.
- About shows the source code address, the license and the third-party notices.

## 0.38.0 (2026-12-31, `8d65996`)

- Pairing and Fix link count down the time that is left beside the title, on both phones and on the chat list. In the last minute the countdown stands out.
- An invitation now says when it ends, so that the second phone can show the same time. It is only for showing; 0.37.5 ignores it.
- When the time is over, the review page says so too, instead of offering an approval that fails.
- Group messages say who has read them, for example "Read by Tirzah +5" or "Read by everyone". A tap opens the list, with when each read receipt arrived.

## 0.37.5 (2026-12-30, `b8e0438`)

The first public beta. The app is the same as 0.37.4.

- Release builds are signed by the owner with one script and the central keystore.
- README and release instructions brought up to date.

## 0.37.4 (2026-12-30, `f98d5d9`)

- Fix link: giving up on one contact while the code of another is still being checked no longer removes the other one's new link (a fault of 0.37.3).
- A phone is no longer woken often to look for a leftover link while the server cannot be reached (also 0.37.3).

## 0.37.3 (2026-12-30, `c0af934`)

Fixes from the last review.

- A file that had just arrived completely could be deleted again, for example when the network changed at that moment, while the sender saw it as delivered.
- When a large file has to be sent to a group member again in smaller packets and that fails, it shows as failed for them.
- Fix link: a link is no longer left on the server when the answer to a code was lost, and the cleanup of an abandoned pairing no longer removes a link that was just fixed.

## 0.37.2 (2026-12-30, `440d0ca`)

- The read badge has the color of the theme.
- Buttons in the update notice are easier to read.

## 0.37.1 (2026-12-30, `1498a1a`)

- The navigation bar has the color of the app. Outlines of buttons, the position in audio and video, and the buttons in red notices are clearer.

## 0.37.0 (2026-12-30, `78f5e3b`)

- The color theme now covers the whole app: Plum, Forest, Blue, Amber, or the phone's own colors. Plum replaces Violet and Forest replaces Teal. New installs start with Forest.
- New icons, and a start screen in the chosen colors.

## 0.36.3 (2026-12-30, `60e9382`)

- In 0.36.2, after one drawing the next ones were often not shown on Android 14.
- Fix link: a code that somebody else may have used up is not given out again.

## 0.36.2 (2026-12-30, `cf8b332`)

Fixes from the reviews.

- A slow or harmful drawing no longer holds up the photos of any chat. A good one is not refused because Android ended an idle process.
- A text that Disconnect stopped while it was being sent is not sent later by itself; Retry sends it.
- Fix link: when somebody else uses one of several open codes, the other codes stay usable.

## 0.36.1 (2026-12-30, `24628e7`)

- A drawing that is too slow to draw at full size opens with the picture from the chat, and stays visible there.

## 0.36.0 (2026-12-30, `15dcdec`)

- **SVG pictures**: a drawing is shown in the chat like a photo, and stays sharp when enlarged. It is sent and saved unchanged. New switch `-Psvg`.

## 0.35.2 (2026-12-30, `b13e6f1`)

- Disconnect also ends a running Fix link for good when the app is closed at that moment.
- A group file that had to wait for its group could not be downloaded if it was the first file the app ever received.
- The sender is told about a refused group file also when the offer had to wait for the group first.

## 0.35.1 (2026-12-30, `22dfc47`)

Fixes from the independent review. Same switches as 0.35.0.

- A group member without a working link no longer keeps a large file from the members behind them.
- When a member's app cannot take a group file because another member used the same message ID first, the sender now sees that instead of "Sending" for ever.
- Fix link no longer removes the link of a contact who had used somebody else's code before.
- Disconnect works at once, also while Fix link waits for the server.
- "Check for updates" shows a result also while an automatic check is running.
- Release check: names the features that are in the APK and those left out.

## 0.35.0 (2026-12-30, `eac3d2e`)

Test build with everything on (`-Pgroups -Preactions -Pvoice -PgroupFiles`).

- **Files in groups**: photos, videos, files and voice messages, also when shared from another app. Each member downloads for themselves; a file above 5 MB goes to one member at a time. Message info shows how far each one is and can pause or cancel one of them.
- Files up to 5 MB download by themselves in groups. Settings change this for all groups, Group details for one.
- With Battery Saver on, the app connects at once when it is opened.

## 0.34.0 (2026-12-30, `0383706`)

Test build with group chats, reactions and voice messages on (`-Pgroups -Preactions -Pvoice`).

- **Voice messages** in direct chats: with an empty message box, tap the microphone, then stop, listen, and delete or send. The recording is kept if a call comes in or the app is left.

## 0.33.0 (2026-12-30, `89c94ee`)

Test build with group chats and reactions on (`-Pgroups -Preactions`).

- **Emoji reactions** in direct chats and groups: tap a message (hold a photo or video) for 👍 ❤️ 😂 😮 😢, the last other one used, or all emoji with the plus. Tap a reaction to see who chose what.
- A reaction to your message gives a silent notification.

## 0.32.0 (2026-12-30, `9fe8940`)

Test build with group chats on (`-Pgroups`).

- **Test builds are an app of their own**, "ARQS Chat Test" with an orange icon, beside the coming release app. This version starts fresh and does not replace the installed one.
- The app has an icon.
- Release build with a key that the owner supplies, and a check of the finished APK before publishing.
- Fixed: shared text was lost when several files came with it, and files from apps with a similar ID were refused.

## 0.31.0 (2026-12-30, `94105c3`)

Test build with group chats on (`-Pgroups`).

- **Share into ARQS Chat**: files, photos, videos, texts and links from other apps. Choose a chat, look at it in the message box, and tap Send. Photos lose their location. Groups take text only so far.
- The message box can hold several photos and files, up to 50 from one share. Attaching another one no longer replaces the first.

## 0.30.0 (2026-12-30, `d358a39`)

Test build with group chats on (`-Pgroups`).

- **Updates** at the bottom of Settings: the app looks for new releases on GitHub, at most once a day when it opens or when asked, and says whether they bring security fixes, bug fixes, new features or major changes. There is no release yet, and it says so.
- Setup explains what the app is, how adding people works and what the server is for.
- After a change of server, or of a lost server account, Fix link connects contacts again; the texts no longer ask for a new pairing.
- New README, and older documents are marked as such.

## 0.29.0 (2026-12-30, `75b9b0a`)

Test build with group chats on (`-Pgroups`).

- **Fix link**: when the server link to a trusted contact is gone, the chat says so and offers Fix link, which is also in the contact's details. One person gets a code, the other enters it. No new pairing; the chat, its history and its groups stay, and waiting messages are sent. It also works after one of the two got a new server account with the same identity.
- Messages that waited for a lost link go over the new one by themselves.
- Removed the unfinished route repair, which was never switched on.

## 0.28.0 (2026-12-30, `af6280a`)

Test build with group chats on (`-Pgroups`). From the owner's live test of 0.27.2.

- Pairing shows one large QR code, 77 squares across instead of 105, which the app has test-read first. "QR code won't scan? Try a series of smaller ones" shows the series. The scanner takes both, and suggests the series and then a file when it reads nothing.
- Pairing says what to do on the other phone and how much time is left. An unfinished pairing is on the chat list. When the time runs out, both phones say so and offer to start again.
- After an approval the last step finishes with the screens off.
- Swiping down over a video or photo with its controls hidden shows the status bar again; it was hidden at once while a video played.
- Removed what existed only for earlier test versions.

## 0.27.2 (2026-12-30, `8c8d78f`)

Test build with group chats on (`-Pgroups`).

- Fixed: after the app was closed during a download, or a piece was lost, the download stood still for as long as messages kept arriving. Found by the device test; earlier versions have it too.

## 0.27.1 (2026-12-30, `4d17093`)

Test build with group chats on (`-Pgroups`).

- The pairing code is whole on screen, also on a tablet on its side; the text about it is now below it.
- A message no longer covers the buttons of the chat list.
- "Show invitation" shows that it is working.

## 0.27.0 (2026-12-29, `02b2a2b`)

Test build with group chats on (`-Pgroups`). From the owner's live test of 0.26.0.

- Messages at the bottom and notices in the chat list close by themselves once they can have been read, and have Dismiss. Only the warning about lost messages, and what needs a decision, stays.
- Pairing codes are much easier to scan: three coarser codes shown in turn, larger and at full brightness. If scanning takes long, the scanner offers a file. 0.26.0 and older cannot scan the new codes; "Their app is older" shows the old one. Files and copied text are unchanged.
- An invitation that was answered but never finished no longer causes a "lost" warning: your name and picture are sent only once the other side has answered. The pairing page says what an unfinished pairing waits for, and no longer offers one that is over.
- New buttons on the chat list: a plus for a new contact or group, and search beside it. Search opens with the keyboard.
- Tapping a file opens it in another app. Message info shows both times of a message that arrived late.
- Texts waiting for the network go out seconds after it returns instead of up to a minute later, and arrive in the order written.

## 0.26.0 (2026-12-29, `024af83`)

Test build with group chats on (`-Pgroups`).

- Files travel in packets of 1 MB instead of 256 KB, with up to 1,200 sends a minute, without any setting. The largest file is now about 19 GB, storage permitting, instead of 1.2 GB.
- Before the first large file the app checks that the server takes packets of that size, and uses 256 KB if not. Limits you set yourself are kept.
- With group chats off, nothing says any more that you read a group message you have since deleted.
- A wrong clock is still distrusted after the device restarts. A single server error is no longer reported as a stuck inbox.

## 0.25.2 (2026-12-29, `62893fe`)

Test build with group chats on (`-Pgroups`). Corrections from the review of 0.25.1.

- After a block or cancel, nothing of a file that was still waiting is sent. A file is not shown as delivered or read before it has fully arrived, and a choice about Wi-Fi or mobile data applies only to that file.
- Groups: no copy goes to someone who has left; reading one message marks only that one; with groups off nothing queued for a group is sent.
- A download pauses when storage runs out. An inbox the server cannot deliver is reported instead of looking like an outage.
- Smaller fixes to cancelled and excess file offers, unread counts, search results and expiry when the clock is wrong.

## 0.25.1 (2026-12-29, `ed2695c`)

Test build with group chats on (`-Pgroups`). Ordinary builds leave them off until the security review passes.

- Group chats, text only, 3 to 16 people who are all paired with each other. Create one from "New chat"; everyone accepts before anyone can write. Nobody can be added later.
- Delivery and read status for each member, replies, search, mute, leave. A finished group can be deleted from the list.
- Blocking or removing someone also makes you leave the groups you share; you are warned first.
- Swiping the app away from the recent apps now stops playback.
- Fixes from the security review: dismissing a loss warning no longer clears a newer one; only the app can choose the chat a notification opens; texts keep their order when a lost link returns; a replaced or unusable link is cleaned up correctly; "Finish" and "Send again" are offered when they apply.
- After removing someone and pairing again, they get your name and picture again. Before, they never did, and groups with them stayed unavailable.
- The database is upgraded on the first start; an older version cannot be installed over this one.

## 0.23.0 (2026-12-29, `fca2248`)

- Videos and audio remember where you stopped, also after a restart. "Start over" goes back to the beginning, and a finished one starts over by itself.
- Audio files play in the chat, with play, pause, seek and length.
- New setting "Keep playing in the background", off to start with: sound goes on after you leave, with Android's media controls. Names show there only if message previews are on.
- Only one thing plays at a time, and it pauses for calls and when headphones disconnect.
- Security: a pairing is completed only on the server account it began on, and cleaning up one pairing leaves other pairings' links alone.

## 0.22.0 (2026-12-28, `0017d4b`)

- A transfer waiting for Wi-Fi no longer misses Wi-Fi coming back.
- The video player's controls hide after 5 seconds, and stay while touched or while their text is selected.
- Headphone and Bluetooth play and pause buttons control the open video.
- Stored videos show without a message bubble, like pictures.

## 0.21.0 (2026-12-28, `11751e9`)

- Holding text in a popup, a photo or video viewer or the message menu no longer crashes the app.
- A file held back on mobile data shows "Waiting for Wi-Fi" and goes on by itself on Wi-Fi, for downloads and sends. The mobile data question also offers "Wait for Wi-Fi".
- A stored video shows only its still and length, and a black opening is passed over for the still.
- Every file's menu has "Copy file name".

## 0.20.0 (2026-12-27, `1837b38`)

- Videos show a still and their length in the chat and play full screen, with seek and rotation. A video this phone cannot play says so and offers another app or Save.
- A download waiting for Wi-Fi goes on by itself when Wi-Fi returns, also with the app in the background. Android may delay it; a notification says so if it cuts the run short.

## 0.19.0 (2026-12-27, `01e3bc1`)

Files can download by themselves.

- Settings has automatic download limits: up to 1 GB on Wi-Fi and 25 MB on mobile data to start with. Each chat can have its own.
- Metered Wi-Fi counts as mobile data. A file that would use more than a tenth of the free space always asks.
- On mobile data, a large download or send asks once. An automatic download over the mobile limit waits for Wi-Fi unless you choose otherwise.
- Instant delivery says it uses more data as well as more battery.

## 0.18.0 (2026-12-27, `d6fd4e3`)

Network trouble stays gray, texts get through during large transfers, and small fixes.

- Losing the server or the network no longer shows a red banner. With nothing waiting, a drop is mentioned only after about 10 seconds.
- A file sent right after a large one no longer waits up to a minute to start, and texts sent during large transfers arrive sooner.
- Downloads beyond the limit of simultaneous ones wait and start by themselves. Download no longer says "No link is available" when tapped twice.
- "File saved." and similar close by themselves; a saved file can be opened from there.
- Old "file finished" notices are not shown late, and go away when you open the chat.
- Diagnostics lists the times of each transfer step.

## 0.17.0 (2026-12-27, `388bd25`)

Fewer repeated file pieces, one network banner, clearer endings.

- A receiver asks for a missing piece again only when nothing more is waiting for it at the server, so slow links are no longer sent the same pieces again and again.
- One small banner under the contact's name says when you are offline or the server cannot be reached, and when you are back. Details and Copy diagnostics are in Settings.
- Near the end a file says "Checking file" or "Waiting for them to finish", and is shown complete only once the receiver has it.
- The transfer notification keeps showing the current state no longer falls back to a placeholder, and says "paused" on the device that paused.

## 0.16.0 (2026-12-27, `3355e41`)

File transfers keep going with the screen off.

- A running transfer keeps the app working on both devices until it finishes, whether Instant delivery is on or off, with the app open, in the background or swiped away.
- Its notification shows progress with Pause and Cancel, and you are told when it finishes or fails.
- A slow connection no longer leaves a transfer stuck while texts still arrive.
- Diagnostics records when a transfer stalls in the background and under what conditions.

## 0.15.0 (2026-12-26, `e44f2d7`)

Fixes from the security review, stage 2, and texts while a link is missing.

- While the server no longer lists a contact's link, you can keep writing. Texts wait and are sent in order when it returns. Files and retries still need the link.
- A text that was never confirmed can be sent again without appearing twice.
- A wrong phone clock can be confirmed, and a lost server key can be replaced, keeping contacts and history.
- Blocked people are listed and can be unblocked. One name label is used everywhere, notifications included.
- Turning off previews or read receipts also covers what was already waiting.
- Invitations and responses are no longer mixed up across invitations or servers, and only the same fingerprint's contact can be replaced.
- Fixed: crashes from other apps' launch data, slow handling of very long links, and high memory use when deleting or reading long chats.

## 0.14.0 (2026-12-26, `6b77859`)

Cancelling file transfers.

- Either person can cancel a transfer at any stage, and the receiver can decline one. Cancelling is final and both chats say who did it.
- The receiver's partial file is deleted, also while the other person is offline; they are told when they reconnect.
- The sender can send a cancelled or failed file again, without a second stored copy.
- Pause, Resume and Cancel are buttons under the file. When both paused, both must resume.

## 0.13.0 (2026-12-26, `c3ce25b`)

Fixes from the security review, stage 1.

- Messages that cannot be accepted yet are kept on the phone instead of blocking everyone else's new messages.
- Deleting a message no longer also deletes another with the same ID.
- A pairing you approved is finished after an interruption; one that cannot be is listed with its fingerprint, to replace or remove.
- A link the server stops listing now pauses sending and resumes if it returns, instead of ending the connection.

## 0.12.0 (2026-12-26, `fb78b1b`)

- File transfers sent in parts can be paused and resumed, by either side. What arrived is kept, also after the app restarts. A pause lasts until the person who paused resumes. Pausing shows on the other side only if both run 0.12.0 or later.
- Reaching the resend limit now pauses a transfer and tries again with longer waits, instead of failing it.

## 0.11.4 (2026-12-25, `312dc38`)

- Fixed: devices with a large app memory limit, such as the Tab S6, could not send or receive since 0.10.0.
- Queued messages no longer wait for background upkeep.
- The app says why messages are not moving, shows last send and receive times with copyable diagnostics, and Test connection checks the app's own connection.

## 0.11.3 (2026-12-25, `601116e`)

- Selected text offers the phone's actions again (smart actions, Dictionary, other apps), and now also Share and Web search. Other apps get the selection read-only, when tapped.
- Holding a message near a link no longer opens the link.
- Tapping elsewhere clears a selection in a message too.
- A slow download no longer asks again for data still on its way, which could make a large file fail.

## 0.11.2 (2026-12-25, `0593906`)

- Saving the server limits shows "Saved."
- "Local storage is unavailable" is shown only for storage failures; other faults have their own message with details to copy.
- Slow downloads: fewer packets are asked for at once, so that a response arrives in time, and a waiting request keeps its full time to download.

## 0.11.1 (2026-12-25, `444864e`)

- Saving or resetting the limits in Settings > Advanced no longer reports "Local storage is unavailable" (the values were saved; since 0.10.0).

## 0.11.0 (2026-12-25, `e7d50e3`)

- A change of network, a VPN included, reconnects at once and transfers continue; "Reconnecting" is shown meanwhile. A connection that dies without a change is replaced after it times out.
- Slow uploads: fewer packets upload at once and large packets get more time.
- Transfers show progress, speed and time left, or why they are waiting.
- Rotating a full-screen photo keeps it open.
- One text selection per screen with "Select all"; a tap elsewhere or Back clears it.

## 0.10.0 (2026-12-25, `9ea6d78`)

- Large transfers are faster: each packet is decrypted once and ahead of time, less work is done per chunk, more chunks are asked for and several upload at once.
- Server limits follow the server: Settings > Advanced sets packet size and sends per minute. A refused packet size falls back to the default; "slow down" replies are obeyed.

## 0.9.0 (2026-12-25, `acc43b4`)

- Connection problems say what is wrong: a server that may need TLS 1.3 on a phone without it, a certificate that could not be verified (and why), or an unexplained failure with details to copy.
- "Test connection" in Settings and during setup, with copyable results.
- Messages no longer use up their retries while nothing can be sent, and setup retries by itself.

## 0.8.1 (2026-12-25, `01c06cf`)

- Files and backlogs of messages arrive faster: acknowledging one to the server no longer holds up the next.

## 0.8.0 (2026-12-25, `81f30e7`)

- Text can be selected and copied everywhere except on buttons and menu items: holding selects, a tap still opens.
- The pop-up message at the bottom now stays until dismissed and can be copied.

## 0.7.0 (2026-12-25, `66b8d12`)

Test build. Large-file transfer has had no independent review.

- Files and photos too large for one message are sent in parts. The other side taps Download. Both apps need 0.7.0, and each app has to stay open to move quickly.
- A transfer continues after either app is closed or restarted.
- GIF and HEIC photos can be sent; location data is removed without recompressing.

## 0.6.0 (2026-12-25, `8ae1950`)

- A tap on a text message opens its menu; holding it selects text; links open when tapped.
- Photos and files are held for the menu. A tapped photo opens full screen with Close, Reply, Save, Info and Delete; another tap hides them and the system bars.
- Photos get their own bubble, a chosen photo or file waits in the message box, and location data is removed from photos without recompressing them. HEIC, GIF and other formats are no longer converted: they are refused as photos.
- The held message stays in place behind its menu. Contact pictures line up with their bubbles.
- Version and commit shown in Settings.

## 0.5.0 (2026-12-25, `85c9a1c`)

- Photo bubbles, attachment preview in the message box, location removal, press-and-hold menu.

## 0.4.0 (2026-12-25, `a3b60e6`)

- Your picture is sent to your contacts.

## 0.3.0 (2026-12-25, `4eed575`)

- Sending and receiving small files and pictures.

## 0.2.0 (2026-12-25, `75e02a8`)

- Fixes from the first device tests.

## 0.1.0 (2026-12-24, `7e4d205`)

- First test build with the real engine: pairing and text messages.
