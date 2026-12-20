package app.shunt.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(entities = [TaskEntity::class], version = 1, exportSchema = true)
abstract class ShuntDatabase : RoomDatabase() {
    abstract fun taskDao(): TaskDao

    companion object {
        const val FILE_NAME = "shunt.db"

        /** Opening is lazy: no disk I/O happens until the first query, so this is safe on the main thread. */
        fun create(context: Context): ShuntDatabase =
            Room.databaseBuilder(context.applicationContext, ShuntDatabase::class.java, FILE_NAME)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
                .build()
    }
}
