package us.voidpoint.arqs.chat.runtime.roomprobe

import androidx.room.Room
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class ProbeDatabaseTest {
    @Test fun generatedDaoRollsBackFailedWrite() {
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ProbeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            assertThrows(IllegalStateException::class.java) {
                database.runInTransaction(Runnable {
                    database.rows().insert(ProbeRow(1))
                    error("fixture rollback")
                })
            }
            assertEquals(0, database.rows().count())
            database.rows().insert(ProbeRow(2))
            assertEquals(1, database.rows().count())
        } finally {
            database.close()
        }
    }
}
