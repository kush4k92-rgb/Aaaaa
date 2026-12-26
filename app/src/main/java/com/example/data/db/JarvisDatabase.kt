package com.example.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ChatThreadEntity::class,
        ChatMessageEntity::class,
        ProjectEntity::class,
        TaskEntity::class,
        ProviderProfileEntity::class,
        MemoryItemEntity::class,
        SkillEntity::class,
        KnowledgeDocEntity::class,
        StudioArtifactEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class JarvisDatabase : RoomDatabase() {
    abstract fun jarvisDao(): JarvisDao

    companion object {
        @Volatile
        private var INSTANCE: JarvisDatabase? = null

        /**
         * Preserves all user threads, messages, projects, tasks, provider profiles, memories,
         * skills, knowledge docs, and studio artifacts across schema upgrades.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_chat_messages_timestamp ON chat_messages(timestamp)")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE provider_profiles ADD COLUMN isEnabled INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE provider_profiles ADD COLUMN pinOrder INTEGER")
                db.execSQL("ALTER TABLE provider_profiles ADD COLUMN capabilitiesCsv TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE provider_profiles ADD COLUMN verifiedModelsCsv TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE provider_profiles ADD COLUMN lastLatencyMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE provider_profiles SET pinOrder = 1 WHERE isDefault = 1 AND pinOrder IS NULL")
            }
        }

        fun getInstance(context: Context): JarvisDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    JarvisDatabase::class.java,
                    "jarvis_2_local.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
