package us.voidpoint.arqs.chat.runtime.storage

import android.app.Application
import androidx.room.Room
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.UUID

class StorageTestFixture {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val name: String = "chat-storage-${UUID.randomUUID()}"
    val file: File = context.getDatabasePath(name)

    private var database: ChatDatabase? = null

    fun open(): ChatStore {
        val db = Room.databaseBuilder(context, ChatDatabase::class.java, name)
            .allowMainThreadQueries()
            .build()
        database = db
        return ChatStore(db)
    }

    fun database(): ChatDatabase = database ?: error("database is not open")

    fun closeDatabase() {
        database?.close()
        database = null
    }

    fun reopen(): ChatStore {
        closeDatabase()
        return open()
    }

    fun close() {
        closeDatabase()
        context.deleteDatabase(name)
    }
}