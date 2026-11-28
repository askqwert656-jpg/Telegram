package org.telegram.messenger;

import com.example.tgarchive.database.Folder42Database;

import android.app.backup.BackupAgentHelper;
import android.app.backup.BackupDataInput;
import android.app.backup.BackupDataOutput;
import android.app.backup.BackupManager;
import android.app.backup.FileBackupHelper;
import android.app.backup.SharedPreferencesBackupHelper;
import android.database.Cursor;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public class BackupAgent extends BackupAgentHelper {

    private static BackupManager backupManager;
    private static final String ARCHIVE_SNAPSHOT = "folder42_backup.zip";
    private static final String DATABASE_NAME = "potuzhnogram_folder_42.db";

    @Override
    public void onCreate() {
        addHelper("prefs", new SharedPreferencesBackupHelper(
                this, "saved_tokens", "saved_tokens_login"));
        // FileBackupHelper works with files inside filesDir. A single snapshot keeps
        // both the Room database and archived media together during Android restore.
        addHelper("folder42_snapshot", new FileBackupHelper(this, ARCHIVE_SNAPSHOT));
    }

    @Override
    public void onBackup(ParcelFileDescriptor oldState, BackupDataOutput data,
                         ParcelFileDescriptor newState) throws IOException {
        createArchiveSnapshot();
        super.onBackup(oldState, data, newState);
    }

    @Override
    public void onRestore(BackupDataInput data, int appVersionCode,
                          ParcelFileDescriptor newState) throws IOException {
        super.onRestore(data, appVersionCode, newState);
        restoreArchiveSnapshot();
    }

    private void createArchiveSnapshot() throws IOException {
        // Room uses SQLite WAL. Checkpoint committed rows before copying the database.
        try {
            Cursor checkpoint = Folder42Database.getInstance(this)
                    .getOpenHelper().getWritableDatabase()
                    .query("PRAGMA wal_checkpoint(FULL)");
            checkpoint.close();
        } catch (Exception e) {
            FileLog.e(e);
        }

        File snapshot = new File(getFilesDir(), ARCHIVE_SNAPSHOT);
        File database = getDatabasePath(DATABASE_NAME);
        File mediaRoot = new File(getFilesDir(), "folder42_media");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(snapshot))) {
            if (database.isFile()) {
                addFile(zip, database, "databases/" + DATABASE_NAME);
            }
            addDirectory(zip, mediaRoot, "files/folder42_media/");
        }
    }

    private static void addDirectory(ZipOutputStream zip, File directory,
                                     String entryPrefix) throws IOException {
        if (!directory.isDirectory()) return;
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                addDirectory(zip, child, entryPrefix + child.getName() + "/");
            } else if (child.isFile()) {
                addFile(zip, child, entryPrefix + child.getName());
            }
        }
    }

    private static void addFile(ZipOutputStream zip, File file, String entryName)
            throws IOException {
        zip.putNextEntry(new ZipEntry(entryName));
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                zip.write(buffer, 0, read);
            }
        }
        zip.closeEntry();
    }

    private void restoreArchiveSnapshot() throws IOException {
        File snapshot = new File(getFilesDir(), ARCHIVE_SNAPSHOT);
        if (!snapshot.isFile()) return;

        File appDataRoot = getFilesDir().getParentFile();
        if (appDataRoot == null) return;
        File expectedDatabase = getDatabasePath(DATABASE_NAME).getCanonicalFile();
        File mediaRoot = new File(getFilesDir(), "folder42_media").getCanonicalFile();
        String mediaRootPath = mediaRoot.getCanonicalPath() + File.separator;

        try (ZipInputStream zip = new ZipInputStream(new FileInputStream(snapshot))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (entry.isDirectory()) {
                    zip.closeEntry();
                    continue;
                }
                File destination;
                if (name.equals("databases/" + DATABASE_NAME)) {
                    destination = expectedDatabase;
                } else if (name.startsWith("files/folder42_media/")) {
                    destination = new File(appDataRoot, name).getCanonicalFile();
                    if (!destination.getCanonicalPath().startsWith(mediaRootPath)) {
                        zip.closeEntry();
                        continue;
                    }
                } else {
                    zip.closeEntry();
                    continue;
                }
                File parent = destination.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new IOException("Cannot create Folder 42 restore directory");
                }
                try (FileOutputStream output = new FileOutputStream(destination)) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = zip.read(buffer)) != -1) {
                        output.write(buffer, 0, read);
                    }
                    output.getFD().sync();
                }
                zip.closeEntry();
            }
        }
        // The restored archive is now in its normal database/files locations.
        // Keep the snapshot until the next backup cycle replaces it.
    }

    public static void requestBackup() {
        if (backupManager == null && ApplicationLoader.applicationContext != null) {
            backupManager = new BackupManager(ApplicationLoader.applicationContext);
        }
        if (backupManager != null) {
            backupManager.dataChanged();
        }
    }
}
