package us.voidpoint.arqs.chat.ui

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Lets an app the user picks read one stored file without a copy being made. Not exported: only the
 * holder of a grant for that one address can read it, and nothing can be written.
 */
class OpenFileProvider : ContentProvider() {
    override fun onCreate() = true

    private fun file(uri: Uri): File? {
        val path = uri.pathSegments.joinToString("/")
        if (!STORED.matches(path)) return null
        return File(root(context!!), path).takeIf { it.isFile }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read only")
        return ParcelFileDescriptor.open(file(uri) ?: throw FileNotFoundException(), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = uri.getQueryParameter(TYPE) ?: "application/octet-stream"

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor? {
        val file = file(uri) ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns, 1).apply {
            addRow(columns.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> uri.getQueryParameter(NAME)
                    OpenableColumns.SIZE -> file.length()
                    else -> null
                }
            })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

    companion object {
        private const val NAME = "name"
        private const val TYPE = "type"
        /** The names the app gives its files; nothing else under its storage can be asked for. */
        private val STORED = Regex("f-[0-9a-f-]{36}|chunked/(src/s|obj/r)-[0-9a-f-]{36}")

        private fun root(context: Context) = File(context.noBackupFilesDir, "files")

        /** Null when [file] is not one of the app's stored files. */
        fun address(context: Context, file: File, name: String, type: String): Uri? {
            val path = file.relativeToOrNull(root(context))?.invariantSeparatorsPath ?: return null
            if (!STORED.matches(path)) return null
            return Uri.Builder().scheme("content").authority("${context.packageName}.open").path(path)
                .appendQueryParameter(NAME, name).appendQueryParameter(TYPE, type).build()
        }

        /** False when no app can take it. */
        fun openElsewhere(context: Context, file: File, name: String, type: String): Boolean {
            val address = address(context, file, name, type) ?: return false
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(address, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            return try {
                context.startActivity(view)
                true
            } catch (_: RuntimeException) {
                false
            }
        }
    }
}
