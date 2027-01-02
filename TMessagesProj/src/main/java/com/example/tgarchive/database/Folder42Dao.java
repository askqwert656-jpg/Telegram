package com.example.tgarchive.database;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;
import androidx.room.Transaction;
import androidx.room.Upsert;

import java.util.List;

@Dao
public interface Folder42Dao {
    @Upsert
    void insertOrUpdateChat(ArchivedChatEntity chat);

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    long insertChat(ArchivedChatEntity chat);

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    long insertMessage(ArchivedMessageEntity message);

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    long insertEdit(MessageEditEntity edit);

    @Query("SELECT * FROM folder42_chats WHERE is_active = 1 ORDER BY last_synced_at DESC, added_at DESC")
    List<ArchivedChatEntity> getChats();

    @Query("SELECT chat_id FROM folder42_chats WHERE chat_type = 2")
    List<String> getChannelChatIds();

    @Query("SELECT chat_id FROM folder42_chats")
    List<String> getAllChatIds();

    @Query("SELECT * FROM folder42_chats WHERE chat_id = :chatId LIMIT 1")
    ArchivedChatEntity getChat(String chatId);

    @Query("SELECT * FROM folder42_messages WHERE chat_id = :chatId AND archive_type = 0 AND (deleted_at IS NOT NULL OR edited_at > 0) ORDER BY CASE WHEN deleted_at IS NOT NULL THEN deleted_at WHEN edited_at > 0 THEN edited_at ELSE date * 1000 END DESC, message_id DESC")
    List<ArchivedMessageEntity> getMessages(String chatId);

    @Query("SELECT * FROM folder42_messages WHERE chat_id = :chatId AND archive_type = 1 ORDER BY date DESC, message_id DESC")
    List<ArchivedMessageEntity> getFullMessages(String chatId);

    @Query("DELETE FROM folder42_messages WHERE chat_id = :chatId AND archive_type = 1")
    int clearFullMessages(String chatId);

    @Query("SELECT * FROM folder42_messages WHERE chat_id = :chatId AND message_id = :messageId AND archive_type = 0 LIMIT 1")
    ArchivedMessageEntity getMessage(String chatId, long messageId);

    // Count and page unfinished media saves so a permanently unavailable item
    // cannot keep newer or older recoverable messages out of the retry window.
    @Query("SELECT COUNT(*) FROM folder42_messages WHERE message_id != 0 AND (media_metadata LIKE '%|not_downloaded%' OR media_metadata LIKE '%|not_saved%')")
    int getPendingMediaMessageCount();

    @Query("SELECT * FROM folder42_messages WHERE message_id != 0 AND (media_metadata LIKE '%|not_downloaded%' OR media_metadata LIKE '%|not_saved%') AND (date < :beforeDate OR (date = :beforeDate AND record_id < :beforeRecordId)) ORDER BY date DESC, record_id DESC LIMIT :limit")
    List<ArchivedMessageEntity> getPendingMediaMessagesAfter(int limit, long beforeDate, String beforeRecordId);

    @Query("SELECT * FROM folder42_messages WHERE message_id = :messageId AND archive_type = 0")
    List<ArchivedMessageEntity> getMessagesByMessageId(long messageId);

    @Query("UPDATE folder42_chats SET is_active = 1, title = :title, chat_type = :chatType, last_synced_at = :updatedAt WHERE chat_id = :chatId")
    int activateChat(String chatId, String title, int chatType, long updatedAt);

    @Query("UPDATE folder42_messages SET text = :text, edited_at = :editedAt WHERE chat_id = :chatId AND message_id = :messageId AND archive_type = 0")
    int updateMessageText(String chatId, long messageId, String text, long editedAt);

    // A new verified media copy may replace a stale/broken file reference.
    // Preserve an explicit user clear so background retries never restore removed media.
    @Query("UPDATE folder42_messages SET media_metadata = :mediaMetadata WHERE chat_id = :chatId AND message_id = :messageId AND archive_type = :archiveType AND (media_metadata IS NULL OR media_metadata NOT LIKE '%|cleared')")
    int updateMessageMedia(String chatId, long messageId, int archiveType, String mediaMetadata);

    @Query("SELECT COUNT(*) FROM folder42_messages WHERE media_metadata = :mediaMetadata")
    int countMessagesUsingMedia(String mediaMetadata);

    @Query("UPDATE folder42_messages SET media_metadata = substr(media_metadata, 1, instr(media_metadata, '|')) || 'cleared' WHERE media_metadata IS NOT NULL AND instr(media_metadata, '|') > 0")
    int clearAllMediaReferences();

    @Query("SELECT media_metadata FROM folder42_messages WHERE sender_id = :senderId AND archive_type = 0 AND media_metadata IS NOT NULL")
    List<String> getMediaMetadataFromSender(long senderId);

    @Query("SELECT media_metadata FROM folder42_messages WHERE (CASE WHEN deleted_at IS NOT NULL AND deleted_at > 0 THEN CAST(deleted_at / 1000 AS INTEGER) WHEN edited_at > 0 THEN CAST(edited_at / 1000 AS INTEGER) ELSE date END) < :cutoff AND media_metadata IS NOT NULL")
    List<String> getMediaMetadataBefore(long cutoff);

    @Query("DELETE FROM folder42_message_edits WHERE message_record_id IN (SELECT record_id FROM folder42_messages WHERE chat_id = :chatId)")
    int removeEditsFromChat(String chatId);

    @Query("DELETE FROM folder42_messages WHERE chat_id = :chatId")
    int removeMessagesFromChat(String chatId);

    @Query("UPDATE folder42_messages SET deleted_at = :deletedAt WHERE chat_id = :chatId AND message_id = :messageId AND archive_type = 0")
    int markMessageDeleted(String chatId, long messageId, long deletedAt);

    @Query("UPDATE folder42_messages SET deleted_at = :deletedAt, media_metadata = CASE WHEN media_metadata IS NOT NULL AND substr(media_metadata, 1, 4) != 'TTL:' THEN 'TTL:' || media_metadata ELSE media_metadata END WHERE chat_id = :chatId AND message_id = :messageId AND archive_type = 0 AND deleted_at IS NULL")
    int markTimedMessageExpired(String chatId, long messageId, long deletedAt);

    @Query("DELETE FROM folder42_message_edits WHERE edited_at < (:cutoff * 1000) OR message_record_id IN (SELECT record_id FROM folder42_messages WHERE (CASE WHEN deleted_at IS NOT NULL AND deleted_at > 0 THEN CAST(deleted_at / 1000 AS INTEGER) WHEN edited_at > 0 THEN CAST(edited_at / 1000 AS INTEGER) ELSE date END) < :cutoff)")
    int deleteEditsBefore(long cutoff);

    @Query("DELETE FROM folder42_messages WHERE (CASE WHEN deleted_at IS NOT NULL AND deleted_at > 0 THEN CAST(deleted_at / 1000 AS INTEGER) WHEN edited_at > 0 THEN CAST(edited_at / 1000 AS INTEGER) ELSE date END) < :cutoff")
    int deleteMessagesBefore(long cutoff);

    @Query("SELECT * FROM folder42_message_edits WHERE message_record_id = :messageRecordId ORDER BY edited_at ASC")
    List<MessageEditEntity> getEdits(String messageRecordId);

    @Query("DELETE FROM folder42_message_edits WHERE message_record_id IN (SELECT record_id FROM folder42_messages WHERE sender_id = :senderId AND archive_type = 0 AND (media_metadata IS NULL OR media_metadata NOT LIKE 'TTL:%'))")
    int removeEditsFromSender(long senderId);

    @Query("DELETE FROM folder42_messages WHERE sender_id = :senderId AND archive_type = 0 AND (media_metadata IS NULL OR media_metadata NOT LIKE 'TTL:%')")
    int removeMessagesFromSender(long senderId);

    @Query("DELETE FROM folder42_message_edits WHERE message_record_id = :recordId")
    int removeEdits(String recordId);

    @Query("DELETE FROM folder42_messages WHERE record_id = :recordId")
    int removeMessage(String recordId);

    @Query("DELETE FROM folder42_chats WHERE chat_id = :chatId")
    int removeChat(String chatId);

    @Transaction
    default void removeChatAndMessages(String chatId) {
        removeEditsFromChat(chatId);
        removeMessagesFromChat(chatId);
        removeChat(chatId);
    }
}
