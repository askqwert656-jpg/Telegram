package com.example.tgarchive.database;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

/**
 * Private local database for Folder 42. No destructive migration fallback is configured:
 * future schema changes must provide explicit migrations to preserve saved records.
 */
@Database(
    entities = {ArchivedChatEntity.class, ArchivedMessageEntity.class, MessageEditEntity.class},
    version = SCHEMA_VERSION,
    exportSchema = false
)
public abstract class Folder42Database extends RoomDatabase {
    // Keep Room and portable backup validation on the same schema version.
    public static final int SCHEMA_VERSION = 4;
    private static final Migration MIGRATION_1_2 = new Migration(1, 2) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE folder42_chats ADD COLUMN is_active INTEGER NOT NULL DEFAULT 1");
        }
    };
    private static final Migration MIGRATION_2_3 = new Migration(2, 3) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE folder42_messages ADD COLUMN archive_type INTEGER NOT NULL DEFAULT 0");
            database.execSQL("DROP INDEX IF EXISTS index_folder42_messages_chat_id_message_id");
        }
    };
    private static final Migration MIGRATION_3_4 = new Migration(3, 4) {
        @Override
        public void migrate(SupportSQLiteDatabase database) {
            database.execSQL("CREATE INDEX IF NOT EXISTS `index_folder42_messages_chat_id_archive_type_message_id` ON `folder42_messages` (`chat_id`, `archive_type`, `message_id`)");
            database.execSQL("CREATE INDEX IF NOT EXISTS `index_folder42_messages_date_record_id` ON `folder42_messages` (`date`, `record_id`)");
        }
    };
    private static volatile Folder42Database INSTANCE;

    public abstract Folder42Dao folder42Dao();

    /** Close the singleton before a verified Folder 42 database replacement. */
    public static void closeInstance() {
        synchronized (Folder42Database.class) {
            if (INSTANCE != null) {
                INSTANCE.close();
                INSTANCE = null;
            }
        }
    }

    public static Folder42Database getInstance(@NonNull Context context) {
        Folder42Database instance = INSTANCE;
        if (instance == null) {
            synchronized (Folder42Database.class) {
                instance = INSTANCE;
                if (instance == null) {
                    instance = Room.databaseBuilder(
                        context.getApplicationContext(),
                        Folder42Database.class,
                        "potuzhnogram_folder_42.db"
                    ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4).build();
                    INSTANCE = instance;
                }
            }
        }
        return instance;
    }
}
