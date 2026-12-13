package com.midrive.gallery.data.local.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        LocalMediaEntity::class,
        CloudMediaEntity::class,
        UnifiedMediaEntity::class,
        PendingOperationEntity::class,
        UploadExclusionEntity::class,
    ],
    version = 5,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun localMediaDao(): LocalMediaDao
    abstract fun cloudMediaDao(): CloudMediaDao
    abstract fun unifiedMediaDao(): UnifiedMediaDao
    abstract fun pendingOperationDao(): PendingOperationDao
    abstract fun uploadExclusionDao(): UploadExclusionDao

    companion object {
        private const val DB_NAME = "midrive_gallery.db"

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cloud_media ADD COLUMN cloudThumbUrl TEXT")
                db.execSQL("ALTER TABLE unified_media ADD COLUMN cloudThumbUrl TEXT")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE local_media ADD COLUMN isSlimThumbnail INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE unified_media ADD COLUMN isSlimThumbnail INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_unified_media_bucketName_displayState_takenTimeMs` ON `unified_media` (`bucketName`, `displayState`, `takenTimeMs` DESC)",
                )
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE local_media ADD COLUMN slimCheckPending INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE local_media ADD COLUMN mediaGeneration INTEGER NOT NULL DEFAULT 0")
                // Recheck each collection when readable, even if only one permission is granted today.
                db.execSQL("UPDATE local_media SET slimCheckPending = 1 WHERE isSlimThumbnail = 0")
                db.execSQL("DELETE FROM unified_media WHERE displayState = 'LOCAL_ONLY'")
                // Old failed deletes require a new selection and confirmation.
                db.execSQL("DELETE FROM pending_operations WHERE opType = 'DELETE_CLOUD'")
            }
        }

        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                DB_NAME,
            )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                .build()
    }
}
