package org.telegram.messenger;

import android.content.Context;
import android.os.Build;

import android.text.TextUtils;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import org.telegram.messenger.secretmedia.EncryptedFileInputStream;

import com.example.tgarchive.database.ArchivedChatEntity;
import com.example.tgarchive.database.ArchivedMessageEntity;
import com.example.tgarchive.database.Folder42Database;
import com.example.tgarchive.database.MessageEditEntity;

import org.telegram.tgnet.TLRPC;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Local persistence entry points for Folder 42 events.
 * Call these from Telegram's message/update processing after resolving the dialog metadata.
 */
public final class Folder42ArchiveManager {
    private static final ExecutorService executor = Executors.newSingleThreadExecutor();
    // Two workers and a bounded queue keep bulk conversation copies from
    // retaining thousands of media tasks on memory-constrained devices.
    // All submissions originate from archive/background workers, so CallerRunsPolicy
    // applies back-pressure without ever blocking Telegram's UI thread.
    private static final ExecutorService mediaExecutor = new ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(48),
            new ThreadPoolExecutor.CallerRunsPolicy());
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<String>> pendingMedia = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Object mediaTaskLock = new Object();
    private static int activeMediaTasks;
    private static final String PREFS = "folder42_archive_settings";
    private static final String KEY_RETENTION_DAYS = "retention_days";
    private static final java.util.concurrent.ConcurrentHashMap<Integer, Boolean> mediaRecoveryInProgress = new java.util.concurrent.ConcurrentHashMap<>();
    private static final String PENDING_DELETE_PREFS = "folder42_pending_delete_events";
    private static final String KEY_PENDING_DELETE_EVENTS = "events";
    private static final Object pendingDeleteLock = new Object();
    private static boolean pendingDeleteReplayScheduled;

    private Folder42ArchiveManager() {
    }

    /**
     * Requeues every unfinished media save after process restart, using bounded pages.
     * The source is read only from Telegram's local message database; this does not
     * search public chats or bypass secret-chat/view-once protections.
     */
    public static void resumePendingMediaArchives(int account) {
        if (ApplicationLoader.applicationContext == null ||
                account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT ||
                !UserConfig.getInstance(account).isClientActivated() ||
                mediaRecoveryInProgress.putIfAbsent(account, Boolean.TRUE) != null) {
            return;
        }
        executor.execute(() -> loadPendingMediaArchivesBatch(account, Long.MAX_VALUE, "~"));
    }

    /**
     * Pages by a stable (date, record_id) cursor. Unlike OFFSET, keyset paging does
     * not skip rows when earlier media copies finish and disappear from the pending query.
     */
    private static void loadPendingMediaArchivesBatch(int account, long beforeDate, String beforeRecordId) {
        try {
            android.content.Context appContext =
                    ApplicationLoader.applicationContext == null ? null :
                            ApplicationLoader.applicationContext.getApplicationContext();
            if (appContext == null) {
                mediaRecoveryInProgress.remove(account);
                return;
            }
            com.example.tgarchive.database.Folder42Dao dao =
                    Folder42Database.getInstance(appContext).folder42Dao();
            final int batchSize = 24;
            List<ArchivedMessageEntity> pending =
                    dao.getPendingMediaMessagesAfter(batchSize, beforeDate, beforeRecordId);
            if (pending == null || pending.isEmpty()) {
                mediaRecoveryInProgress.remove(account);
                return;
            }

            ArchivedMessageEntity lastRow = pending.get(pending.size() - 1);
            final long nextBeforeDate = lastRow.date;
            final String nextBeforeRecordId = lastRow.recordId;
            final java.util.concurrent.atomic.AtomicInteger remaining =
                    new java.util.concurrent.atomic.AtomicInteger(pending.size());
            MessagesStorage storage = MessagesStorage.getInstance(account);

            for (ArchivedMessageEntity row : pending) {
                if (row == null || TextUtils.isEmpty(row.chatId) || row.messageId == 0) {
                    finishMediaRecoveryBatchItem(account, nextBeforeDate, nextBeforeRecordId, remaining);
                    continue;
                }
                final long dialogId;
                try {
                    dialogId = Long.parseLong(row.chatId);
                } catch (NumberFormatException error) {
                    FileLog.e(error);
                    finishMediaRecoveryBatchItem(account, nextBeforeDate, nextBeforeRecordId, remaining);
                    continue;
                }
                if (dialogId == 0 ||
                        (row.messageId < 0 && !DialogObject.isEncryptedDialog(dialogId))) {
                    finishMediaRecoveryBatchItem(account, nextBeforeDate, nextBeforeRecordId, remaining);
                    continue;
                }
                if (!DialogObject.isEncryptedDialog(dialogId) && isInStandardArchive(account, dialogId)) {
                    removeChatFromArchive(dialogId);
                    finishMediaRecoveryBatchItem(account, nextBeforeDate, nextBeforeRecordId, remaining);
                    continue;
                }
                // Secret-chat dialog IDs are negative too, but they are not regular group IDs.
                if (!DialogObject.isEncryptedDialog(dialogId) && dialogId < 0 &&
                        !ChatObject.isInChat(
                                MessagesController.getInstance(account).getChat(-dialogId))) {
                    finishMediaRecoveryBatchItem(account, nextBeforeDate, nextBeforeRecordId, remaining);
                    continue;
                }

                try {
                    storage.getFolder42MessageForRecovery(dialogId, row.messageId, message ->
                            executor.execute(() -> {
                                try {
                                    if (message != null && message.id == row.messageId &&
                                            MessageObject.getMedia(message) != null &&
                                            !isUnavailableExpiredMedia(message)) {
                                        scheduleMediaArchive(account, dialogId, row.chatId,
                                                row.messageId, message, row.archiveType);
                                    } else if (message != null && isUnavailableExpiredMedia(message)) {
                                        TLRPC.MessageMedia expiredMedia = MessageObject.getMedia(message);
                                        String type = expiredMedia == null ? "Media" : expiredMedia.getClass().getSimpleName();
                                        dao.updateMessageMedia(row.chatId, row.messageId, row.archiveType,
                                                type + "|not_supported");
                                    }
                                } catch (Throwable error) {
                                    FileLog.e(error);
                                } finally {
                                    finishMediaRecoveryBatchItem(account, nextBeforeDate, nextBeforeRecordId, remaining);
                                }
                            }));
                } catch (Throwable error) {
                    FileLog.e(error);
                    finishMediaRecoveryBatchItem(account, nextBeforeDate, nextBeforeRecordId, remaining);
                }
            }
        } catch (Throwable error) {
            mediaRecoveryInProgress.remove(account);
            FileLog.e(error);
        }
    }

    private static void finishMediaRecoveryBatchItem(int account, long beforeDate, String beforeRecordId,
                                                       java.util.concurrent.atomic.AtomicInteger remaining) {
        if (remaining.decrementAndGet() == 0) {
            executor.execute(() -> loadPendingMediaArchivesBatch(account, beforeDate, beforeRecordId));
        }
    }

    public static int getRetentionDays(android.content.Context context) {
        return context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getInt(KEY_RETENTION_DAYS, 0);
    }

    public static void setRetentionDays(android.content.Context context, int days) {
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit().putInt(KEY_RETENTION_DAYS, Math.max(0, days)).apply();
    }

    public static void removeChatFromArchive(long dialogId) {
        if (dialogId == 0 || ApplicationLoader.applicationContext == null) return;
        final android.content.Context appContext = ApplicationLoader.applicationContext.getApplicationContext();
        final String chatId = String.valueOf(dialogId);
        executor.execute(() -> {
            try {
                // Let in-flight copy operations finish before deleting this chat's media directory.
                if (!awaitMediaTasks()) return;
                Folder42Database db = Folder42Database.getInstance(appContext);
                db.runInTransaction(() -> db.folder42Dao().removeChatAndMessages(chatId));
                deleteFolder42Directory(new File(appContext.getFilesDir(), "folder42_media/" + dialogId));
                BackupAgent.requestBackup();
                AndroidUtilities.runOnUIThread(() ->
                        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.reloadInterface));
            } catch (Throwable error) {
                FileLog.e(error);
            }
        });
    }

    private static long getDirectorySize(File file) {
        if (file == null || !file.exists()) return 0;
        if (file.isFile()) return file.length();
        File[] children = file.listFiles();
        if (children == null) return 0;
        long size = 0;
        for (File child : children) {
            long childSize = getDirectorySize(child);
            if (Long.MAX_VALUE - size < childSize) return Long.MAX_VALUE;
            size += childSize;
        }
        return size;
    }

    /** Size of media copies saved specifically for Folder 42. */
    public static long getArchivedMediaSizeBytes(android.content.Context context) {
        if (context == null) return 0;
        return getDirectorySize(new File(context.getApplicationContext().getFilesDir(), "folder42_media"));
    }

    /** Includes the Room database and SQLite sidecar files. */
    public static long getDatabaseStorageSizeBytes(android.content.Context context) {
        if (context == null) return 0;
        File database = context.getApplicationContext().getDatabasePath("potuzhnogram_folder_42.db");
        long size = 0;
        String[] suffixes = new String[]{"", "-wal", "-shm", "-journal"};
        for (String suffix : suffixes) {
            File file = suffix.isEmpty() ? database : new File(database.getAbsolutePath() + suffix);
            if (file.isFile()) size += file.length();
        }
        return size;
    }

    /**
     * Runs a backup/restore operation after all queued archive writes and media copies
     * have settled. This shares the archive's serial executor to avoid snapshotting
     * half-written message rows or media files.
     */
    public static void runBackupOperation(Utilities.Callback<Boolean> operation) {
        if (operation == null) return;
        executor.execute(() -> {
            boolean ready = awaitMediaTasks();
            try {
                operation.run(ready);
            } catch (Throwable error) {
                FileLog.e(error);
            }
        });
    }

    private static boolean awaitMediaTasks() {
        synchronized (mediaTaskLock) {
            while (activeMediaTasks > 0) {
                try {
                    mediaTaskLock.wait();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Removes abandoned temporary media files left by a process death or interrupted
     * copy. The archive queue waits until active media writers have settled first,
     * and a one-day age threshold protects any recent/in-progress work.
     */
    public static void cleanupStaleTemporaryMediaFiles(android.content.Context context) {
        if (context == null) return;
        final android.content.Context appContext = context.getApplicationContext();
        executor.execute(() -> {
            try {
                if (!awaitMediaTasks()) return;
                long cutoff = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(24);
                cleanupStaleTemporaryMediaFiles(
                        new File(appContext.getFilesDir(), "folder42_media"), cutoff);
            } catch (Throwable error) {
                FileLog.e(error);
            }
        });
    }

    private static void cleanupStaleTemporaryMediaFiles(File directory, long cutoff) {
        if (directory == null || !directory.isDirectory()) return;
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                cleanupStaleTemporaryMediaFiles(child, cutoff);
                File[] remaining = child.listFiles();
                if (remaining != null && remaining.length == 0) {
                    //noinspection ResultOfMethodCallIgnored
                    child.delete();
                }
            } else if (child.isFile()) {
                String name = child.getName();
                boolean temporary = name.endsWith(".tmp") ||
                        name.endsWith(".decrypt.tmp") ||
                        name.endsWith(".restore_tmp");
                if (temporary && child.lastModified() > 0 &&
                        child.lastModified() <= cutoff && !child.delete()) {
                    FileLog.w("Folder 42: could not remove stale temporary file " + child.getName());
                }
            }
        }
    }

    /** Deletes only Folder 42's saved attachment copies; text and edit/delete history remain. */
    public static void clearArchivedMedia(android.content.Context context, Utilities.Callback<Long> onDone) {
        if (context == null) {
            if (onDone != null) AndroidUtilities.runOnUIThread(() -> onDone.run(-1L));
            return;
        }
        final android.content.Context appContext = context.getApplicationContext();
        executor.execute(() -> {
            long freed = -1L;
            try {
                // No new media task can be queued here: all archive writes share this executor.
                if (!awaitMediaTasks()) {
                    FileLog.e("Folder 42 media cleanup was interrupted before it could start");
                } else {
                    long before = getArchivedMediaSizeBytes(appContext);
                    Folder42Database db = Folder42Database.getInstance(appContext);
                    db.runInTransaction(() -> db.folder42Dao().clearAllMediaReferences());
                    deleteFolder42Directory(new File(appContext.getFilesDir(), "folder42_media"));
                    BackupAgent.requestBackup();
                    freed = Math.max(0, before - getArchivedMediaSizeBytes(appContext));
                    AndroidUtilities.runOnUIThread(() ->
                            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.reloadInterface));
                }
            } catch (Throwable error) {
                FileLog.e(error);
            }
            final long result = freed;
            if (onDone != null) AndroidUtilities.runOnUIThread(() -> onDone.run(result));
        });
    }

    private static void deleteFolder42Directory(File directory) {
        if (directory == null || !directory.exists()) return;
        if (directory.isDirectory()) {
            File[] children = directory.listFiles();
            if (children != null) {
                for (File child : children) deleteFolder42Directory(child);
            }
        }
        directory.delete();
    }

    /** Folder 42 must not retain conversations that the user moved to Telegram's standard Archive. */
    private static boolean isInStandardArchive(int account, long dialogId) {
        if (dialogId == 0) return false;
        TLRPC.Dialog dialog = MessagesController.getInstance(account).getDialog(dialogId);
        return dialog != null && dialog.folder_id == 1;
    }

    private static boolean isOwnMessage(TLRPC.Message message, long ownUserId) {
        return message != null && (message.out ||
                (message.from_id != null && message.from_id.user_id == ownUserId));
    }

    public static void cleanupExpiredMessages(android.content.Context context) {
        if (context == null) return;
        executor.execute(() -> {
            try {
                Folder42Database db = Folder42Database.getInstance(context.getApplicationContext());
                cleanupExpiredMessagesNow(db);
            } catch (Throwable error) {
                FileLog.e(error);
            }
        });
    }

    private static void cleanupExpiredMessagesNow(Folder42Database db) {
        // Folder 42 is shared by the app installation, so clean automatic self-authored
        // event rows for every configured account rather than only the selected one.
        ArrayList<Long> ownUserIds = new ArrayList<>();
        ArrayList<String> staleMedia = new ArrayList<>();
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            long ownUserId = UserConfig.getInstance(account).clientUserId;
            if (ownUserId <= 0 || ownUserIds.contains(ownUserId)) {
                continue;
            }
            ownUserIds.add(ownUserId);
            List<String> ownMedia = db.folder42Dao().getMediaMetadataFromSender(ownUserId);
            if (ownMedia != null) staleMedia.addAll(ownMedia);
        }
        int days = ApplicationLoader.applicationContext.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getInt(KEY_RETENTION_DAYS, 0);
        long cutoff = days > 0 ? System.currentTimeMillis() / 1000L - days * 86400L : 0;
        if (days > 0) {
            List<String> expiredMedia = db.folder42Dao().getMediaMetadataBefore(cutoff);
            if (expiredMedia != null) staleMedia.addAll(expiredMedia);
        }
        db.runInTransaction(() -> {
            for (Long ownUserId : ownUserIds) {
                db.folder42Dao().removeEditsFromSender(ownUserId);
                db.folder42Dao().removeMessagesFromSender(ownUserId);
            }
            if (days > 0) {
                db.folder42Dao().deleteEditsBefore(cutoff);
                db.folder42Dao().deleteMessagesBefore(cutoff);
            }
        });
        for (String metadata : staleMedia) {
            deleteMediaIfUnused(db, metadata);
        }
    }


    public static void saveMessage(int account, long dialogId, String chatTitle, int chatType,
                                   long messageId, long senderId, String text, long date, TLRPC.Message sourceMessage) {
        if (dialogId == 0 || messageId == 0 ||
                sourceMessage == null || sourceMessage.id != messageId || ApplicationLoader.applicationContext == null) {
            return;
        }
        final long ownUserId = UserConfig.getInstance(account).clientUserId;
        // Automatic Folder 42 baselines deliberately exclude messages sent by the current user.
        if (senderId == ownUserId || isOwnMessage(sourceMessage, ownUserId)) {
            return;
        }
        final String chatId = String.valueOf(dialogId);
        final String safeTitle = TextUtils.isEmpty(chatTitle)
                ? LocaleController.formatString(R.string.Folder42ConversationFallbackTitle, chatId)
                : chatTitle;
        final String safeText = text == null ? "" : text;
        final TLRPC.MessageMedia messageMedia = MessageObject.getMedia(sourceMessage);
        final String mediaType = messageMedia == null ? null : messageMedia.getClass().getSimpleName();
        final String initialMediaMetadata = mediaType == null ? null : mediaType + "|not_downloaded";
        executor.execute(() -> {
            try {
                // Enforce dialog membership at the archive boundary as well as at callers.
                // Search results and public previews can be cached in messages_v2, but they
                // are not chats the user joined/opened and must never create Folder 42 rows.
                if (!DialogObject.isEncryptedDialog(dialogId) &&
                        !MessagesStorage.getInstance(account).isFolder42DialogTracked(dialogId)) {
                    return;
                }
                if (isInStandardArchive(account, dialogId)) return;
                Folder42Database db = Folder42Database.getInstance(ApplicationLoader.applicationContext);
                cleanupExpiredMessagesNow(db);
                final boolean[] changed = {false};
                final boolean[] mediaWasCleared = {false};
                db.runInTransaction(() -> {
                    long now = System.currentTimeMillis();
                    db.folder42Dao().insertChat(new ArchivedChatEntity(
                            chatId, safeTitle, chatType, now, now, false));
                    ArchivedMessageEntity previous = db.folder42Dao().getMessage(chatId, messageId);
                    mediaWasCleared[0] = previous != null && isArchivedMediaCleared(previous.mediaMetadata);
                    if (previous == null) {
                        db.folder42Dao().insertMessage(new ArchivedMessageEntity(
                                chatId + ":" + messageId, chatId, messageId, senderId, safeText,
                                date, 0, null, initialMediaMetadata));
                    } else if (previous.archiveType == 0 && previous.deletedAt == null &&
                            !TextUtils.equals(previous.text, safeText)) {
                        long eventTime = System.currentTimeMillis();
                        String eventId = chatId + ":" + messageId + ":edit:" + eventTime + ":" + safeText.hashCode();
                        db.folder42Dao().insertEdit(new MessageEditEntity(
                                eventId, previous.recordId, previous.text, safeText, eventTime));
                        db.folder42Dao().updateMessageText(chatId, messageId, safeText, eventTime);
                        db.folder42Dao().activateChat(chatId, safeTitle, chatType, eventTime);
                        changed[0] = true;
                    }
                });
                if (mediaType != null && !mediaWasCleared[0] &&
                        !isUnavailableExpiredMedia(sourceMessage)) {
                    scheduleAutomaticMediaArchive(account, dialogId, chatId, messageId, sourceMessage);
                }
                BackupAgent.requestBackup();
                if (changed[0]) {
                    Folder42Notifications.notifyMessageChanged(ApplicationLoader.applicationContext,
                            safeTitle, false, dialogId, (int) messageId);
                }
            } catch (Throwable error) {
                FileLog.e(error);
            }
        });
    }

    /**
     * Captures ordinary-cloud-chat TTL media before Telegram clears it after viewing.
     * This is deliberately separate from saveMessage(): TTL captures include the
     * current user's own expiring media, while automatic edit/delete baselines do not.
     *
     * Completion is called only after media-copy tasks have finished, so the caller
     * can then safely let Telegram perform its normal local media cleanup.
     */
    public static void saveExpiringMessagesBeforeBurn(int account,
                                                       ArrayList<TLRPC.Message> sourceMessages,
                                                       Runnable completion) {
        if (sourceMessages == null || sourceMessages.isEmpty() ||
                ApplicationLoader.applicationContext == null) {
            if (completion != null) completion.run();
            return;
        }
        final ArrayList<TLRPC.Message> messages = new ArrayList<>(sourceMessages);
        executor.execute(() -> {
            boolean allowCompletion = true;
            ArrayList<CompletableFuture<String>> mediaTasks = new ArrayList<>();
            ArrayList<Boolean> mediaCopyRequired = new ArrayList<>();
            ArrayList<ExpiringMessageInfo> savedMessages = new ArrayList<>();
            try {
                Folder42Database db = Folder42Database.getInstance(ApplicationLoader.applicationContext);
                long ownUserId = UserConfig.getInstance(account).clientUserId;
                for (TLRPC.Message message : messages) {
                    if (message == null || message.id == 0) continue;
                    long dialogId = MessageObject.getDialogId(message);
                    if (dialogId == 0) continue;
                    final boolean secretDialog = DialogObject.isEncryptedDialog(dialogId);
                    TLRPC.MessageMedia media = MessageObject.getMedia(message);
                    if (message.ttl <= 0 && (media == null || media.ttl_seconds <= 0)) continue;
                    // TTL events use a direct database path, so enforce the same
                    // joined-dialog boundary as ordinary automatic baselines.
                    // Secret chats remain eligible for locally received/decrypted content.
                    if (!secretDialog &&
                            !MessagesStorage.getInstance(account).isFolder42DialogTracked(dialogId)) {
                        continue;
                    }
                    if (!secretDialog && isInStandardArchive(account, dialogId)) continue;

                    String chatId = String.valueOf(dialogId);
                    String title = "";
                    int chatType = 0;
                    TLRPC.EncryptedChat encryptedChat = null;
                    if (secretDialog) {
                        encryptedChat = MessagesController.getInstance(account).getEncryptedChat(
                                DialogObject.getEncryptedChatId(dialogId));
                        if (encryptedChat == null) continue;
                        TLRPC.User user = MessagesController.getInstance(account).getUser(encryptedChat.user_id);
                        if (user != null) title = UserObject.getUserName(user);
                        chatType = 3;
                    } else if (dialogId > 0) {
                        TLRPC.User user = MessagesController.getInstance(account).getUser(dialogId);
                        if (user != null) title = UserObject.getUserName(user);
                    } else {
                        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
                        if (chat != null) {
                            title = chat.title;
                            chatType = chat.broadcast ? 2 : 1;
                        }
                    }
                    if (TextUtils.isEmpty(title)) {
                        title = LocaleController.formatString(R.string.Folder42ConversationFallbackTitle, chatId);
                    }

                    long senderId = message.out || isOwnMessage(message, ownUserId)
                            ? ownUserId
                            : (message.from_id != null
                            ? DialogObject.getPeerDialogId(message.from_id)
                            : (secretDialog ? encryptedChat.user_id : (dialogId > 0 ? dialogId : 0)));
                    String body = message.message == null ? "" : message.message;
                    String mediaType = media == null ? null : media.getClass().getSimpleName();
                    // Keep a timed-message marker even when the expiring message has
                    // text only, so Folder 42 can distinguish it from a normal deletion.
                    String initialMediaMetadata = mediaType == null
                            ? "TTL:Text"
                            : "TTL:" + mediaType + "|not_downloaded";
                    if (TextUtils.isEmpty(body) && mediaType != null) {
                        body = LocaleController.getString("Folder42AttachmentPrefix", R.string.Folder42AttachmentPrefix) + mediaType;
                    }
                    if (TextUtils.isEmpty(body)) {
                        body = LocaleController.getString("Folder42MessageWithoutText", R.string.Folder42MessageWithoutText);
                    }

                    final String savedTitle = title;
                    final int savedType = chatType;
                    final long savedDialogId = dialogId;
                    final long savedMessageId = message.id;
                    final long savedSenderId = senderId;
                    final String savedBody = body;
                    final String savedMediaMetadata = initialMediaMetadata;
                    final int savedMessageDate = message.date;
                    final boolean[] mediaWasCleared = {false};
                    db.runInTransaction(() -> {
                        long now = System.currentTimeMillis();
                        db.folder42Dao().insertOrUpdateChat(new ArchivedChatEntity(
                                chatId, savedTitle, savedType, now, now, true));
                        ArchivedMessageEntity previous = db.folder42Dao().getMessage(chatId, savedMessageId);
                        boolean mediaAlreadySaved = previous != null &&
                                isArchivedMediaSaved(previous.mediaMetadata, message);
                        mediaWasCleared[0] = previous != null && isArchivedMediaCleared(previous.mediaMetadata);
                        if (previous == null) {
                            db.folder42Dao().insertMessage(new ArchivedMessageEntity(
                                    chatId + ":" + savedMessageId, chatId, savedMessageId, savedSenderId, savedBody,
                                    savedMessageDate, 0, null, savedMediaMetadata));
                        }
                        if (media != null && !mediaAlreadySaved && !mediaWasCleared[0]) {
                            // Secret-chat media is copied only when Telegram already has a local,
                            // decrypted source. A missing secret attachment must never delay Telegram's
                            // normal expiry cleanup; cloud TTL media keeps the existing completion guard.
                            mediaTasks.add(scheduleMediaArchive(account, dialogId, chatId, savedMessageId, message, 0));
                            mediaCopyRequired.add(!secretDialog);
                        }
                    });
                    savedMessages.add(new ExpiringMessageInfo(
                            chatId, savedTitle, savedType, savedDialogId, message.id));
                }

                if (!mediaTasks.isEmpty()) {
                    // Wait for all copy attempts, but let secret-chat expiry continue
                    // when no local decrypted source was available. Cloud TTL copies
                    // still block Telegram cleanup until a complete archive exists.
                    CompletableFuture.allOf(mediaTasks.toArray(new CompletableFuture<?>[0]))
                            .handle((ignored, error) -> null).join();
                    for (int i = 0; i < mediaTasks.size(); i++) {
                        String result = null;
                        try {
                            result = mediaTasks.get(i).getNow(null);
                        } catch (Throwable error) {
                            FileLog.e(error);
                        }
                        if (mediaCopyRequired.get(i) && !isArchivedMediaSaved(result)) {
                            allowCompletion = false;
                        }
                    }
                }
                if (!allowCompletion) {
                    // Do not start Telegram's expiry timer or cleanup while the original
                    // media is still missing from Folder 42. A later open can retry the copy.
                    FileLog.e(new IllegalStateException("Folder 42 timed media copy is incomplete; expiry action deferred"));
                    return;
                }

                for (ExpiringMessageInfo item : savedMessages) {
                    long eventTime = System.currentTimeMillis();
                    int updated = db.folder42Dao().markTimedMessageExpired(
                            item.chatId, item.messageId, eventTime);
                    if (updated > 0) {
                        db.folder42Dao().activateChat(
                                item.chatId, item.chatTitle, item.chatType, eventTime);
                        Folder42Notifications.notifyMessageChanged(
                                ApplicationLoader.applicationContext,
                                item.chatTitle, true, item.dialogId, (int) item.messageId);
                    }
                }
                if (!savedMessages.isEmpty()) {
                    BackupAgent.requestBackup();
                    // Refresh Folder 42 only after deleted_at and media_metadata have
                    // both been committed, so the adapter cannot query too early.
                    AndroidUtilities.runOnUIThread(() ->
                            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.reloadInterface));
                }
            } catch (Throwable error) {
                FileLog.e(error);
                allowCompletion = false;
            } finally {
                if (completion != null && allowCompletion) {
                    try {
                        completion.run();
                    } catch (Throwable error) {
                        FileLog.e(error);
                    }
                }
            }
        });
    }

    private static final class ExpiringMessageInfo {
        final String chatId;
        final String chatTitle;
        final int chatType;
        final long dialogId;
        final long messageId;

        ExpiringMessageInfo(String chatId, String chatTitle, int chatType,
                            long dialogId, long messageId) {
            this.chatId = chatId;
            this.chatTitle = chatTitle;
            this.chatType = chatType;
            this.dialogId = dialogId;
            this.messageId = messageId;
        }
    }

    /**
     * Schedule full-copy attachment work in small batches. At most one batch is
     * outstanding for a conversation, so large histories do not enqueue thousands
     * of closures/futures at once. The serial archive executor remains free between
     * batches to process edits, deletes, and recovery events.
     */
    private static final int FULL_COPY_MEDIA_BATCH_SIZE = 16;

    private static CompletableFuture<Void> scheduleFullConversationMedia(
            int account, long dialogId, String chatId, List<TLRPC.Message> messages, int archiveType) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        // Reserve one task for the entire multi-batch operation. This prevents clear/delete/backup
        // operations from mistaking the short gap between batches for a fully idle archive.
        synchronized (mediaTaskLock) {
            activeMediaTasks++;
        }
        result.whenComplete((ignored, error) -> {
            synchronized (mediaTaskLock) {
                activeMediaTasks--;
                mediaTaskLock.notifyAll();
            }
        });
        try {
            scheduleFullConversationMediaBatch(
                    account, dialogId, chatId, messages, archiveType, 0, result, new AtomicBoolean());
        } catch (Throwable error) {
            FileLog.e(error);
            result.completeExceptionally(error);
        }
        return result;
    }

    private static void scheduleFullConversationMediaBatch(
            int account, long dialogId, String chatId, List<TLRPC.Message> messages, int archiveType,
            int startIndex, CompletableFuture<Void> result, AtomicBoolean mediaSaveFailed) {
        ArrayList<CompletableFuture<String>> batch = new ArrayList<>(FULL_COPY_MEDIA_BATCH_SIZE);
        int nextIndex = startIndex;
        while (nextIndex < messages.size() && batch.size() < FULL_COPY_MEDIA_BATCH_SIZE) {
            TLRPC.Message message = messages.get(nextIndex++);
            if (message != null && message.id != 0 &&
                    MessageObject.getMedia(message) != null && !isUnavailableExpiredMedia(message)) {
                batch.add(scheduleMediaArchive(
                        account, dialogId, chatId, message.id, message, archiveType));
            }
        }
        if (batch.isEmpty()) {
            if (mediaSaveFailed.get()) {
                result.completeExceptionally(new IllegalStateException(
                        "Folder 42 full-copy media was not completely saved"));
            } else {
                result.complete(null);
            }
            return;
        }

        int resumeAt = nextIndex;
        CompletableFuture<?>[] pending = batch.toArray(new CompletableFuture<?>[0]);
        CompletableFuture.allOf(pending).whenCompleteAsync((ignored, error) -> {
            if (error != null) {
                mediaSaveFailed.set(true);
                FileLog.e(error);
            }
            boolean secretDialog = DialogObject.isEncryptedDialog(dialogId);
            for (CompletableFuture<String> mediaTask : batch) {
                String metadata;
                try {
                    metadata = mediaTask.getNow(null);
                } catch (Throwable mediaError) {
                    mediaSaveFailed.set(true);
                    FileLog.e(mediaError);
                    continue;
                }
                if (TextUtils.isEmpty(metadata)) {
                    mediaSaveFailed.set(true);
                    continue;
                }
                String[] parts = metadata.split("\\|", 3);
                String status = parts.length > 1 ? parts[1] : "";
                if ("not_saved".equals(status) ||
                        (!secretDialog && "not_downloaded".equals(status))) {
                    // Do not clear an ordinary cloud chat while a media item that
                    // could still be copied remains unavailable. Secret-chat media
                    // stays local-only; an already-expired unavailable item is not fetched.
                    mediaSaveFailed.set(true);
                }
            }
            try {
                scheduleFullConversationMediaBatch(
                        account, dialogId, chatId, messages, archiveType, resumeAt, result, mediaSaveFailed);
            } catch (Throwable batchError) {
                FileLog.e(batchError);
                result.completeExceptionally(batchError);
            }
        }, mediaExecutor);
    }

    /**
     * Save a complete local or fetched conversation as a separate Folder 42 copy.
     * Incomplete history loads are merged without deleting an earlier full copy.
     * Media is copied in bounded batches and remains eligible for restart recovery.
     */
    public static void saveFullConversation(int account, long dialogId, String chatTitle, int chatType,
                                            ArrayList<TLRPC.Message> messages, boolean completeHistory,
                                            Runnable completion) {
        saveFullConversationInternal(account, dialogId, chatTitle, chatType,
                messages, completeHistory, completion, null);
    }

    /**
     * Result-bearing variant used before destructive operations. A caller may
     * delete the source history only after the local archive transaction and
     * queued media-copy pass have completed successfully.
     */
    public static void saveFullConversationWithResult(int account, long dialogId, String chatTitle,
                                                       int chatType, ArrayList<TLRPC.Message> messages,
                                                       boolean completeHistory, Consumer<Boolean> completion) {
        saveFullConversationInternal(account, dialogId, chatTitle, chatType,
                messages, completeHistory, null, completion);
    }

    private static void saveFullConversationInternal(int account, long dialogId, String chatTitle,
                                                      int chatType, ArrayList<TLRPC.Message> messages,
                                                      boolean completeHistory, Runnable completion,
                                                      Consumer<Boolean> resultCompletion) {
        if (dialogId == 0 || messages == null || ApplicationLoader.applicationContext == null) {
            if (completion != null) AndroidUtilities.runOnUIThread(completion);
            if (resultCompletion != null) AndroidUtilities.runOnUIThread(() -> resultCompletion.accept(false));
            return;
        }
        final String chatId = String.valueOf(dialogId);
        final String safeTitle = TextUtils.isEmpty(chatTitle)
                ? LocaleController.formatString(R.string.Folder42ConversationFallbackTitle, chatId)
                : chatTitle;
        final long ownUserId = UserConfig.getInstance(account).clientUserId;
        executor.execute(() -> {
            boolean saved = false;
            List<ArchivedMessageEntity> previousFull = java.util.Collections.emptyList();
            CompletableFuture<Void> mediaSave = null;
            try {
                if (!DialogObject.isEncryptedDialog(dialogId) && isInStandardArchive(account, dialogId)) {
                    Context context = ApplicationLoader.applicationContext;
                    if (context != null) {
                        AndroidUtilities.runOnUIThread(() ->
                                android.widget.Toast.makeText(context,
                                        LocaleController.getString("Folder42ArchivedChannelExcluded",
                                                R.string.Folder42ArchivedChannelExcluded),
                                        android.widget.Toast.LENGTH_LONG).show());
                    }
                    return;
                }
                Folder42Database db = Folder42Database.getInstance(
                        ApplicationLoader.applicationContext.getApplicationContext());
                if (completeHistory) {
                    previousFull = db.folder42Dao().getFullMessages(chatId);
                }
                cleanupExpiredMessagesNow(db);
                db.runInTransaction(() -> {
                    long now = System.currentTimeMillis();
                    db.folder42Dao().insertOrUpdateChat(new ArchivedChatEntity(
                            chatId, safeTitle, chatType, now, now, true));
                    if (completeHistory) {
                        db.folder42Dao().clearFullMessages(chatId);
                    }
                    for (TLRPC.Message message : messages) {
                        if (message == null || message.id == 0) continue;
                        long senderId;
                        if (message.out || isOwnMessage(message, ownUserId)) {
                            senderId = ownUserId;
                        } else if (message.from_id != null) {
                            senderId = DialogObject.getPeerDialogId(message.from_id);
                        } else if (dialogId > 0) {
                            senderId = dialogId;
                        } else {
                            senderId = 0;
                        }
                        String body = message.message == null ? "" : message.message;
                        TLRPC.MessageMedia sourceMedia = MessageObject.getMedia(message);
                        String mediaMetadata = sourceMedia == null
                                ? null : sourceMedia.getClass().getSimpleName() + "|not_downloaded";
                        if (TextUtils.isEmpty(body) && mediaMetadata != null) {
                            int separator = mediaMetadata.indexOf('|');
                            String mediaType = separator >= 0
                                    ? mediaMetadata.substring(0, separator) : mediaMetadata;
                            body = LocaleController.getString("Folder42AttachmentPrefix",
                                    R.string.Folder42AttachmentPrefix) + mediaType;
                        }
                        if (TextUtils.isEmpty(body)) {
                            body = LocaleController.getString("Folder42MessageWithoutText",
                                    R.string.Folder42MessageWithoutText);
                        }
                        db.folder42Dao().insertMessage(new ArchivedMessageEntity(
                                "full:" + chatId + ":" + message.id, chatId, message.id, senderId,
                                body, message.date, 0, null, mediaMetadata, 1));
                    }
                });
                mediaSave = scheduleFullConversationMedia(account, dialogId, chatId, messages, 1);
                BackupAgent.requestBackup();
                saved = true;
            } catch (Throwable error) {
                FileLog.e(error);
                if (resultCompletion == null) {
                    Context context = ApplicationLoader.applicationContext;
                    if (context != null) {
                        AndroidUtilities.runOnUIThread(() ->
                                android.widget.Toast.makeText(context,
                                        LocaleController.getString("Folder42SaveFailed",
                                                R.string.Folder42SaveFailed),
                                        android.widget.Toast.LENGTH_LONG).show());
                    }
                }
            } finally {
                final boolean databaseSaveSucceeded = saved;
                final List<ArchivedMessageEntity> oldRows = previousFull;
                final CompletableFuture<Void> pendingMediaSave = mediaSave;
                Consumer<Boolean> finalizeSave = mediaSucceeded -> {
                    try {
                        if (databaseSaveSucceeded && mediaSucceeded && completeHistory &&
                                ApplicationLoader.applicationContext != null) {
                            Folder42Database finalDb = Folder42Database.getInstance(
                                    ApplicationLoader.applicationContext.getApplicationContext());
                            for (ArchivedMessageEntity oldMessage : oldRows) {
                                // Clean up only after the replacement media tasks finish:
                                // a retry may still reuse an existing archived file.
                                deleteMediaIfUnused(finalDb, oldMessage.mediaMetadata);
                            }
                        }
                    } catch (Throwable error) {
                        FileLog.e(error);
                    } finally {
                        if (completion != null) {
                            AndroidUtilities.runOnUIThread(completion);
                        }
                        if (resultCompletion != null) {
                            final boolean result = databaseSaveSucceeded && mediaSucceeded;
                            AndroidUtilities.runOnUIThread(() -> resultCompletion.accept(result));
                        }
                    }
                };
                if (pendingMediaSave == null) {
                    finalizeSave.accept(databaseSaveSucceeded);
                } else {
                    pendingMediaSave.whenComplete((ignored, mediaError) -> {
                        final boolean mediaSucceeded = mediaError == null;
                        try {
                            executor.execute(() -> finalizeSave.accept(mediaSucceeded));
                        } catch (RuntimeException scheduleError) {
                            FileLog.e(scheduleError);
                            finalizeSave.accept(false);
                        }
                    });
                }
            }
        });
    }

    /**
     * Telegram may replace expired TTL media with empty photo/document objects.
     * Do not let a later placeholder update overwrite metadata for a copy that
     * Folder 42 successfully saved while the media bytes were still available.
     */
    private static boolean isUnavailableExpiredMedia(TLRPC.Message message) {
        if (message == null) return false;
        TLRPC.MessageMedia media = MessageObject.getMedia(message);
        // Expiry can be stored on Message.ttl instead of MessageMedia.ttl_seconds.
        if (media == null || (media.ttl_seconds == 0 && message.ttl <= 0)) return false;
        if (media.document != null) {
            return media.document instanceof TLRPC.TL_documentEmpty;
        }
        return media.photo == null || media.photo instanceof TLRPC.TL_photoEmpty ||
                media.photo.sizes == null || media.photo.sizes.isEmpty();
    }

    private static boolean isCompleteLocalMediaFile(File file, long expectedSize) {
        return file != null && file.isFile() && file.length() > 0 &&
                (expectedSize <= 0 || file.length() >= expectedSize);
    }

    private static boolean isArchivedMediaSaved(String metadata, TLRPC.Message message) {
        if (!isArchivedMediaSaved(metadata)) return false;
        String[] parts = metadata.split("\\|", 3);
        File archivedFile = new File(parts[1]);
        TLRPC.MessageMedia media = MessageObject.getMedia(message);
        long expectedSize = 0;
        TLRPC.Document document = media != null ? media.document : null;
        if (document != null) {
            expectedSize = document.size;
        } else if (media != null && media.photo != null && media.photo.sizes != null &&
                !media.photo.sizes.isEmpty()) {
            TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(
                    media.photo.sizes, AndroidUtilities.getPhotoSize(true), false, null, true);
            if (size != null) expectedSize = size.size;
        }
        if (!isCompleteLocalMediaFile(archivedFile, expectedSize)) return false;

        boolean needsVisualPreview = media != null &&
                (media.photo != null || MessageObject.isVideoMessage(message) ||
                        MessageObject.isRoundVideoMessage(message));
        if (needsVisualPreview) {
            String previewPath = parts.length >= 3 ? parts[2] : null;
            if (TextUtils.isEmpty(previewPath) || (!new File(previewPath).isFile() || new File(previewPath).length() <= 0)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isArchivedMediaCleared(String metadata) {
        if (TextUtils.isEmpty(metadata)) return false;
        String[] parts = metadata.split("\\|", 3);
        return parts.length >= 2 && "cleared".equals(parts[1]);
    }

    private static boolean isArchivedMediaSaved(String metadata) {
        if (TextUtils.isEmpty(metadata)) return false;
        String[] parts = metadata.split("\\|", 3);
        if (parts.length < 2) return false;
        String path = parts[1];
        if (TextUtils.isEmpty(path) || "not_downloaded".equals(path) ||
                "not_saved".equals(path) || "not_supported".equals(path) || "cleared".equals(path)) {
            return false;
        }
        File file = new File(path);
        return file.isFile() && file.length() > 0;
    }

    private static String mediaTaskKey(String chatId, long messageId, int archiveType) {
        return chatId + ":" + messageId + ":" + archiveType;
    }

    private static CompletableFuture<String> scheduleAutomaticMediaArchive(int account, long dialogId, String chatId,
                                                                            long messageId, TLRPC.Message message) {
        return scheduleMediaArchive(account, dialogId, chatId, messageId, message, 0);
    }

    private static CompletableFuture<String> scheduleMediaArchive(int account, long dialogId, String chatId,
                                                                   long messageId, TLRPC.Message message, int archiveType) {
        String key = mediaTaskKey(chatId, messageId, archiveType);
        CompletableFuture<String> created = new CompletableFuture<>();
        synchronized (mediaTaskLock) {
            CompletableFuture<String> pending = pendingMedia.putIfAbsent(key, created);
            if (pending != null) return pending;
            activeMediaTasks++;
        }
        try {
            mediaExecutor.execute(() -> {
            String metadata = null;
            try {
                metadata = archiveMessageMedia(account, dialogId, message, archiveType);
                Folder42Database db = Folder42Database.getInstance(ApplicationLoader.applicationContext);
                int updated = db.folder42Dao().updateMessageMedia(chatId, messageId, archiveType, metadata);
                if (updated > 0) {
                    BackupAgent.requestBackup();
                    AndroidUtilities.runOnUIThread(() ->
                            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.reloadInterface));
                } else {
                    // A retry can resolve to the same deterministic destination path
                    // as an already-saved copy. If the database still references that
                    // path, deleting it here would destroy the valid archived file.
                    if (metadata == null || db.folder42Dao().countMessagesUsingMedia(metadata) == 0) {
                        deleteArchivedMediaFile(metadata);
                    }
                }
            } catch (Throwable error) {
                FileLog.e(error);
                } finally {
                    created.complete(metadata);
                    pendingMedia.remove(key, created);
                    synchronized (mediaTaskLock) {
                        activeMediaTasks--;
                        mediaTaskLock.notifyAll();
                    }
                }
            });
        } catch (RuntimeException error) {
            pendingMedia.remove(key, created);
            created.completeExceptionally(error);
            synchronized (mediaTaskLock) {
                activeMediaTasks--;
                mediaTaskLock.notifyAll();
            }
            FileLog.e(error);
        }
        return created;
    }

    private static void deleteArchivedMediaFile(String metadata) {
        if (metadata == null) return;
        String[] parts = metadata.split("\\|", 3);
        for (int i = 1; i < parts.length; i++) {
            String path = parts[i];
            if (TextUtils.isEmpty(path) || "not_downloaded".equals(path) ||
                    "not_saved".equals(path) || "not_supported".equals(path) || "cleared".equals(path)) {
                continue;
            }
            File file = new File(path);
            if (file.isFile()) file.delete();
        }
    }

    private static void deleteMediaIfUnused(Folder42Database db, String metadata) {
        if (metadata == null || !metadata.contains("|")) return;
        if (db.folder42Dao().countMessagesUsingMedia(metadata) == 0) {
            deleteArchivedMediaFile(metadata);
        }
    }

    public static void deleteArchivedMediaIfUnused(String metadata) {
        if (metadata == null || ApplicationLoader.applicationContext == null) return;
        executor.execute(() -> {
            try {
                Folder42Database db = Folder42Database.getInstance(ApplicationLoader.applicationContext);
                deleteMediaIfUnused(db, metadata);
            } catch (Throwable error) {
                FileLog.e(error);
            }
        });
    }

    private static void awaitPendingMedia(String chatId, long messageId) {
        CompletableFuture<String> future = pendingMedia.get(mediaTaskKey(chatId, messageId, 0));
        if (future == null) return;
        try {
            // Media downloads may wait up to 90 seconds for Telegram's FileLoader.
            // Wait slightly longer before committing the delete event so the saved copy can finish.
            // This runs only on the archive executor, never on the UI or media worker.
            future.get(100, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static String archiveMessageMedia(int account, long dialogId, TLRPC.Message message, int archiveType) {
        TLRPC.MessageMedia media = MessageObject.getMedia(message);
        if (media == null) return null;
        String mediaType = media.getClass().getSimpleName();
        boolean timedMessage = message.ttl > 0 || media.ttl_seconds > 0;
        if (timedMessage) {
            mediaType = "TTL:" + mediaType;
        }
        // Match AyuGram's resolution order: outgoing media can still exist at
        // the message's attachPath before FileLoader has moved it into its cache.
        File source = null;
        if (!TextUtils.isEmpty(message.attachPath)) {
            File attachPath = new File(message.attachPath);
            if (attachPath.isFile() && attachPath.length() > 0) {
                source = attachPath;
            }
        }
        if (source == null) {
            source = FileLoader.getInstance(account).getPathToMessage(message, timedMessage, false);
        }

        int cacheType = timedMessage ? 1 : 0;
        boolean secretTimedMedia = DialogObject.isEncryptedDialog(dialogId) &&
                (media.ttl_seconds != 0 || message.ttl > 0);
        boolean canDownload = false;
        TLRPC.Document document = null;
        TLRPC.Photo photo = null;
        if (media instanceof TLRPC.TL_messageMediaDocument) {
            document = ((TLRPC.TL_messageMediaDocument) media).document;
            canDownload = document != null;
        } else if (media instanceof TLRPC.TL_messageMediaPhoto) {
            photo = ((TLRPC.TL_messageMediaPhoto) media).photo;
            canDownload = photo != null && photo.sizes != null && !photo.sizes.isEmpty();
        } else if (media instanceof TLRPC.TL_messageMediaWebPage) {
            TLRPC.WebPage page = ((TLRPC.TL_messageMediaWebPage) media).webpage;
            if (page != null) {
                if (page.document != null) {
                    document = page.document;
                    canDownload = true;
                } else if (page.photo != null && page.photo.sizes != null && !page.photo.sizes.isEmpty()) {
                    photo = page.photo;
                    canDownload = true;
                }
            }
        }

        long expectedFileSize = document != null ? document.size : 0;
        if (expectedFileSize <= 0 && photo != null && photo.sizes != null && !photo.sizes.isEmpty()) {
            TLRPC.PhotoSize expectedPhotoSize = FileLoader.getClosestPhotoSizeWithSize(
                    photo.sizes, AndroidUtilities.getPhotoSize(true), false, null, true);
            if (expectedPhotoSize != null && expectedPhotoSize.size > 0) {
                expectedFileSize = expectedPhotoSize.size;
            }
        }

        // Unsupported media types cannot become downloadable later. Mark them as
        // terminal so they do not occupy the pending-media retry queue on every launch.
        // Keep retryable document/photo failures as not_downloaded below.
        if (!canDownload && !isCompleteLocalMediaFile(source, expectedFileSize)) {
            return mediaType + "|not_supported";
        }

        File root = new File(ApplicationLoader.applicationContext.getFilesDir(), "folder42_media/" + dialogId);
        if (!root.exists() && !root.mkdirs()) {
            return mediaType + "|not_saved";
        }
        String scope = archiveType == 1 ? "full_" : "event_";
        String sourceName = source == null ? "" : source.getName();
        if (TextUtils.isEmpty(sourceName)) {
            sourceName = message.id + "_media";
        }
        File destination = new File(root, message.id + "_" + scope + sourceName);
        boolean sourceIsArchivedCopy = false;

        // AyuGram also checks its encrypted local cache. Telegram can keep a TTL
        // attachment in cache as <name>.enc with a matching .key file; copying that
        // byte stream directly would produce an unusable picture/video.
        if (!isCompleteLocalMediaFile(source, expectedFileSize) &&
                !TextUtils.isEmpty(sourceName) &&
                isCompleteLocalMediaFile(destination, expectedFileSize)) {
            source = destination;
            sourceIsArchivedCopy = true;
        }
        if (!isCompleteLocalMediaFile(source, expectedFileSize) &&
                !TextUtils.isEmpty(sourceName)) {
            File encryptedCache = new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE),
                    sourceName + ".enc");
            File keyFile = new File(FileLoader.getInternalCacheDir(),
                    encryptedCache.getName() + ".key");
            if (encryptedCache.isFile() && encryptedCache.length() > 0 &&
                    keyFile.isFile() && keyFile.length() > 0) {
                File temp = new File(root, destination.getName() + ".decrypt.tmp");
                try (EncryptedFileInputStream input = new EncryptedFileInputStream(encryptedCache, keyFile);
                     FileOutputStream output = new FileOutputStream(temp)) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        output.write(buffer, 0, read);
                    }
                    output.getFD().sync();
                    if (destination.exists() && !destination.delete()) {
                        temp.delete();
                    } else if (temp.renameTo(destination)) {
                        source = destination;
                        sourceIsArchivedCopy = true;
                    } else {
                        temp.delete();
                    }
                } catch (Exception error) {
                    FileLog.e(error);
                    if (temp.exists()) temp.delete();
                }
            }
        }

        // If the original cached file is not present yet, ask Telegram's FileLoader
        // to cache it before TTL cleanup. Secret-chat media is always local-only:
        // copy only an attachment Telegram has already received and decrypted.
        if (!isCompleteLocalMediaFile(source, expectedFileSize) &&
                canDownload && !DialogObject.isEncryptedDialog(dialogId)) {
            try {
                if (document != null) {
                    FileLoader.getInstance(account).loadFile(document, message, 1, cacheType);
                } else if (photo != null) {
                    TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(
                            photo.sizes, AndroidUtilities.getPhotoSize(true), false, null, true);
                    if (size != null) {
                        FileLoader.getInstance(account).loadFile(
                                ImageLocation.getForObject(size, photo), message, null, 1, cacheType);
                    }
                }
                long deadline = System.currentTimeMillis() + 90000;
                while (System.currentTimeMillis() < deadline) {
                    if (Thread.currentThread().isInterrupted()) break;
                    File candidate = FileLoader.getInstance(account).getPathToMessage(message, timedMessage, false);
                    if (isCompleteLocalMediaFile(candidate, expectedFileSize)) {
                        source = candidate;
                        sourceIsArchivedCopy = false;
                        break;
                    }
                    Thread.sleep(300);
                }
                if (!isCompleteLocalMediaFile(source, expectedFileSize) &&
                        !TextUtils.isEmpty(sourceName)) {
                    File encryptedCache = new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE),
                            sourceName + ".enc");
                    File keyFile = new File(FileLoader.getInternalCacheDir(),
                            encryptedCache.getName() + ".key");
                    if (encryptedCache.isFile() && encryptedCache.length() > 0 &&
                            keyFile.isFile() && keyFile.length() > 0) {
                        File temp = new File(root, destination.getName() + ".decrypt.tmp");
                        try (EncryptedFileInputStream input = new EncryptedFileInputStream(encryptedCache, keyFile);
                             FileOutputStream output = new FileOutputStream(temp)) {
                            byte[] buffer = new byte[64 * 1024];
                            int read;
                            while ((read = input.read(buffer)) != -1) {
                                output.write(buffer, 0, read);
                            }
                            output.getFD().sync();
                            if (destination.exists() && !destination.delete()) {
                                temp.delete();
                            } else if (temp.renameTo(destination)) {
                                source = destination;
                                sourceIsArchivedCopy = true;
                            } else {
                                temp.delete();
                            }
                        } catch (Exception error) {
                            FileLog.e(error);
                            if (temp.exists()) temp.delete();
                        }
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                FileLog.e(e);
            }
        }

        String thumbnailPath = archiveMessageThumbnail(account, dialogId, message, archiveType,
                source != null && source.isFile() ? source : null);
        if (!isCompleteLocalMediaFile(source, expectedFileSize)) {
            return mediaType + "|not_downloaded|" + (thumbnailPath == null ? "" : thumbnailPath);
        }
        if (!sourceIsArchivedCopy) {
            File temp = new File(root, destination.getName() + ".tmp");
            try {
                if (!destination.isFile() || destination.length() != source.length()) {
                    try (FileInputStream input = new FileInputStream(source);
                         FileOutputStream output = new FileOutputStream(temp)) {
                        byte[] buffer = new byte[64 * 1024];
                        int read;
                        while ((read = input.read(buffer)) != -1) {
                            output.write(buffer, 0, read);
                        }
                        output.getFD().sync();
                    }
                    if (destination.exists() && !destination.delete()) {
                        temp.delete();
                        return mediaType + "|not_saved|" + (thumbnailPath == null ? "" : thumbnailPath);
                    }
                    if (!temp.renameTo(destination)) {
                        temp.delete();
                        return mediaType + "|not_saved|" + (thumbnailPath == null ? "" : thumbnailPath);
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
                if (temp.exists()) temp.delete();
                return mediaType + "|not_saved|" + (thumbnailPath == null ? "" : thumbnailPath);
            }
        }
        return mediaType + "|" + destination.getAbsolutePath() + "|" +
                (thumbnailPath == null ? "" : thumbnailPath);
    }

    private static Bitmap decodeCachedFolder42Thumbnail(int account, TLRPC.PhotoSize size) {
        if (size == null) return null;
        try {
            FileLoader loader = FileLoader.getInstance(account);
            File local = loader.getPathToAttach(size, null, false, false);
            if (local == null || !local.isFile() || local.length() <= 0) {
                local = loader.getPathToAttach(size, null, true, false);
            }
            if (local == null || !local.isFile() || local.length() <= 0) return null;

            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(local.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (bounds.outWidth / sample > 480 || bounds.outHeight / sample > 480) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeFile(local.getAbsolutePath(), options);
        } catch (Throwable error) {
            FileLog.e(error);
            return null;
        }
    }

    private static Bitmap decodeCachedFolder42ThumbnailBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (bounds.outWidth / sample > 480 || bounds.outHeight / sample > 480) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        } catch (Throwable error) {
            FileLog.e(error);
            return null;
        }
    }

    private static String archiveMessageThumbnail(int account, long dialogId, TLRPC.Message message,
                                                   int archiveType, File source) {
        Bitmap bitmap = null;
        try {
            TLRPC.MessageMedia media = MessageObject.getMedia(message);

            // Prefer a decoded frame from the already-copied original attachment.
            // Telegram's stripped preview is intentionally blurred/low resolution;
            // it must never replace a clear Folder 42 preview when the original exists.
            if (source != null && source.isFile() && source.length() > 0) {
                if (MessageObject.isVideoMessage(message) || MessageObject.isRoundVideoMessage(message)) {
                    MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                    try {
                        retriever.setDataSource(source.getAbsolutePath());
                        // Keep video preview decoding bounded before Bitmap allocation.
                        bitmap = Build.VERSION.SDK_INT >= 27
                                ? retriever.getScaledFrameAtTime(0,
                                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 720, 720)
                                : retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    } finally {
                        try { retriever.release(); } catch (Exception ignored) {}
                    }
                } else if (media != null && media.photo != null) {
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(source.getAbsolutePath(), bounds);
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        int sample = 1;
                        while (bounds.outWidth / sample > 960 || bounds.outHeight / sample > 960) {
                            sample *= 2;
                        }
                        BitmapFactory.Options options = new BitmapFactory.Options();
                        options.inSampleSize = sample;
                        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                        bitmap = BitmapFactory.decodeFile(source.getAbsolutePath(), options);
                    }
                }
            }

            // If the full file is not available yet, use a regular cached
            // thumbnail. Telegram stripped previews are intentionally low-resolution
            // and can look blurred, so never display them as a substitute for a clear image.
            if (bitmap == null && media != null && media.photo != null && media.photo.sizes != null) {
                // Telegram may put a stripped/blurred preview before real cached sizes.
                // Search from the largest sizes first and never accept a stripped
                // image until every regular cached thumbnail has been tried.
                for (int i = media.photo.sizes.size() - 1; i >= 0; i--) {
                    TLRPC.PhotoSize size = media.photo.sizes.get(i);
                    if (size instanceof TLRPC.TL_photoStrippedSize) continue;
                    if (size instanceof TLRPC.TL_photoCachedSize && size.bytes != null && size.bytes.length > 0) {
                        bitmap = decodeCachedFolder42ThumbnailBytes(size.bytes);
                    }
                    if (bitmap == null) {
                        bitmap = decodeCachedFolder42Thumbnail(account, size);
                    }
                    if (bitmap != null) break;
                }
            }
            if (bitmap == null && media != null && media.document != null &&
                    media.document.thumbs != null) {
                for (int i = media.document.thumbs.size() - 1; i >= 0; i--) {
                    TLRPC.PhotoSize size = media.document.thumbs.get(i);
                    if (size instanceof TLRPC.TL_photoStrippedSize) continue;
                    if (size instanceof TLRPC.TL_photoCachedSize && size.bytes != null && size.bytes.length > 0) {
                        bitmap = decodeCachedFolder42ThumbnailBytes(size.bytes);
                    }
                    if (bitmap == null) {
                        bitmap = decodeCachedFolder42Thumbnail(account, size);
                    }
                    if (bitmap != null) break;
                }
            }
            if (bitmap == null) return null;

            int maxEdge = Math.max(bitmap.getWidth(), bitmap.getHeight());
            if (maxEdge > 720) {
                float scale = 720f / maxEdge;
                Bitmap scaled = Bitmap.createScaledBitmap(bitmap,
                        Math.max(1, Math.round(bitmap.getWidth() * scale)),
                        Math.max(1, Math.round(bitmap.getHeight() * scale)), true);
                if (scaled != bitmap) bitmap.recycle();
                bitmap = scaled;
            }

            File root = new File(ApplicationLoader.applicationContext.getFilesDir(),
                    "folder42_media/" + dialogId);
            if (!root.exists() && !root.mkdirs()) return null;
            String scope = archiveType == 1 ? "full_" : "event_";
            File destination = new File(root, message.id + "_" + scope + "preview.jpg");
            File temp = new File(root, destination.getName() + ".tmp");
            try (FileOutputStream output = new FileOutputStream(temp)) {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)) {
                    temp.delete();
                    return null;
                }
                output.getFD().sync();
            }
            if (destination.exists() && !destination.delete()) {
                temp.delete();
                return null;
            }
            if (!temp.renameTo(destination)) {
                temp.delete();
                return null;
            }
            return destination.getAbsolutePath();
        } catch (Throwable error) {
            FileLog.e(error);
            return null;
        } finally {
            if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
        }
    }

    private static void persistPendingDeleteEvent(String eventId, int account, long dialogId,
                                                  String chatTitle, int chatType,
                                                  long messageId, long eventTime) {
        android.content.Context context = ApplicationLoader.applicationContext;
        if (context == null) return;
        synchronized (pendingDeleteLock) {
            try {
                android.content.SharedPreferences preferences = context.getSharedPreferences(
                        PENDING_DELETE_PREFS, android.content.Context.MODE_PRIVATE);
                JSONArray pending = new JSONArray(preferences.getString(KEY_PENDING_DELETE_EVENTS, "[]"));
                for (int i = 0; i < pending.length(); i++) {
                    JSONObject item = pending.optJSONObject(i);
                    if (item != null && eventId.equals(item.optString("event_id"))) {
                        return;
                    }
                }
                JSONObject item = new JSONObject();
                item.put("event_id", eventId);
                item.put("account", account);
                item.put("dialog_id", dialogId);
                item.put("chat_title", chatTitle == null ? "" : chatTitle);
                item.put("chat_type", chatType);
                item.put("message_id", messageId);
                item.put("event_time", eventTime);
                pending.put(item);
                if (!preferences.edit().putString(KEY_PENDING_DELETE_EVENTS, pending.toString()).commit()) {
                    FileLog.e("Folder 42 could not persist pending delete event");
                }
            } catch (Throwable error) {
                FileLog.e(error);
            }
        }
    }

    private static void processPendingDeleteEventNow(String eventId, int account, long dialogId,
                                                     String chatTitle, int chatType,
                                                     long messageId, long eventTime) {
        try {
            Folder42Database db = Folder42Database.getInstance(ApplicationLoader.applicationContext);
            recordDeleteNow(db, account, dialogId, chatTitle, chatType, messageId, eventTime);
            removePendingDeleteEvent(eventId);
        } catch (Throwable error) {
            // Keep the journal entry for the next process start if storage failed.
            FileLog.e(error);
        }
    }

    private static void removePendingDeleteEvent(String eventId) {
        android.content.Context context = ApplicationLoader.applicationContext;
        if (context == null || TextUtils.isEmpty(eventId)) return;
        synchronized (pendingDeleteLock) {
            try {
                android.content.SharedPreferences preferences = context.getSharedPreferences(
                        PENDING_DELETE_PREFS, android.content.Context.MODE_PRIVATE);
                JSONArray old = new JSONArray(preferences.getString(KEY_PENDING_DELETE_EVENTS, "[]"));
                JSONArray remaining = new JSONArray();
                for (int i = 0; i < old.length(); i++) {
                    JSONObject item = old.optJSONObject(i);
                    if (item != null && !eventId.equals(item.optString("event_id"))) {
                        remaining.put(item);
                    }
                }
                preferences.edit().putString(KEY_PENDING_DELETE_EVENTS, remaining.toString()).commit();
            } catch (Throwable error) {
                FileLog.e(error);
            }
        }
    }

    /** Replay push delete events that were journaled before a previous process stopped. */
    public static void replayPendingDeleteEvents() {
        if (ApplicationLoader.applicationContext == null) return;
        synchronized (pendingDeleteLock) {
            if (pendingDeleteReplayScheduled) return;
            pendingDeleteReplayScheduled = true;
        }
        executor.execute(() -> {
            try {
                JSONArray pending;
                synchronized (pendingDeleteLock) {
                    android.content.SharedPreferences preferences = ApplicationLoader.applicationContext
                            .getSharedPreferences(PENDING_DELETE_PREFS, android.content.Context.MODE_PRIVATE);
                    pending = new JSONArray(preferences.getString(KEY_PENDING_DELETE_EVENTS, "[]"));
                }
                for (int i = 0; i < pending.length(); i++) {
                    JSONObject item = pending.optJSONObject(i);
                    if (item == null) continue;
                    String eventId = item.optString("event_id");
                    int account = item.optInt("account", UserConfig.selectedAccount);
                    long dialogId = item.optLong("dialog_id");
                    String chatTitle = item.optString("chat_title", "");
                    int chatType = item.optInt("chat_type");
                    long messageId = item.optLong("message_id");
                    long eventTime = item.optLong("event_time", System.currentTimeMillis());
                    if (TextUtils.isEmpty(eventId) || dialogId == 0 || messageId == 0) continue;
                    processPendingDeleteEventNow(eventId, account, dialogId, chatTitle,
                            chatType, messageId, eventTime);
                }
            } catch (Throwable error) {
                FileLog.e(error);
            } finally {
                synchronized (pendingDeleteLock) {
                    pendingDeleteReplayScheduled = false;
                }
            }
        });
    }


    /**
     * Records an edit only when Folder 42 already has the pre-edit message.
     * Account identity is explicit so edits from secondary accounts cannot be
     * mistaken for messages sent by the selected account.
     */
    public static void recordEditForAccount(int account, long dialogId, String chatTitle, int chatType,
                                            long messageId, String newText, long messageDate, long editedAt) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT ||
                dialogId == 0 || messageId == 0 || ApplicationLoader.applicationContext == null) {
            return;
        }
        final String chatId = String.valueOf(dialogId);
        final String safeTitle = TextUtils.isEmpty(chatTitle)
                ? LocaleController.formatString(R.string.Folder42ConversationFallbackTitle, chatId)
                : chatTitle;
        final String safeText = newText == null ? "" : newText;
        executor.execute(() -> {
            try {
                if (isInStandardArchive(account, dialogId)) {
                    removeChatFromArchive(dialogId);
                    return;
                }
                awaitPendingMedia(chatId, messageId);
                Folder42Database db = Folder42Database.getInstance(
                        ApplicationLoader.applicationContext.getApplicationContext());
                cleanupExpiredMessagesNow(db);
                final boolean[] changed = {false};
                final long ownUserId = UserConfig.getInstance(account).clientUserId;
                db.runInTransaction(() -> {
                    ArchivedMessageEntity previous = db.folder42Dao().getMessage(chatId, messageId);
                    // Never invent an event when the original message was not captured.
                    if (previous == null || previous.archiveType != 0 ||
                            (ownUserId > 0 && previous.senderId == ownUserId) ||
                            TextUtils.equals(previous.text, safeText)) {
                        return;
                    }
                    long eventTime = editedAt > 0 ? editedAt : System.currentTimeMillis();
                    db.folder42Dao().activateChat(chatId, safeTitle, chatType, eventTime);
                    String eventId = chatId + ":" + messageId + ":edit:" +
                            eventTime + ":" + safeText.hashCode();
                    db.folder42Dao().insertEdit(new MessageEditEntity(
                            eventId, previous.recordId, previous.text, safeText, eventTime));
                    db.folder42Dao().updateMessageText(chatId, messageId, safeText, eventTime);
                    changed[0] = true;
                });
                if (changed[0]) {
                    BackupAgent.requestBackup();
                    Folder42Notifications.notifyMessageChanged(
                            ApplicationLoader.applicationContext, safeTitle, false, dialogId, (int) messageId);
                }
            } catch (Throwable error) {
                FileLog.e(error);
            }
        });
    }

    public static void recordDeleteForAccount(int account, long dialogId, String chatTitle,
                                              int chatType, long messageId, long deletedAt) {
        if (dialogId == 0 || messageId == 0 ||
                ApplicationLoader.applicationContext == null) return;
        executor.execute(() -> {
            try {
                Folder42Database db = Folder42Database.getInstance(ApplicationLoader.applicationContext);
                recordDeleteNow(db, account, dialogId, chatTitle, chatType, messageId, deletedAt);
            } catch (Throwable error) {
                FileLog.e(error);
            }
        });
    }


    /**
     * Persist push deletions before processing them. If Android stops the process
     * between the push callback and the Room update, replayPendingDeleteEvents()
     * completes the same operation on the next launch.
     */
    public static void recordDeleteForAccountDurable(int account, long dialogId, String chatTitle,
                                                     int chatType, long messageId, long deletedAt) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT ||
                dialogId == 0 || messageId == 0 || ApplicationLoader.applicationContext == null) {
            return;
        }
        final long eventTime = deletedAt > 0 ? deletedAt : System.currentTimeMillis();
        final String eventId = account + ":" + dialogId + ":" + messageId + ":" + eventTime;
        persistPendingDeleteEvent(eventId, account, dialogId, chatTitle, chatType, messageId, eventTime);
        executor.execute(() -> processPendingDeleteEventNow(
                eventId, account, dialogId, chatTitle, chatType, messageId, eventTime));
    }

    /**
     * Resolve a message-id-only delete update against a unique locally archived
     * conversation. Ambiguous IDs are ignored rather than deleting another chat's row.
     */
    public static void recordDeleteByMessageIdForAccount(int account, long messageId, long channelId,
                                                         String chatTitle, int chatType) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT ||
                messageId == 0 || ApplicationLoader.applicationContext == null) {
            return;
        }
        executor.execute(() -> {
            try {
                Folder42Database db = Folder42Database.getInstance(
                        ApplicationLoader.applicationContext.getApplicationContext());
                long dialogId;
                String resolvedTitle = chatTitle;
                int resolvedChatType = chatType;
                if (channelId != 0) {
                    dialogId = -channelId;
                } else {
                    List<ArchivedMessageEntity> matches = db.folder42Dao().getMessagesByMessageId(messageId);
                    String matchedChatId = null;
                    if (matches == null) return;
                    for (ArchivedMessageEntity match : matches) {
                        if (match == null || match.archiveType != 0) continue;
                        if (matchedChatId == null) {
                            matchedChatId = match.chatId;
                        } else if (!matchedChatId.equals(match.chatId)) {
                            // Same numeric message ID appears in more than one chat.
                            return;
                        }
                    }
                    if (TextUtils.isEmpty(matchedChatId)) return;
                    dialogId = Long.parseLong(matchedChatId);
                    ArchivedChatEntity chat = db.folder42Dao().getChat(matchedChatId);
                    if (chat != null) {
                        if (TextUtils.isEmpty(resolvedTitle)) resolvedTitle = chat.title;
                        resolvedChatType = chat.chatType;
                    }
                }
                recordDeleteNow(db, account, dialogId, resolvedTitle,
                        resolvedChatType, messageId, System.currentTimeMillis());
            } catch (Throwable error) {
                FileLog.e(error);
            }
        });
    }

    private static void recordDeleteNow(Folder42Database db, int account, long dialogId, String chatTitle,
                                        int chatType, long messageId, long deletedAt) {
        if (dialogId == 0 || isInStandardArchive(account, dialogId)) return;
        String chatId = String.valueOf(dialogId);
        awaitPendingMedia(chatId, messageId);
        cleanupExpiredMessagesNow(db);
        ArchivedMessageEntity existing = db.folder42Dao().getMessage(chatId, messageId);
        long ownUserId = UserConfig.getInstance(account).clientUserId;
        if (existing == null || existing.archiveType != 0 || existing.deletedAt != null ||
                (ownUserId > 0 && existing.senderId == ownUserId)) {
            return;
        }
        ArchivedChatEntity archivedChat = db.folder42Dao().getChat(chatId);
        String notificationTitle = TextUtils.isEmpty(chatTitle) && archivedChat != null ? archivedChat.title : chatTitle;
        if (TextUtils.isEmpty(notificationTitle)) {
            notificationTitle = LocaleController.formatString(R.string.Folder42ConversationFallbackTitle, chatId);
        }
        int resolvedChatType = archivedChat != null ? archivedChat.chatType : chatType;
        long eventTime = deletedAt > 0 ? deletedAt : System.currentTimeMillis();
        int updated = db.folder42Dao().markMessageDeleted(chatId, messageId, eventTime);
        if (updated == 0) return;
        db.folder42Dao().activateChat(chatId, notificationTitle, resolvedChatType, eventTime);
        BackupAgent.requestBackup();
        Folder42Notifications.notifyMessageChanged(ApplicationLoader.applicationContext,
                notificationTitle, true, dialogId, (int) messageId);
    }
}
