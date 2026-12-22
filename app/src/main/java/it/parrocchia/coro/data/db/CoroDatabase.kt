package it.parrocchia.coro.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        SongEntity::class,
        MassPlanEntity::class,
        MassPhaseEntity::class,
        PlannedTrackEntity::class,
        SongLyricsEntity::class,
        KaraokeClientEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class CoroDatabase : RoomDatabase() {
    abstract fun coroDao(): CoroDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE songs ADD COLUMN defaultMixerConfigJson TEXT")
            }
        }

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `song_lyrics` (
                        `songId` INTEGER NOT NULL,
                        `mode` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `rawContent` TEXT NOT NULL,
                        `normalizedJson` TEXT NOT NULL,
                        `offsetMs` INTEGER NOT NULL DEFAULT 0,
                        `sourceFileUri` TEXT,
                        `updatedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`songId`),
                        FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `karaoke_clients` (
                        `clientId` TEXT NOT NULL,
                        `displayName` TEXT NOT NULL,
                        `section` TEXT,
                        `tokenHash` TEXT NOT NULL,
                        `isAllowed` INTEGER NOT NULL DEFAULT 1,
                        `lastSeenAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`clientId`)
                    )
                    """.trimIndent()
                )
            }
        }

        @Volatile
        private var instance: CoroDatabase? = null

        fun getInstance(context: Context): CoroDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    CoroDatabase::class.java,
                    "coro_parrocchiale.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build()
                    .also { instance = it }
            }
    }
}
