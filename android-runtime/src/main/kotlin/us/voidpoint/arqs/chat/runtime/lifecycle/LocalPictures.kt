package us.voidpoint.arqs.chat.runtime.lifecycle

import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.AvatarInput
import us.voidpoint.arqs.chat.contract.AvatarSource
import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.contract.PicturePart
import us.voidpoint.arqs.chat.runtime.storage.ChatStore

private const val MAX_SIDE = 4096
private const val PREFIX = "avatar-"
private const val WHOLE = ".whole"
private const val PART = ".part"
private val TYPES = setOf("image/png", "image/jpeg", "image/webp")

/**
 * Own and contact pictures. Nothing here touches the outbox. Only the own picture is ever sent, and
 * only after [shareOwn] or a choice made with [setOwn]; see `publishOwnAvatar`. [directory] must be excluded from backup and device transfer; use
 * `Context.noBackupFilesDir`. Calls block.
 *
 * Beside a picture `avatar-x` that was cut out of a larger one lie `avatar-x.whole` and `avatar-x.part`, for
 * adjusting it later. They are written before anything refers to the picture, are never sent, and go with it.
 */
class LocalPictures(
    private val chat: ChatStore,
    private val directory: File,
) {
    /** A null [picture] clears it. [adjusted]: another part of the present one, which is no new consent to share it. */
    @Synchronized
    fun setOwn(picture: AvatarInput?, adjusted: Boolean = false): Admission<Unit> = store(picture) { ref ->
        val dao = chat.installationDao()
        val current = dao.installation() ?: return@store false
        // Choosing a picture is the consent to share it. A removal is told only if one was shared.
        val shared = current.shareAvatar || ref != null && !(adjusted && current.avatarRef != null)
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
        write(name, bytes)
        return name
    }

    @Synchronized
    fun setContact(contactId: String, picture: AvatarInput?): Admission<Unit> = store(picture) { ref ->
        val dao = chat.installationDao()
        val current = dao.contact(contactId) ?: return@store false
        dao.updateContact(current.copy(avatarRef = ref))
        true
    }

    /** What the picture was cut out of, or the picture itself if it was set before that was possible. */
    @Synchronized
    fun source(ref: String): AvatarSource? {
        val picture = file(ref) ?: return null
        val part = runCatching {
            val (x, y, zoom) = File(directory, ref + PART).readText().split(' ').map { it.toFloat() }
            PicturePart(x, y, zoom)
        }.getOrNull()
        val whole = File(directory, ref + WHOLE).takeIf { part != null && it.isFile }
        return if (whole == null) AvatarSource(picture.readBytes(), null) else AvatarSource(whole.readBytes(), part)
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
            directory.listFiles()?.filter { it.name.startsWith(PREFIX) && it.name.substringBefore('.') !in referenced }?.forEach { it.delete() }
        }
    }

    private fun store(picture: AvatarInput?, assign: (String?) -> Boolean): Admission<Unit> {
        val ref = picture?.let { input ->
            val bytes = input.copyBytes()
            val whole = input.copyWhole()
            listOfNotNull(bytes, whole).firstNotNullOfOrNull(::problem)?.let { return rejected(it) }
            val name = PREFIX + UUID.randomUUID()
            directory.mkdirs()
            input.part?.let { part ->
                write(name + WHOLE, whole!!)
                write(name + PART, "${part.x} ${part.y} ${part.zoom}".toByteArray())
            }
            write(name, bytes)
            name
        }
        if (!chat.inTransaction { assign(ref) }) {
            sweep()
            return rejected(ErrorCode.Invalid)
        }
        sweep()
        return Admission.Accepted(Unit)
    }

    private fun problem(picture: ByteArray): ErrorCode? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(picture, 0, picture.size, bounds)
        if (bounds.outMimeType !in TYPES || bounds.outWidth <= 0 || bounds.outHeight <= 0) return ErrorCode.Unsupported
        return ErrorCode.Oversize.takeIf { bounds.outWidth > MAX_SIDE || bounds.outHeight > MAX_SIDE }
    }

    private fun write(name: String, bytes: ByteArray) = FileOutputStream(File(directory, name)).use {
        it.write(bytes)
        it.fd.sync()
    }

    private fun rejected(code: ErrorCode) = Admission.Rejected(ChatError(code, false, NextAction.None))
}
