package com.chatvault.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.chatvault.app.data.dao.MessageDao
import com.chatvault.app.data.dao.SessionDao
import com.chatvault.app.data.entity.MessageEntity
import com.chatvault.app.data.entity.SessionEntity

@Database(
    entities = [SessionEntity::class, MessageEntity::class],
    version = 2,
    exportSchema = false
)
abstract class ChatVaultDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao
    abstract fun messageDao(): MessageDao

    companion object {
        @Volatile
        private var INSTANCE: ChatVaultDatabase? = null

        /**
         * Preserves v1 saved chats when upgrading to v2 by adding the `sender` column.
         */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE messages ADD COLUMN sender TEXT NOT NULL DEFAULT 'unknown'"
                )
            }
        }

        fun getInstance(context: Context): ChatVaultDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    ChatVaultDatabase::class.java,
                    "chatvault.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
