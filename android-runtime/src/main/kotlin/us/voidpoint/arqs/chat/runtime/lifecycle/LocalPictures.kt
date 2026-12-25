package us.voidpoint.arqs.chat.runtime.lifecycle

import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.AvatarInput
import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.runtime.storage.ChatStore

private const val MAX_SIDE = 4096
private const val PREFIX = "avatar-"
private val TYPES = setOf("image/png", "image/jpeg", "image/webp")

/**
 * Own and contact pictures. Nothing here touches the outbox. Only the own picture is ever sent, and
 * only after [shareOwn] or a choice made with [setOwn]; see `publishOwnAvatar`. [directory] must be excluded from backup and device transfer; use
 * `Context.noBackupFilesDir`. Calls block.
 */
class LocalPictures(
    private val chat: ChatStore,
    private val directory: File,
) {
    /** A null [picture] clears it. */
    @Synchronized
    fun setOwn(picture: AvatarInput?): Admission<Unit> = store(picture) { ref ->
        val dao = chat.installationDao()
        val current = dao.installation() ?: return@store false
        // Choosing a picture is the consent to share it. A removal is told only if one was shared.
        val shared = ref != null || current.shareAvatar
        dao.updateInstallation(
            current.copy(
                avatarRef = ref, shareAvatar = shared,
                avatarRevision = if (shared) current.avatarRevision + 1 else current.avatarRevision,
            ),
        )
        true
    }

    /** The user's one-time confirmation for a picture chosen before pictures were shared. */
    fun shareOwn(): Admission<Unit> {
        val done = chat.inTransaction {
            val dao = chat.installationDao()
            val current = dao.installation()?.takeIf { it.avatarRef != null } ?: return@inTransaction false
            if (!current.shareAvatar) {
                dao.updateInstallation(current.copy(shareAvatar = true, avatarRevision = current.avatarRevision + 1))
            }
            true
        }
        return if (done) Admission.Accepted(Unit) else rejected(ErrorCode.Invalid)
    }

    /**
     * Stores a picture received from a contact and returns its reference. Call inside the
     * transaction that records the reference; a rollback leaves an orphan for [sweep].
     */
    fun writeReceived(bytes: ByteArray): String {
        val name = PREFIX + UUID.randomUUID()
        directory.mkdirs()
        FileOutputStream(File(directory, name)).use {
            it.write(bytes)
            it.fd.sync()
        }
        return name
    }

    @Synchronized
    fun setContact(contactId: String, picture: AvatarInput?): Admission<Unit> = store(picture) { ref ->
        val dao = chat.installationDao()
        val current = dao.contact(contactId) ?: return@store false
        dao.updateContact(current.copy(avatarRef = ref))
        true
    }

    fun file(ref: String): File? =
        File(directory, ref).takeIf { ref.startsWith(PREFIX) && it.parentFile == directory && it.isFile }

    /** Deletes files no row refers to, including those left by an interrupted change. */
    @Synchronized
    fun sweep() {
        // Listed and deleted inside the transaction, so a received picture cannot appear in between.
        chat.inTransaction {
            val referenced =
            chat.supportDatabase().query(
                "SELECT avatarRef FROM contact WHERE avatarRef IS NOT NULL " +
                    "UNION SELECT receivedAvatarRef FROM contact WHERE receivedAvatarRef IS NOT NULL " +
                    "UNION SELECT avatarRef FROM installation WHERE avatarRef IS NOT NULL",
            ).use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toSet() }
            directory.listFiles()?.filter { it.name.startsWith(PREFIX) && it.name !in referenced }?.forEach { it.delete() }
        }
    }

    private fun store(picture: AvatarInput?, assign: (String?) -> Boolean): Admission<Unit> {
        val ref = picture?.let { input ->
            val bytes = input.copyBytes()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outMimeType !in TYPES || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return rejected(ErrorCode.Unsupported)
            }
            if (bounds.outWidth > MAX_SIDE || bounds.outHeight > MAX_SIDE) return rejected(ErrorCode.Oversize)
            val name = PREFIX + UUID.randomUUID()
            directory.mkdirs()
            FileOutputStream(File(directory, name)).use {
                it.write(bytes)
                it.fd.sync()
            }
            name
        }
        if (!chat.inTransaction { assign(ref) }) {
            sweep()
            return rejected(ErrorCode.Invalid)
        }
        sweep()
        return Admission.Accepted(Unit)
    }

    private fun rejected(code: ErrorCode) = Admission.Rejected(ChatError(code, false, NextAction.None))
}
