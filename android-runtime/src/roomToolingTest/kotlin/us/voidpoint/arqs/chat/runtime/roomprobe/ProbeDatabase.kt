package us.voidpoint.arqs.chat.runtime.roomprobe

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase

@Entity data class ProbeRow(@PrimaryKey val id: Int)

@Dao interface ProbeDao {
    @Insert fun insert(row: ProbeRow)
    @Query("SELECT COUNT(*) FROM ProbeRow") fun count(): Int
}

@Database(entities = [ProbeRow::class], version = 1, exportSchema = false)
abstract class ProbeDatabase : RoomDatabase() {
    abstract fun rows(): ProbeDao
}
