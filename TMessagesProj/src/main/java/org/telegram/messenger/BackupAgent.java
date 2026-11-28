package org.telegram.messenger;

import android.app.backup.BackupAgentHelper;
import android.app.backup.BackupManager;
import android.app.backup.SharedPreferencesBackupHelper;
import android.app.backup.FileBackupHelper;
import android.app.backup.BackupDataOutput;
import android.os.ParcelFileDescriptor;
import android.database.Cursor;

import java.io.IOException;

public class BackupAgent extends BackupAgentHelper {

    private static BackupManager backupManager;

    @Override
    public void onCreate() {
        SharedPreferencesBackupHelper helper = new SharedPreferencesBackupHelper(this, "saved_tokens", "saved_tokens_login");
        addHelper("prefs", helper);
        // Folder 42 is a Room database. Back it up as well as preferences so a system
        // restore does not silently restore settings while dropping the archive.
        addHelper("folder42_database", new FileBackupHelper(this,
                "databases/potuzhnogram_folder_42.db"));
    }

    @Override
    public void onBackup(ParcelFileDescriptor oldState, BackupDataOutput data,
                         ParcelFileDescriptor newState) throws IOException {
        // Room uses SQLite WAL. Checkpoint committed records into the main database
        // before FileBackupHelper reads the database file.
        try {
            Cursor checkpoint = Folder42Database.getInstance(this)
                    .getOpenHelper().getWritableDatabase()
                    .query("PRAGMA wal_checkpoint(FULL)");
            checkpoint.close();
        } catch (Exception e) {
            FileLog.e(e);
        }
        super.onBackup(oldState, data, newState);
    }

    public static void requestBackup() {
        if (backupManager == null) {
            backupManager = new BackupManager(ApplicationLoader.applicationContext);
        }
        backupManager.dataChanged();
    }
}
