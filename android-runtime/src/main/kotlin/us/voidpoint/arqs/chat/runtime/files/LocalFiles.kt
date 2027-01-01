package us.voidpoint.arqs.chat.runtime.files

import android.content.Context
import android.os.storage.StorageManager
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import us.voidpoint.arqs.chat.files.FileLimits
import us.voidpoint.arqs.chat.runtime.storage.ChatStore

/** Free and total bytes of the volume that holds app files. */
fun interface StorageSpace {
    /** Bytes that may still be written without touching the reserve. */
    fun availableForFiles(directory: File): Long

    companion object {
        /** The volume figures of the file system; used where the platform service is not. */
        val Volume = StorageSpace {
            val existing = generateSequence(it) { file -> file.parentFile }.first { file -> file.exists() }
            FileLimits.availableForFiles(existing.usableSpace, existing.totalSpace)
        }
    }
}

/** Counts what the system could free by clearing caches. */
class AndroidStorageSpace(context: Context) : StorageSpace {
    private val manager = context.getSystemService(StorageManager::class.java)

    override fun availableForFiles(directory: File): Long = try {
        directory.mkdirs()
        val usable = manager.getAllocatableBytes(manager.getUuidForPath(directory))
        FileLimits.availableForFiles(usable, directory.totalSpace)
    } catch (_: IOException) {
        StorageSpace.Volume.availableForFiles(directory)
    }
}

/** True when a write failed because the volume is full, which no retry of the same input fixes. */
fun IOException.isNoSpace(): Boolean = generateSequence<Throwable>(this) { it.cause }
    .any { it.message?.let { text -> "ENOSPC" in text || "No space left" in text } == true }

/**
 * App-private files under random local names: received and sent files, and the outbox's file
 * payloads and envelopes, which never go into database rows. [directory] must be excluded from
 * backup. Every writer records the name in the transaction that is running when it writes, and
 * [sweep] runs in a transaction of its own, so it never deletes a file about to be referenced.
 */
open class LocalFiles(
    private val chat: ChatStore,
    val directory: File,
) {
    /** A new file with these bytes, durable before this returns. */
    open fun write(bytes: ByteArray): String {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("cannot create the file directory")
        val name = PREFIX + UUID.randomUUID()
        val file = File(directory, name)
        if (!file.createNewFile()) throw IOException("file exists")
        try {
            FileOutputStream(file).use {
                it.write(bytes)
                it.fd.sync()
            }
            syncDirectory()
        } catch (e: IOException) {
            file.delete()
            throw e
        }
        return name
    }

    fun read(name: String): ByteArray? = file(name)?.readBytes()

    fun file(name: String): File? = File(directory, name).takeIf {
        it.isFile && (name.startsWith(PREFIX) && it.parentFile == directory || CHUNKED.matches(name))
    }

    fun delete(name: String) {
        file(name)?.delete()
        kept(name).deleteRecursively()
    }

    /** Holds a folder for each file that something was made of. */
    val keptRoot get() = File(directory, KEPT)

    /** The folder for what the app made of the file of this name, such as its preview. */
    fun kept(name: String) = File(File(directory, KEPT), name.replace('/', '_'))

    /** Deletes what was made of files that are gone. Runs after the sweeps that delete files. */
    fun sweepKept() {
        File(directory, KEPT).listFiles()?.filter { !File(directory, it.name.replace('_', '/')).isFile }
            ?.forEach { it.deleteRecursively() }
    }

    /** A database value standing for [bytes] kept in a file. */
    fun reference(bytes: ByteArray): ByteArray = REFERENCE + write(bytes).toByteArray()

    fun isReference(value: ByteArray): Boolean =
        value.size > REFERENCE.size && REFERENCE.indices.all { value[it] == REFERENCE[it] }

    /** The bytes [value] stands for; [value] itself when it is not a reference. */
    fun resolve(value: ByteArray): ByteArray? = if (isReference(value)) read(name(value)) else value

    private fun name(reference: ByteArray) = String(reference, REFERENCE.size, reference.size - REFERENCE.size)

    /** Deletes files no file record or unfinished outbox row refers to. */
    fun sweep() = chat.inTransaction {
        val files = directory.listFiles()?.filter { it.name.startsWith(PREFIX) }.orEmpty()
        if (files.isEmpty()) return@inTransaction
        val referenced = HashSet(chat.fileDao().localNames())
        (chat.outboxDao().binaryPayloads() + chat.outboxDao().binaryEnvelopes())
            .filter(::isReference).forEach { referenced += name(it) }
        files.filter { it.name !in referenced }.forEach { it.delete() }
    }

    private fun syncDirectory() {
        try {
            val descriptor = Os.open(directory.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(descriptor)
            } finally {
                Os.close(descriptor)
            }
        } catch (_: android.system.ErrnoException) {
            // The file itself is synced; a lost directory entry reads as a missing file.
        }
    }

    private companion object {
        const val PREFIX = "f-"
        const val KEPT = "kept"
        /** A file of a chunked transfer, in a directory of its own that the transfers sweep. */
        val CHUNKED = Regex("chunked/(src/s|obj/r)-[0-9a-f-]{36}")
        val REFERENCE = byteArrayOf(0) + "blob:".toByteArray()
    }
}
