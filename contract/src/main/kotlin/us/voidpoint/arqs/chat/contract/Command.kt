package us.voidpoint.arqs.chat.contract

sealed interface Command<T> {
    /**
     * Creates a group with these contacts and this user. Repeating [requestId] makes no second group.
     * [name] is suggested to the others and each may change it for themselves.
     */
    data class CreateGroup(val requestId: java.util.UUID, val members: List<ContactId>, val name: String?) :
        Command<ConversationId>
    data class AcceptGroup(val conversation: ConversationId) : Command<Unit>
    data class DeclineGroup(val conversation: ConversationId) : Command<Unit>
    /** Ends a pending setup: by its creator, or by someone who had accepted. */
    data class CancelGroup(val conversation: ConversationId) : Command<Unit>
    /** Leaves an active group, which the others carry on. */
    data class LeaveGroup(val conversation: ConversationId) : Command<Unit>
    data class SetGroupMute(val conversation: ConversationId, val muted: Boolean) : Command<Unit>
    /** Takes a finished group off the list and deletes its history here. Tells nobody. */
    data class DeleteGroup(val conversation: ConversationId) : Command<Unit>
    /** Local only. Null restores the starting title. */
    data class RenameGroup(val conversation: ConversationId, val name: String?) : Command<Unit>
    /** Sends again what members have not acknowledged. */
    data class RetryGroup(val conversation: ConversationId) : Command<Unit>
    data class Initialize(val displayName: String) : Command<OperationId>
    data class SetServer(val httpsOrigin: String) : Command<OperationId>
    data class ConfirmServerSwitch(val httpsOrigin: String) : Command<OperationId>
    data object RetryEnrollment : Command<OperationId>
    /** Enrolls again at the same server after [Installation.serverKeyLost]. */
    data object ConnectAgain : Command<OperationId>
    data object ConfirmReset : Command<OperationId>
    data class SetOwnName(val name: String) : Command<Unit>
    /** Choosing a picture is the consent to share it. [adjusted]: another part of the present one, which leaves that as it is. */
    data class SetOwnAvatar(val avatar: AvatarInput?, val adjusted: Boolean = false) : Command<Unit>
    /** The one-time confirmation that the current own picture may be sent to contacts. */
    data object ShareAvatar : Command<Unit>
    data class UpdatePreferences(val preferences: Preferences) : Command<Unit>

    /** Null restores the default. */
    data class SetLimits(val packetKib: Int?, val sendsPerMinute: Int?) : Command<Unit>
    data class SaveDraft(val conversation: ConversationId, val draft: Draft?) : Command<Unit>
    data class MarkShown(
        val conversation: ConversationId,
        val messages: Set<MessageId>,
        val foreground: ForegroundToken,
        /** The rows that were on screen. In a group two people can use the same message ID. */
        val orders: Set<Long> = emptySet(),
    ) : Command<Unit>
    /**
     * This user's one reaction to the message of the row [order]; another replaces it, and null
     * removes it. Everyone in the chat sees it.
     */
    data class React(val conversation: ConversationId, val message: MessageId, val order: Long, val emoji: String?) :
        Command<Unit>
    data class RetryMessage(val conversation: ConversationId, val message: MessageId) : Command<OperationId>
    /**
     * Stops sending a file. A packet already on the server cannot be recalled. In a group, [member]
     * limits this, and a pause, to the copy for one person.
     */
    data class CancelFile(val conversation: ConversationId, val message: MessageId, val member: String? = null) : Command<Unit>
    /** Stops a transfer for now, keeping what arrived. */
    data class PauseFile(val conversation: ConversationId, val message: MessageId, val member: String? = null) : Command<Unit>
    /** Continues a paused transfer. */
    data class ResumeFile(val conversation: ConversationId, val message: MessageId, val member: String? = null) : Command<Unit>
    /** Asks the sender of an offered file for its content. */
    data class DownloadFile(val conversation: ConversationId, val message: MessageId) : Command<Unit>
    /**
     * Without a [conversation] the limits of all direct chats, or with [groups] those of all groups;
     * null [limits] puts one chat back on them.
     */
    data class SetDownloadLimits(
        val conversation: ConversationId?, val limits: DownloadLimits?, val groups: Boolean = false,
    ) : Command<Unit>
    /** Lets a download that waits for Wi-Fi go on over mobile data. */
    data class UseMobileData(val conversation: ConversationId, val message: MessageId) : Command<Unit>
    /** Leaves a download that was not started until a network other than mobile data is there. */
    data class WaitForWifi(val conversation: ConversationId, val message: MessageId) : Command<Unit>
    /**
     * Deletes one message, or with neither [message] nor [order] the whole history. An ID alone does
     * not name a message: the other side chooses its own and may reuse ours, so [order] (the
     * [Message.order] of the one chosen) is required with it.
     */
    data class ConfirmDelete(val conversation: ConversationId, val message: MessageId?, val order: Long? = null) :
        Command<Unit>
    data class StartPairing(val mode: PairingMode) : Command<SessionId>
    data class ResumePairing(val session: SessionId) : Command<Unit>
    data class ClosePairing(val session: SessionId) : Command<Unit>
    data class CancelPairing(val session: SessionId) : Command<Unit>
    /** The user's one confirmation that they trust the fingerprint of the reviewed artifact. */
    data class ApprovePairing(val session: SessionId, val review: ReviewHandle, val replace: ContactId?, val replaceIncomplete: String? = null) :
        Command<OperationId>
    /** The user has been told that this pairing succeeded. */
    data class AcknowledgePairing(val session: SessionId) : Command<Unit>
    data class DeclinePairing(val session: SessionId) : Command<Unit>
    data class RetryPairingRoute(val session: SessionId) : Command<OperationId>
    data class KeepIdentityOnly(val session: SessionId) : Command<Unit>
    data class DiscardPending(val session: SessionId) : Command<Unit>
    data class SetNickname(val contact: ContactId, val name: String?) : Command<Unit>
    data class SetContactAvatar(val contact: ContactId, val avatar: AvatarInput?) : Command<Unit>
    data class SetMute(val contact: ContactId, val muted: Boolean) : Command<Unit>
    data class Disconnect(val contact: ContactId) : Command<OperationId>
    /**
     * Fix link: makes a code for the other person to enter in this chat. A code that still has time
     * left stays. See [ChatEngine.linkFixes] for the code and for what comes of it.
     */
    data class GetLinkCode(val contact: ContactId) : Command<Unit>
    /** Fix link: uses the code the other person made. The outcome appears in [ChatEngine.linkFixes]. */
    data class EnterLinkCode(val contact: ContactId, val code: String) : Command<Unit>
    /** Ends a fix that is under way, on this device. The contact stays as it was. */
    data class CancelLinkFix(val contact: ContactId) : Command<Unit>
    /** The user has seen the result. */
    data class AcknowledgeLinkFix(val contact: ContactId) : Command<Unit>
    data class SetBlocked(val contact: ContactId, val blocked: Boolean) : Command<Unit>
    data class ConfirmRemove(val contact: ContactId, val deleteHistory: Boolean) : Command<OperationId>
    data class RetryCleanup(val contact: ContactId) : Command<OperationId>
    /** The user has checked the phone's date and time after [ErrorCode.ClockChanged]. */
    data object ConfirmClock : Command<Unit>
    /** The user has seen the losses up to [Diagnostics.lossMark]; any lost since stay reported. */
    data class AcknowledgeLostMessages(val mark: Long) : Command<Unit>
    /** Tries again to complete an incomplete pairing from its recorded approval. */
    data class FinishIncompletePairing(val id: String) : Command<Unit>
    /** Ends the trust of an incomplete pairing; [fingerprint] is the one the user was shown. */
    data class RemoveIncompleteTrust(val id: String, val fingerprint: String) : Command<Unit>
    /**
     * Sets aside an unreadable pairing. For [UnreadablePairing.keyLost] the user must first accept
     * that the pairing is given up and a server link it made may remain.
     */
    data class SetAsidePairing(val rowId: String, val acceptKeyLoss: Boolean) : Command<Unit>
    /**
     * Sets aside every pairing in [Diagnostics.lostKeyPairings], after the user was told how many
     * and what is given up. Refused unless exactly [rowIds] still qualify.
     */
    data class SetAsideLostKeyPairings(val rowIds: Set<String>) : Command<Unit>
}
