package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ConversationEntity::class,
        MessageEntity::class,
        GroupEntity::class,
        GroupMemberEntity::class,
        OutboxMessageEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class MakadonDatabase : RoomDatabase() {
    abstract fun dao(): MakadonDao

    companion object {
        @Volatile
        private var INSTANCE: MakadonDatabase? = null

        fun getInstance(context: Context): MakadonDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    MakadonDatabase::class.java,
                    "makadon_local_v2.db",
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
