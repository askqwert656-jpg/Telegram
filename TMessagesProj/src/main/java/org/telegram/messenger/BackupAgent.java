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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class BackupAgent extends BackupAgentHelper {

    private static BackupManager backupManager;
    private static final String ARCHIVE_SNAPSHOT = "folder42_backup.zip";
    private static final String DATABASE_NAME = "potuzhnogram_folder_42.db";

    @Override
    public void onCreate() {
        addHelper("prefs", new SharedPreferencesBackupHelper(
                this, "saved_tokens", "saved_tokens_login",
                "folder42_archive_settings", "folder42_pending_delete_events"));
        // FileBackupHelper works with files inside filesDir. A single snapshot keeps
        // both the Room database and archived media together during Android restore.
        addHelper("folder42_snapshot", new FileBackupHelper(this, ARCHIVE_SNAPSHOT));
    }

    @Override
    public void onBackup(ParcelFileDescriptor oldState, BackupDataOutput data,
                         ParcelFileDescriptor newState) throws IOException {
        // Snapshot on the archive's serial executor so queued database writes and
        // media copies finish before the ZIP is read. Never back up a half-written copy.
        CountDownLatch completed = new CountDownLatch(1);
        AtomicBoolean success = new AtomicBoolean(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Folder42ArchiveManager.runBackupOperation(ready -> {
            try {
                if (!ready) {
                    throw new IOException("Folder 42 media tasks did not settle before backup");
                }
                createArchiveSnapshot();
                success.set(true);
            } catch (Throwable error) {
                failure.set(error);
                FileLog.e(error);
            } finally {
                completed.countDown();
            }
        });
        try {
            if (!completed.await(90, TimeUnit.SECONDS)) {
                throw new IOException("Timed out while preparing Folder 42 backup");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while preparing Folder 42 backup", error);
        }
        if (!success.get()) {
            Throwable error = failure.get();
            throw new IOException("Could not create a consistent Folder 42 backup", error);
        }
        super.onBackup(oldState, data, newState);
    }

    @Override
    public void onRestore(BackupDataInput data, int appVersionCode,
                          ParcelFileDescriptor newState) throws IOException {
        super.onRestore(data, appVersionCode, newState);
        restoreArchiveSnapshot();
    }

    private void createArchiveSnapshot() throws IOException {
        // Require a completed WAL checkpoint before copying the main SQLite file.
        try {
            Cursor checkpoint = Folder42Database.getInstance(this)
                    .getOpenHelper().getWritableDatabase()
                    .query("PRAGMA wal_checkpoint(TRUNCATE)");
            try {
                if (!checkpoint.moveToFirst() || checkpoint.getInt(0) != 0) {
                    throw new IOException("Folder 42 database is busy; backup was not created");
                }
            } finally {
                checkpoint.close();
            }
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("Could not checkpoint Folder 42 database", error);
        }

        File snapshot = new File(getFilesDir(), ARCHIVE_SNAPSHOT);
        File temporary = new File(getFilesDir(), ARCHIVE_SNAPSHOT + ".tmp");
        File previous = new File(getFilesDir(), ARCHIVE_SNAPSHOT + ".previous");
        File database = getDatabasePath(DATABASE_NAME);
        File mediaRoot = new File(getFilesDir(), "folder42_media");
        if (!database.isFile() || database.length() == 0) {
            throw new IOException("Folder 42 database is missing; backup was not created");
        }

        deleteFileOrDirectory(temporary);
        deleteFileOrDirectory(previous);
        boolean previousMoved = false;
        try {
            try (FileOutputStream fileOutput = new FileOutputStream(temporary);
                 ZipOutputStream zip = new ZipOutputStream(fileOutput)) {
                addFile(zip, database, "databases/" + DATABASE_NAME);
                addDirectory(zip, mediaRoot, "files/folder42_media/");
                zip.finish();
                zip.flush();
                fileOutput.getFD().sync();
            }

            // Swap the completed snapshot into place only after the ZIP is fully
            // written and synced. Preserve the previous backup if the rename fails.
            if (snapshot.exists()) {
                if (!snapshot.renameTo(previous)) {
                    throw new IOException("Could not preserve the previous Folder 42 backup");
                }
                previousMoved = true;
            }
            if (!temporary.renameTo(snapshot)) {
                if (previousMoved) {
                    previous.renameTo(snapshot);
                    previousMoved = false;
                }
                throw new IOException("Could not finalize the Folder 42 backup snapshot");
            }
            deleteFileOrDirectory(previous);
        } catch (IOException error) {
            deleteFileOrDirectory(temporary);
            if (previousMoved && previous.exists() && !snapshot.exists()) {
                previous.renameTo(snapshot);
            }
            throw error;
        } catch (Throwable error) {
            deleteFileOrDirectory(temporary);
            if (previousMoved && previous.exists() && !snapshot.exists()) {
                previous.renameTo(snapshot);
            }
            throw new IOException("Could not write Folder 42 backup snapshot", error);
        }
    }

    private static void deleteFileOrDirectory(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteFileOrDirectory(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private static void addDirectory(ZipOutputStream zip, File directory,
                                     String entryPrefix) throws IOException {
        if (!directory.isDirectory()) return;
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                addDirectory(zip, child, entryPrefix + child.getName() + "/");
            } else if (child.isFile() && !child.getName().endsWith(".tmp") &&
                    !child.getName().endsWith(".restore_tmp")) {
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
