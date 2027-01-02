package org.telegram.messenger;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import android.net.Uri;

import com.example.tgarchive.database.Folder42Database;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Portable, user-controlled backup for Folder 42.
 *
 * The ZIP contains the Room database, SQLite sidecars when present, and every
 * saved attachment. Restore validates the manifest and SQLite integrity before
 * replacing the live archive, and rolls the previous files back on failure.
 */
public final class Folder42BackupManager {
    private static final String DATABASE_NAME = "potuzhnogram_folder_42.db";
    private static final String MEDIA_DIRECTORY = "folder42_media";
    private static final String MANIFEST_NAME = "manifest.json";
    private static final int FORMAT_VERSION = 1;
    private static final int MAX_ENTRIES = 100000;
    private static final long MAX_UNCOMPRESSED_BYTES = 8L * 1024L * 1024L * 1024L;

    private Folder42BackupManager() {
    }

    public static void exportArchive(Context context, Uri destination,
                                     Utilities.Callback<Boolean> callback) {
        if (context == null || destination == null) {
            dispatchResult(callback, false);
            return;
        }
        Context appContext = context.getApplicationContext();
        Folder42ArchiveManager.runBackupOperation(ready -> {
            boolean success = false;
            try {
                if (!ready) {
                    throw new IOException("Folder 42 media tasks are still running");
                }
                exportNow(appContext, destination);
                success = true;
            } catch (Throwable error) {
                FileLog.e(error);
            }
            dispatchResult(callback, success);
        });
    }

    public static void restoreArchive(Context context, Uri source,
                                      Utilities.Callback<Boolean> callback) {
        if (context == null || source == null) {
            dispatchResult(callback, false);
            return;
        }
        Context appContext = context.getApplicationContext();
        Folder42ArchiveManager.runBackupOperation(ready -> {
            boolean success = false;
            try {
                if (!ready) {
                    throw new IOException("Folder 42 media tasks are still running");
                }
                restoreNow(appContext, source);
                success = true;
            } catch (Throwable error) {
                FileLog.e(error);
            }
            dispatchResult(callback, success);
        });
    }

    private static void dispatchResult(Utilities.Callback<Boolean> callback, boolean result) {
        if (callback != null) {
            AndroidUtilities.runOnUIThread(() -> callback.run(result));
        }
    }

    private static void exportNow(Context context, Uri destination) throws Exception {
        Folder42Database database = Folder42Database.getInstance(context);
        Cursor checkpoint = database.getOpenHelper().getWritableDatabase()
                .query("PRAGMA wal_checkpoint(FULL)");
        try {
            if (checkpoint.moveToFirst() && checkpoint.getInt(0) != 0) {
                throw new IOException("Could not checkpoint Folder 42 database");
            }
        } finally {
            checkpoint.close();
        }

        // Closing Room flushes SQLite and leaves a stable database snapshot.
        Folder42Database.closeInstance();
        File databaseFile = context.getDatabasePath(DATABASE_NAME);
        if (!databaseFile.isFile() || databaseFile.length() == 0) {
            throw new IOException("Folder 42 database does not exist");
        }

        // Validate every media path stored in the database against the live media tree
        // before exporting. This prevents a valid-looking ZIP from being created when
        // a message row points to an attachment that has already disappeared.
        File mediaRoot = new File(context.getFilesDir(), MEDIA_DIRECTORY);
        String mediaPathPrefix = mediaRoot.getAbsolutePath() + File.separator;
        validateAndRebaseDatabase(databaseFile, mediaPathPrefix, mediaRoot);

        File temporaryZip = File.createTempFile("folder42-", ".zip", context.getCacheDir());
        try {
            JSONArray manifestFiles = new JSONArray();
            try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(temporaryZip))) {
                addFile(zip, databaseFile, "databases/" + DATABASE_NAME, manifestFiles);
                addOptionalFile(zip, new File(databaseFile.getAbsolutePath() + "-wal"),
                        "databases/" + DATABASE_NAME + "-wal", manifestFiles);
                addOptionalFile(zip, new File(databaseFile.getAbsolutePath() + "-shm"),
                        "databases/" + DATABASE_NAME + "-shm", manifestFiles);

                addDirectory(zip, mediaRoot, "files/" + MEDIA_DIRECTORY + "/", manifestFiles);

                JSONObject manifest = new JSONObject();
                manifest.put("formatVersion", FORMAT_VERSION);
                manifest.put("schemaVersion", Folder42Database.SCHEMA_VERSION);
                manifest.put("database", DATABASE_NAME);
                manifest.put("files", manifestFiles);
                zip.putNextEntry(new ZipEntry(MANIFEST_NAME));
                zip.write(manifest.toString().getBytes("UTF-8"));
                zip.closeEntry();
            }

            ContentResolver resolver = context.getContentResolver();
            try (InputStream input = new FileInputStream(temporaryZip);
                 OutputStream output = resolver.openOutputStream(destination, "w")) {
                if (output == null) {
                    throw new IOException("Could not open destination document");
                }
                copy(input, output, null, null);
                output.flush();
            }
            BackupAgent.requestBackup();
        } finally {
            if (temporaryZip.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temporaryZip.delete();
            }
            // Reopen the database lazily only when the archive UI next needs it.
        }
    }

    private static void addOptionalFile(ZipOutputStream zip, File file, String entryName,
                                        JSONArray manifest) throws Exception {
        if (file.isFile() && file.length() > 0) {
            addFile(zip, file, entryName, manifest);
        }
    }

    private static void addDirectory(ZipOutputStream zip, File directory, String prefix,
                                     JSONArray manifest) throws Exception {
        if (!directory.isDirectory()) {
            return;
        }
        File[] children = directory.listFiles();
        if (children == null) {
            throw new IOException("Could not read Folder 42 media directory");
        }
        for (File child : children) {
            if (child.isDirectory()) {
                addDirectory(zip, child, prefix + child.getName() + "/", manifest);
            } else if (child.isFile() && !child.getName().endsWith(".tmp") &&
                    !child.getName().endsWith(".restore_tmp") &&
                    !child.getName().endsWith(".decrypt.tmp")) {
                addFile(zip, child, prefix + child.getName(), manifest);
            }
        }
    }

    private static void addFile(ZipOutputStream zip, File file, String entryName,
                                JSONArray manifest) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long size = 0;
        zip.putNextEntry(new ZipEntry(entryName));
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                zip.write(buffer, 0, read);
                digest.update(buffer, 0, read);
                size += read;
            }
        }
        zip.closeEntry();

        JSONObject item = new JSONObject();
        item.put("path", entryName);
        item.put("size", size);
        item.put("sha256", toHex(digest.digest()));
        manifest.put(item);
    }

    private static void restoreNow(Context context, Uri source) throws Exception {
        File incoming = File.createTempFile("folder42-import-", ".zip", context.getCacheDir());
        File stage = new File(context.getFilesDir(), "folder42_restore_stage");
        try {
            try (InputStream input = context.getContentResolver().openInputStream(source);
                 OutputStream output = new FileOutputStream(incoming)) {
                if (input == null) {
                    throw new IOException("Could not open selected backup");
                }
                copy(input, output, null, new long[]{MAX_UNCOMPRESSED_BYTES});
            }

            deleteRecursively(stage);
            if (!stage.mkdirs() && !stage.isDirectory()) {
                throw new IOException("Could not create restore staging directory");
            }

            Map<String, FileRecord> extracted = new HashMap<>();
            byte[] manifestBytes = null;
            long totalBytes = 0;
            int entryCount = 0;

            try (ZipInputStream zip = new ZipInputStream(new FileInputStream(incoming))) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    if (entry.isDirectory()) {
                        zip.closeEntry();
                        continue;
                    }
                    if (++entryCount > MAX_ENTRIES) {
                        throw new IOException("Backup contains too many files");
                    }
                    String name = entry.getName();
                    if (!isAllowedEntry(name)) {
                        throw new IOException("Backup contains an unsupported path");
                    }
                    if (MANIFEST_NAME.equals(name)) {
                        if (manifestBytes != null) {
                            throw new IOException("Backup manifest is duplicated");
                        }
                        manifestBytes = readLimited(zip, 1024 * 1024);
                    } else {
                        if (extracted.containsKey(name)) {
                            throw new IOException("Backup contains a duplicate file");
                        }
                        File outputFile = new File(stage, name);
                        String stagePath = stage.getCanonicalPath() + File.separator;
                        if (!outputFile.getCanonicalPath().startsWith(stagePath)) {
                            throw new IOException("Backup path is invalid");
                        }
                        File parent = outputFile.getParentFile();
                        if (parent != null && !parent.exists() && !parent.mkdirs()) {
                            throw new IOException("Could not create restore directory");
                        }
                        MessageDigest digest = MessageDigest.getInstance("SHA-256");
                        long size;
                        try (OutputStream output = new FileOutputStream(outputFile)) {
                            size = copy(zip, output, digest, new long[]{MAX_UNCOMPRESSED_BYTES - totalBytes});
                        }
                        totalBytes += size;
                        if (totalBytes > MAX_UNCOMPRESSED_BYTES) {
                            throw new IOException("Backup is too large");
                        }
                        extracted.put(name, new FileRecord(size, toHex(digest.digest())));
                    }
                    zip.closeEntry();
                }
            }

            if (manifestBytes == null) {
                throw new IOException("Backup manifest is missing");
            }
            validateManifest(manifestBytes, extracted);
            File stagedDatabase = new File(stage, "databases/" + DATABASE_NAME);
            if (!stagedDatabase.isFile() || stagedDatabase.length() == 0) {
                throw new IOException("Backup database is missing");
            }
            validateAndRebaseDatabase(stagedDatabase,
                    new File(context.getFilesDir(), MEDIA_DIRECTORY).getAbsolutePath() + File.separator,
                    new File(stage, "files/" + MEDIA_DIRECTORY));

            installStagedArchive(context, stage, stagedDatabase);
            BackupAgent.requestBackup();
        } finally {
            deleteRecursively(stage);
            if (incoming.exists()) {
                //noinspection ResultOfMethodCallIgnored
                incoming.delete();
            }
        }
    }

    private static boolean isAllowedEntry(String name) {
        if (name == null || name.length() == 0 || name.startsWith("/") ||
                name.indexOf('\\') >= 0 || name.contains("../") || name.equals("..") ||
                name.contains("/./") || name.endsWith("/..")) {
            return false;
        }
        if (MANIFEST_NAME.equals(name) ||
                name.equals("databases/" + DATABASE_NAME) ||
                name.equals("databases/" + DATABASE_NAME + "-wal") ||
                name.equals("databases/" + DATABASE_NAME + "-shm")) {
            return true;
        }
        return name.startsWith("files/" + MEDIA_DIRECTORY + "/") &&
                name.length() > ("files/" + MEDIA_DIRECTORY + "/").length();
    }

    private static void validateManifest(byte[] bytes, Map<String, FileRecord> extracted)
            throws Exception {
        JSONObject manifest = new JSONObject(new String(bytes, "UTF-8"));
        if (manifest.optInt("formatVersion", -1) != FORMAT_VERSION ||
                !DATABASE_NAME.equals(manifest.optString("database"))) {
            throw new IOException("Backup format is not supported");
        }
        int schemaVersion = manifest.optInt("schemaVersion", -1);
        if (schemaVersion < 1 || schemaVersion > Folder42Database.SCHEMA_VERSION) {
            throw new IOException("Backup database version is not supported");
        }
        JSONArray files = manifest.optJSONArray("files");
        if (files == null || files.length() != extracted.size()) {
            throw new IOException("Backup file list is incomplete");
        }
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < files.length(); i++) {
            JSONObject item = files.getJSONObject(i);
            String path = item.getString("path");
            FileRecord actual = extracted.get(path);
            if (!seen.add(path) || actual == null ||
                    actual.size != item.getLong("size") ||
                    !actual.sha256.equalsIgnoreCase(item.getString("sha256"))) {
                throw new IOException("Backup integrity check failed");
            }
        }
        if (!seen.contains("databases/" + DATABASE_NAME)) {
            throw new IOException("Backup database is missing from manifest");
        }
    }

    private static void validateStagedMediaReference(String value, File stagedMediaRoot)
            throws IOException {
        if (value == null || value.length() == 0 ||
                "not_downloaded".equals(value) || "not_saved".equals(value) ||
                "not_supported".equals(value) || "cleared".equals(value)) {
            return;
        }
        int marker = value.indexOf("/folder42_media/");
        if (marker < 0) {
            // Older metadata may contain a status token rather than a local path.
            // Absolute paths outside Folder 42 must never be trusted during restore.
            if (new File(value).isAbsolute() || value.contains("folder42_media")) {
                throw new IOException("Backup contains an invalid Folder 42 media reference");
            }
            return;
        }
        String relativePath = value.substring(marker + "/folder42_media/".length());
        if (relativePath.length() == 0) {
            throw new IOException("Backup contains an empty media reference");
        }
        File root = stagedMediaRoot.getCanonicalFile();
        File media = new File(root, relativePath).getCanonicalFile();
        String rootPrefix = root.getPath() + File.separator;
        if (!media.getPath().startsWith(rootPrefix)) {
            throw new IOException("Backup media path is outside the Folder 42 directory");
        }
        if (!media.isFile() || media.length() <= 0) {
            throw new IOException("Backup is missing a referenced Folder 42 media file");
        }
    }

    private static void validateAndRebaseDatabase(File databaseFile, String mediaPathPrefix,
                                                   File stagedMediaRoot)
            throws Exception {
        byte[] header = new byte[16];
        try (InputStream input = new FileInputStream(databaseFile)) {
            int offset = 0;
            while (offset < header.length) {
                int read = input.read(header, offset, header.length - offset);
                if (read < 0) break;
                offset += read;
            }
            if (offset != header.length ||
                    !"SQLite format 3".equals(new String(header, 0, 15, "US-ASCII")) ||
                    header[15] != 0) {
                throw new IOException("Backup database is invalid");
            }
        }

        SQLiteDatabase database = SQLiteDatabase.openDatabase(
                databaseFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
        try {
            Cursor versionCursor = database.rawQuery("PRAGMA user_version", null);
            int version;
            try {
                if (!versionCursor.moveToFirst()) {
                    throw new IOException("Could not read database version");
                }
                version = versionCursor.getInt(0);
            } finally {
                versionCursor.close();
            }
            if (version < 1 || version > Folder42Database.SCHEMA_VERSION) {
                throw new IOException("Backup database schema is not supported");
            }

            Cursor integrity = database.rawQuery("PRAGMA integrity_check", null);
            try {
                if (!integrity.moveToFirst() || !"ok".equalsIgnoreCase(integrity.getString(0))) {
                    throw new IOException("Backup database failed integrity check");
                }
            } finally {
                integrity.close();
            }

            Cursor tables = database.rawQuery(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN " +
                            "('folder42_chats','folder42_messages','folder42_message_edits')", null);
            try {
                if (!tables.moveToFirst() || tables.getInt(0) != 3) {
                    throw new IOException("Backup does not contain a Folder 42 database");
                }
            } finally {
                tables.close();
            }

            // Rebase both the full attachment path and the optional inline preview path.
            // The second field can also be "not_downloaded" when only a Telegram thumb
            // was available, so replacing everything after the first pipe is incorrect.
            ArrayList<String[]> metadataUpdates = new ArrayList<>();
            Cursor mediaRows = database.rawQuery(
                    "SELECT record_id, media_metadata FROM folder42_messages WHERE media_metadata IS NOT NULL",
                    null);
            try {
                while (mediaRows.moveToNext()) {
                    String recordId = mediaRows.getString(0);
                    String metadata = mediaRows.getString(1);
                    if (metadata == null) continue;
                    String[] parts = metadata.split("\\|", 3);
                    if (parts.length < 2) continue;
                    boolean changed = false;
                    for (int i = 1; i < parts.length; i++) {
                        String value = parts[i];
                        if (value == null || value.length() == 0) continue;
                        validateStagedMediaReference(value, stagedMediaRoot);
                        int marker = value.indexOf("/folder42_media/");
                        if (marker >= 0) {
                            parts[i] = mediaPathPrefix + value.substring(
                                    marker + "/folder42_media/".length());
                            changed = true;
                        }
                    }
                    if (changed) {
                        StringBuilder rebased = new StringBuilder(parts[0]);
                        for (int i = 1; i < parts.length; i++) {
                            rebased.append('|').append(parts[i]);
                        }
                        metadataUpdates.add(new String[]{recordId, rebased.toString()});
                    }
                }
            } finally {
                mediaRows.close();
            }
            if (!metadataUpdates.isEmpty()) {
                database.beginTransaction();
                SQLiteStatement updateMetadata = database.compileStatement(
                        "UPDATE folder42_messages SET media_metadata = ? WHERE record_id = ?");
                try {
                    for (String[] update : metadataUpdates) {
                        updateMetadata.clearBindings();
                        updateMetadata.bindString(1, update[1]);
                        updateMetadata.bindString(2, update[0]);
                        updateMetadata.executeUpdateDelete();
                    }
                    database.setTransactionSuccessful();
                } finally {
                    updateMetadata.close();
                    database.endTransaction();
                }
            }
            Cursor checkpoint = database.rawQuery("PRAGMA wal_checkpoint(FULL)", null);
            checkpoint.close();
        } finally {
            database.close();
        }
    }

    private static void installStagedArchive(Context context, File stage,
                                             File stagedDatabase) throws Exception {
        File currentDatabase = context.getDatabasePath(DATABASE_NAME);
        File currentMedia = new File(context.getFilesDir(), MEDIA_DIRECTORY);
        File previous = new File(context.getFilesDir(), "folder42_restore_previous");
        File previousDatabaseDirectory = new File(previous, "databases");
        File previousMedia = new File(previous, "files/" + MEDIA_DIRECTORY);
        File targetDatabaseDirectory = currentDatabase.getParentFile();
        File stagedMedia = new File(stage, "files/" + MEDIA_DIRECTORY);

        deleteRecursively(previous);
        if (!previousDatabaseDirectory.mkdirs() && !previousDatabaseDirectory.isDirectory()) {
            throw new IOException("Could not create rollback directory");
        }
        if (targetDatabaseDirectory != null && !targetDatabaseDirectory.exists() &&
                !targetDatabaseDirectory.mkdirs()) {
            throw new IOException("Could not open database directory");
        }

        Folder42Database.closeInstance();
        boolean newDatabaseInstalled = false;
        boolean newMediaInstalled = false;
        try {
            moveIfExists(currentDatabase, new File(previousDatabaseDirectory, DATABASE_NAME));
            moveIfExists(new File(currentDatabase.getAbsolutePath() + "-wal"),
                    new File(previousDatabaseDirectory, DATABASE_NAME + "-wal"));
            moveIfExists(new File(currentDatabase.getAbsolutePath() + "-shm"),
                    new File(previousDatabaseDirectory, DATABASE_NAME + "-shm"));
            moveIfExists(currentMedia, previousMedia);

            moveRequired(stagedDatabase, currentDatabase);
            newDatabaseInstalled = true;
            moveIfExists(new File(stagedDatabase.getAbsolutePath() + "-wal"),
                    new File(currentDatabase.getAbsolutePath() + "-wal"));
            moveIfExists(new File(stagedDatabase.getAbsolutePath() + "-shm"),
                    new File(currentDatabase.getAbsolutePath() + "-shm"));
            if (stagedMedia.exists()) {
                moveRequired(stagedMedia, currentMedia);
                newMediaInstalled = true;
            } else {
                if (!currentMedia.mkdirs() && !currentMedia.isDirectory()) {
                    throw new IOException("Could not create media directory");
                }
                newMediaInstalled = true;
            }

            Folder42Database restored = Folder42Database.getInstance(context);
            Cursor integrity = restored.getOpenHelper().getReadableDatabase()
                    .query("PRAGMA integrity_check");
            try {
                if (!integrity.moveToFirst() || !"ok".equalsIgnoreCase(integrity.getString(0))) {
                    throw new IOException("Restored Folder 42 database failed verification");
                }
            } finally {
                integrity.close();
            }
        } catch (Throwable error) {
            Folder42Database.closeInstance();
            if (newMediaInstalled) {
                deleteRecursively(currentMedia);
            }
            if (newDatabaseInstalled) {
                deleteIfExists(currentDatabase);
                deleteIfExists(new File(currentDatabase.getAbsolutePath() + "-wal"));
                deleteIfExists(new File(currentDatabase.getAbsolutePath() + "-shm"));
            }

            File oldDatabase = new File(previousDatabaseDirectory, DATABASE_NAME);
            File oldWal = new File(previousDatabaseDirectory, DATABASE_NAME + "-wal");
            File oldShm = new File(previousDatabaseDirectory, DATABASE_NAME + "-shm");
            if (oldDatabase.exists()) moveIfExists(oldDatabase, currentDatabase);
            if (oldWal.exists()) moveIfExists(oldWal, new File(currentDatabase.getAbsolutePath() + "-wal"));
            if (oldShm.exists()) moveIfExists(oldShm, new File(currentDatabase.getAbsolutePath() + "-shm"));
            if (previousMedia.exists()) {
                deleteRecursively(currentMedia);
                moveIfExists(previousMedia, currentMedia);
            }
            Folder42Database.getInstance(context);
            if (error instanceof Exception) throw (Exception) error;
            throw new IOException("Folder 42 restore failed", error);
        }

        deleteRecursively(previous);
    }

    private static void moveRequired(File source, File destination) throws IOException {
        if (!source.exists()) {
            throw new IOException("Restore file is missing");
        }
        moveIfExists(source, destination);
        if (!destination.exists()) {
            throw new IOException("Could not install restore file");
        }
    }

    private static void moveIfExists(File source, File destination) throws IOException {
        if (source == null || destination == null || !source.exists()) {
            return;
        }
        File parent = destination.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Could not create destination directory");
        }
        if (destination.exists()) {
            deleteRecursively(destination);
        }
        if (source.renameTo(destination)) {
            return;
        }
        if (source.isDirectory()) {
            // The live and staging media folders share the app's files filesystem.
            // Require an atomic directory rename: a recursive partial copy must never
            // replace a complete pre-restore archive during rollback.
            throw new IOException("Could not atomically move Folder 42 media directory");
        } else {
            File temporary = new File(parent == null ? destination.getParentFile() : parent,
                    destination.getName() + ".restore_tmp");
            deleteIfExists(temporary);
            try (InputStream input = new FileInputStream(source);
                 FileOutputStream output = new FileOutputStream(temporary)) {
                copy(input, output, null, null);
                output.flush();
                output.getFD().sync();
            }
            if (!temporary.renameTo(destination)) {
                deleteIfExists(temporary);
                throw new IOException("Could not finalize restore file copy");
            }
            if (!source.delete()) {
                // Both complete copies remain on disk; the caller can safely roll back.
                throw new IOException("Could not finalize restore file move");
            }
        }
    }

    private static void deleteIfExists(File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private static byte[] readLimited(InputStream input, int maxBytes) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (output.size() + read > maxBytes) {
                throw new IOException("Backup manifest is too large");
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static long copy(InputStream input, OutputStream output, MessageDigest digest,
                             long[] remainingLimit) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long copied = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (remainingLimit != null && read > remainingLimit[0] - copied) {
                throw new IOException("Backup is too large");
            }
            output.write(buffer, 0, read);
            if (digest != null) {
                digest.update(buffer, 0, read);
            }
            copied += read;
        }
        return copied;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte item : bytes) {
            value.append(String.format(java.util.Locale.US, "%02x", item & 0xff));
        }
        return value.toString();
    }

    private static final class FileRecord {
        final long size;
        final String sha256;

        FileRecord(long size, String sha256) {
            this.size = size;
            this.sha256 = sha256;
        }
    }
}
