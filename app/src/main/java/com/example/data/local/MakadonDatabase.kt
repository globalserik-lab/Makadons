package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ConversationEntity::class,
        MessageEntity::class,
        GroupEntity::class,
        GroupMemberEntity::class,
        OutboxMessageEntity::class,
    ],
    version = 2,
    exportSchema = false,
)
abstract class MakadonDatabase : RoomDatabase() {
    abstract fun dao(): MakadonDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                listOf("messages", "outbox_messages").forEach { table ->
                    db.execSQL("ALTER TABLE $table ADD COLUMN replyToMessageId TEXT NOT NULL DEFAULT ''")
                    db.execSQL("ALTER TABLE $table ADD COLUMN replyToSenderId TEXT NOT NULL DEFAULT ''")
                    db.execSQL("ALTER TABLE $table ADD COLUMN replyToSenderName TEXT NOT NULL DEFAULT ''")
                    db.execSQL("ALTER TABLE $table ADD COLUMN replyToText TEXT NOT NULL DEFAULT ''")
                    db.execSQL("ALTER TABLE $table ADD COLUMN replyToType TEXT NOT NULL DEFAULT ''")
                }
            }
        }

        @Volatile
        private var INSTANCE: MakadonDatabase? = null

        fun getInstance(context: Context): MakadonDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    MakadonDatabase::class.java,
                    "makadon_local_v2.db",
                )
                    .addMigrations(MIGRATION_1_2)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
