package org.telegram.ui;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.drawable.GradientDrawable;
import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.example.tgarchive.database.ArchivedChatEntity;
import com.example.tgarchive.database.Folder42Database;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.messenger.Folder42Notifications;
import org.telegram.messenger.Folder42ArchiveManager;
import org.telegram.messenger.Folder42BackupManager;
import org.telegram.messenger.R;
import org.telegram.messenger.MessagesStorage;
import org.telegram.tgnet.TLRPC;
import android.os.Bundle;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Independent chat list for the local Folder 42 archive. */
public class Folder42Activity extends BaseFragment implements NotificationCenter.NotificationCenterDelegate {
    private final ExecutorService databaseExecutor = Executors.newSingleThreadExecutor();
    private final ArrayList<ArchivedChatEntity> chats = new ArrayList<>();
    private ChatAdapter adapter;
    private TextView emptyView;
    private TextView folderDescription;
    private org.telegram.ui.ActionBar.ActionBarMenuItem addChatItem;
    private org.telegram.ui.ActionBar.ActionBarMenuItem notificationsItem;
    private org.telegram.ui.ActionBar.ActionBarMenuItem retentionItem;
    private org.telegram.ui.ActionBar.ActionBarMenuItem storageItem;
    private boolean languageObserverAdded;
    private static final int REQUEST_FOLDER42_BACKUP_CREATE = 42043;
    private static final int REQUEST_FOLDER42_BACKUP_RESTORE = 42044;

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) finishFragment();
            }
        });
        ActionBarMenu menu = actionBar.createMenu();
        addChatItem = menu.addItem(1, R.drawable.msg_add);
        addChatItem.setContentDescription(LocaleController.getString("Folder42AddConversationDescription", R.string.Folder42AddConversationDescription));
        addChatItem.setOnClickListener(v -> openChatPicker());
        notificationsItem = menu.addItem(2, R.drawable.msg_notifications);
        notificationsItem.setContentDescription(LocaleController.getString("Folder42NotificationsDescription", R.string.Folder42NotificationsDescription));
        notificationsItem.setOnClickListener(v -> {
                    boolean enabled = !Folder42Notifications.areEnabled(context);
                    Folder42Notifications.setEnabled(context, enabled);
                    if (enabled && Build.VERSION.SDK_INT >= 33 &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                            getParentActivity() != null) {
                        ActivityCompat.requestPermissions(getParentActivity(),
                                new String[]{Manifest.permission.POST_NOTIFICATIONS}, 42042);
                    }
                    Toast.makeText(context, LocaleController.getString(enabled ? "Folder42NotificationEnabled" : "Folder42NotificationDisabled", enabled ? R.string.Folder42NotificationEnabled : R.string.Folder42NotificationDisabled), Toast.LENGTH_SHORT).show();
                });
        retentionItem = menu.addItem(3, R.drawable.msg_settings);
        retentionItem.setContentDescription(LocaleController.getString("Folder42RetentionDescription", R.string.Folder42RetentionDescription));
        retentionItem.setOnClickListener(v -> showRetentionDialog(context));
        storageItem = menu.addItem(4, R.drawable.msg_filled_datausage);
        storageItem.setContentDescription(LocaleController.getString("Folder42StorageDescription", R.string.Folder42StorageDescription));
        storageItem.setOnClickListener(v -> showStorageDialog(context));
        if (Folder42Notifications.areEnabled(context) && Folder42Notifications.shouldRequestPermission(context) && getParentActivity() != null) {
            ActivityCompat.requestPermissions(getParentActivity(),
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, 42042);
        }

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));

        LinearLayout folderDescriptionRow = new LinearLayout(context);
        folderDescriptionRow.setOrientation(LinearLayout.HORIZONTAL);
        folderDescriptionRow.setGravity(Gravity.CENTER_VERTICAL);
        folderDescriptionRow.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(6), AndroidUtilities.dp(14), AndroidUtilities.dp(6));
        GradientDrawable descriptionBackground = new GradientDrawable();
        descriptionBackground.setColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        descriptionBackground.setCornerRadius(AndroidUtilities.dp(7));
        descriptionBackground.setStroke(AndroidUtilities.dp(1), Theme.getColor(Theme.key_divider));
        folderDescriptionRow.setBackground(descriptionBackground);

        View descriptionAccent = new View(context);
        GradientDrawable accentDrawable = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFE15A78, 0xFF8067D8});
        accentDrawable.setCornerRadius(AndroidUtilities.dp(2));
        descriptionAccent.setBackground(accentDrawable);
        folderDescriptionRow.addView(descriptionAccent,
                new LinearLayout.LayoutParams(AndroidUtilities.dp(3), AndroidUtilities.dp(20)));

        folderDescription = new TextView(context);
        folderDescription.setText(LocaleController.getString("Folder42Description", R.string.Folder42Description));
        folderDescription.setTextSize(12);
        folderDescription.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        folderDescription.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        folderDescription.setLetterSpacing(0.025f);
        folderDescription.setPadding(AndroidUtilities.dp(10), 0, 0, 0);
        folderDescriptionRow.addView(folderDescription,
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(folderDescriptionRow,
                LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 40, Gravity.TOP));

        RecyclerView list = new RecyclerView(context);
        list.setLayoutManager(new LinearLayoutManager(context));
        adapter = new ChatAdapter();
        list.setAdapter(adapter);
        root.addView(list, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, AndroidUtilities.dp(8), 40, AndroidUtilities.dp(8), 0));

        emptyView = new TextView(context);
        emptyView.setText(LocaleController.getString("Folder42EmptyList", R.string.Folder42EmptyList));
        emptyView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        emptyView.setTextSize(15);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(AndroidUtilities.dp(32), AndroidUtilities.dp(24), AndroidUtilities.dp(32), AndroidUtilities.dp(26));
        root.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 48, 0, 0));
        emptyView.setVisibility(View.GONE);

        fragmentView = root;
        observeLanguageChanges();
        loadChats();
        return fragmentView;
    }

    private void observeLanguageChanges() {
        if (!languageObserverAdded) {
            NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.reloadInterface);
            languageObserverAdded = true;
        }
    }

    private void updateLocalizedUi() {
        Folder42Notifications.updateChannel(getParentActivity());
        if (folderDescription != null) {
            folderDescription.setText(LocaleController.getString("Folder42Description", R.string.Folder42Description));
        }
        if (emptyView != null) {
            emptyView.setText(LocaleController.getString("Folder42EmptyList", R.string.Folder42EmptyList));
        }
        if (addChatItem != null) {
            addChatItem.setContentDescription(LocaleController.getString("Folder42AddConversationDescription", R.string.Folder42AddConversationDescription));
        }
        if (notificationsItem != null) {
            notificationsItem.setContentDescription(LocaleController.getString("Folder42NotificationsDescription", R.string.Folder42NotificationsDescription));
        }
        if (retentionItem != null) {
            retentionItem.setContentDescription(LocaleController.getString("Folder42RetentionDescription", R.string.Folder42RetentionDescription));
        }
        if (storageItem != null) {
            storageItem.setContentDescription(LocaleController.getString("Folder42StorageDescription", R.string.Folder42StorageDescription));
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.reloadInterface) {
            updateLocalizedUi();
            loadChats();
        }
    }

    private void showRetentionDialog(Context context) {
        final int[] days = new int[]{0, 7, 30, 90, 180, 365};
        final String[] labels = new String[]{LocaleController.getString("Folder42RetentionForever", R.string.Folder42RetentionForever), LocaleController.formatString(R.string.Folder42RetentionDayCount, 7), LocaleController.formatString(R.string.Folder42RetentionDayCount, 30), LocaleController.formatString(R.string.Folder42RetentionDayCount, 90), LocaleController.formatString(R.string.Folder42RetentionDayCount, 180), LocaleController.formatString(R.string.Folder42RetentionDayCount, 365)};
        int selected = 0;
        int current = Folder42ArchiveManager.getRetentionDays(context);
        for (int i = 0; i < days.length; i++) if (days[i] == current) selected = i;
        new AlertDialog.Builder(context)
                .setTitle(LocaleController.getString("Folder42RetentionTitle", R.string.Folder42RetentionTitle))
                .setSingleChoiceItems(labels, selected, (dialog, which) -> {
                    Folder42ArchiveManager.setRetentionDays(context, days[which]);
                    Folder42ArchiveManager.cleanupExpiredMessages(context);
                    Toast.makeText(context, days[which] == 0 ? LocaleController.getString("Folder42RetentionUnlimited", R.string.Folder42RetentionUnlimited) : LocaleController.formatString(R.string.Folder42RetentionDays, labels[which]), Toast.LENGTH_SHORT).show();
                    dialog.dismiss();
                })
                .setNegativeButton(LocaleController.getString("Folder42Close", R.string.Folder42Close), null)
                .show();
    }

    private void showStorageDialog(Context context) {
        final Context appContext = context.getApplicationContext();
        databaseExecutor.execute(() -> {
            long mediaSize = Folder42ArchiveManager.getArchivedMediaSizeBytes(appContext);
            long databaseSize = Folder42ArchiveManager.getDatabaseStorageSizeBytes(appContext);
            long totalSize = mediaSize + databaseSize;
            AndroidUtilities.runOnUIThread(() -> {
                Context activity = getParentActivity();
                if (activity == null) return;
                String details = LocaleController.formatString(
                        R.string.Folder42StorageDetails,
                        AndroidUtilities.formatFileSize(mediaSize),
                        AndroidUtilities.formatFileSize(databaseSize),
                        AndroidUtilities.formatFileSize(totalSize));
                String[] actions = new String[]{
                        LocaleController.getString("Folder42BackupCreate", R.string.Folder42BackupCreate),
                        LocaleController.getString("Folder42BackupRestore", R.string.Folder42BackupRestore),
                        LocaleController.getString("Folder42ClearMediaCopies", R.string.Folder42ClearMediaCopies)
                };
                new AlertDialog.Builder(activity)
                        .setTitle(LocaleController.getString("Folder42StorageTitle", R.string.Folder42StorageTitle))
                        .setMessage(details)
                        .setItems(actions, (dialog, which) -> {
                            if (which == 0) {
                                createFolder42BackupDocument();
                            } else if (which == 1) {
                                confirmFolder42BackupRestore(activity);
                            } else if (which == 2) {
                                confirmClearArchivedMedia(activity);
                            }
                        })
                        .setNegativeButton(LocaleController.getString("Folder42Close", R.string.Folder42Close), null)
                        .show();
            });
        });
    }

    private void createFolder42BackupDocument() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        intent.putExtra(Intent.EXTRA_TITLE, "PotuzhnoGram_Folder42_Backup.zip");
        startActivityForResult(intent, REQUEST_FOLDER42_BACKUP_CREATE);
    }

    private void confirmFolder42BackupRestore(Context context) {
        new AlertDialog.Builder(context)
                .setTitle(LocaleController.getString("Folder42BackupRestoreConfirmTitle", R.string.Folder42BackupRestoreConfirmTitle))
                .setMessage(LocaleController.getString("Folder42BackupRestoreConfirmMessage", R.string.Folder42BackupRestoreConfirmMessage))
                .setPositiveButton(LocaleController.getString("Folder42BackupRestore", R.string.Folder42BackupRestore),
                        (dialog, which) -> {
                            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                            intent.addCategory(Intent.CATEGORY_OPENABLE);
                            intent.setType("application/zip");
                            startActivityForResult(intent, REQUEST_FOLDER42_BACKUP_RESTORE);
                        })
                .setNegativeButton(LocaleController.getString("Folder42Close", R.string.Folder42Close), null)
                .show();
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        final Uri uri = data.getData();
        final Context context = getParentActivity();
        if (context == null) return;

        if (requestCode == REQUEST_FOLDER42_BACKUP_CREATE) {
            Toast.makeText(context,
                    LocaleController.getString("Folder42BackupWorking", R.string.Folder42BackupWorking),
                    Toast.LENGTH_SHORT).show();
            Folder42BackupManager.exportArchive(context, uri, success -> {
                Context current = getParentActivity();
                if (current != null) {
                    Toast.makeText(current, LocaleController.getString(
                            success ? "Folder42BackupSuccess" : "Folder42BackupFailed",
                            success ? R.string.Folder42BackupSuccess : R.string.Folder42BackupFailed),
                            Toast.LENGTH_LONG).show();
                }
            });
        } else if (requestCode == REQUEST_FOLDER42_BACKUP_RESTORE) {
            Toast.makeText(context,
                    LocaleController.getString("Folder42BackupWorking", R.string.Folder42BackupWorking),
                    Toast.LENGTH_SHORT).show();
            Folder42BackupManager.restoreArchive(context, uri, success -> {
                Context current = getParentActivity();
                if (current != null) {
                    Toast.makeText(current, LocaleController.getString(
                            success ? "Folder42BackupSuccess" : "Folder42BackupFailed",
                            success ? R.string.Folder42BackupSuccess : R.string.Folder42BackupFailed),
                            Toast.LENGTH_LONG).show();
                }
                if (success) {
                    loadChats();
                }
            });
        }
    }

    private void confirmClearArchivedMedia(Context context) {
        new AlertDialog.Builder(context)
                .setTitle(LocaleController.getString("Folder42ClearMediaConfirmTitle", R.string.Folder42ClearMediaConfirmTitle))
                .setMessage(LocaleController.getString("Folder42ClearMediaConfirm", R.string.Folder42ClearMediaConfirm))
                .setNegativeButton(LocaleController.getString("Folder42Close", R.string.Folder42Close), null)
                .setPositiveButton(LocaleController.getString(R.string.Clear), (dialog, which) ->
                        Folder42ArchiveManager.clearArchivedMedia(context, freed -> {
                            if (freed < 0) {
                                Toast.makeText(context, LocaleController.getString("Folder42ClearMediaFailed", R.string.Folder42ClearMediaFailed), Toast.LENGTH_LONG).show();
                            } else {
                                Toast.makeText(context, LocaleController.formatString(R.string.Folder42StorageCleared, AndroidUtilities.formatFileSize(freed)), Toast.LENGTH_LONG).show();
                            }
                            loadChats();
                        }))
                .show();
    }

    private boolean isInStandardArchive(long dialogId) {
        TLRPC.Dialog dialog = getMessagesController().dialogs_dict.get(dialogId);
        if (dialog != null && dialog.folder_id == 1) return true;
        ArrayList<TLRPC.Dialog> archivedDialogs = getMessagesController().getDialogs(1);
        if (archivedDialogs != null) {
            for (TLRPC.Dialog archivedDialog : archivedDialogs) {
                if (archivedDialog != null && archivedDialog.id == dialogId) return true;
            }
        }
        return false;
    }

    private void deleteFolder42MediaDirectory(java.io.File directory) {
        if (directory == null || !directory.exists()) return;
        if (directory.isDirectory()) {
            java.io.File[] children = directory.listFiles();
            if (children != null) {
                for (java.io.File child : children) deleteFolder42MediaDirectory(child);
            }
        }
        directory.delete();
    }

    private void openChatPicker() {
        Bundle args = new Bundle();
        args.putBoolean("onlySelect", true);
        args.putInt("dialogsType", DialogsActivity.DIALOGS_TYPE_DEFAULT);
        DialogsActivity picker = new DialogsActivity(args);
        picker.setDelegate((fragment, selected, message, param, notify, scheduleDate, scheduleRepeatPeriod, topicsFragment) -> {
            if (selected == null || selected.isEmpty()) return false;
            for (MessagesStorage.TopicKey key : selected) {
                long dialogId = key.dialogId;
                if (dialogId == 0) continue;
                if (isInStandardArchive(dialogId)) {
                    Folder42ArchiveManager.removeChatFromArchive(dialogId);
                    Context parent = getParentActivity();
                    if (parent != null) {
                        Toast.makeText(parent, LocaleController.getString("Folder42ArchivedChannelExcluded", R.string.Folder42ArchivedChannelExcluded), Toast.LENGTH_SHORT).show();
                    }
                    continue;
                }
                String chatId = String.valueOf(dialogId);
                String title = "";
                int chatType = 0;
                boolean secretDialog = DialogObject.isEncryptedDialog(dialogId);
                if (secretDialog) {
                    TLRPC.EncryptedChat encryptedChat = getMessagesController().getEncryptedChat(
                            DialogObject.getEncryptedChatId(dialogId));
                    if (encryptedChat != null) {
                        TLRPC.User user = getMessagesController().getUser(encryptedChat.user_id);
                        if (user != null) {
                            title = org.telegram.messenger.UserObject.getUserName(user);
                        }
                    }
                    chatType = 3;
                } else if (dialogId > 0) {
                    TLRPC.User user = getMessagesController().getUser(dialogId);
                    if (user != null) {
                        title = org.telegram.messenger.UserObject.getUserName(user);
                    }
                } else {
                    TLRPC.Chat chat = getMessagesController().getChat(-dialogId);
                    if (chat != null) {
                        title = chat.title;
                        chatType = chat.broadcast ? 2 : 1;
                    }
                }
                if (title.isEmpty()) title = LocaleController.formatString(R.string.Folder42ConversationFallbackTitle, chatId);
                final String savedTitle = title;
                final int savedType = chatType;
                if (secretDialog) {
                    loadFullConversationFromLocal(dialogId, savedTitle, savedType);
                } else {
                    loadFullConversationFromServer(dialogId, savedTitle, savedType);
                }
            }
            fragment.finishFragment();
            return true;
        });
        presentFragment(picker);
    }

    private void loadFullConversationFromLocal(long dialogId, String chatTitle, int chatType) {
        // Secret chats have no ordinary messages.getHistory endpoint. Save only the
        // messages the Telegram client has already decrypted and stored on this device.
        getMessagesStorage().getFolder42Conversation(dialogId, (messages, incomplete) -> {
            ArrayList<TLRPC.Message> available = messages == null
                    ? new ArrayList<>() : new ArrayList<>(messages);
            finishFullConversationSave(dialogId, chatTitle, chatType, available, incomplete);
        });
    }

    private void loadFullConversationFromServer(long dialogId, String chatTitle, int chatType) {
        Context context = getParentActivity();
        if (context != null) {
            Toast.makeText(context, LocaleController.getString("Folder42LoadingHistory", R.string.Folder42LoadingHistory), Toast.LENGTH_SHORT).show();
        }
        ArrayList<TLRPC.Message> messages = new ArrayList<>();
        loadFullConversationPage(dialogId, chatTitle, chatType, 0, messages);
    }

    private void loadFullConversationPage(long dialogId, String chatTitle, int chatType,
                                          int offsetMessageId, ArrayList<TLRPC.Message> messages) {
        final int pageSize = 100;
        final int maxMessages = 10000;
        try {
            TLRPC.InputPeer peer = getMessagesController().getInputPeer(dialogId);
            if (peer == null) {
                finishFullConversationSave(dialogId, chatTitle, chatType, messages, true);
                return;
            }
            TLRPC.TL_messages_getHistory request = new TLRPC.TL_messages_getHistory();
            request.peer = peer;
            request.offset_id = offsetMessageId;
            request.offset_date = 0;
            request.add_offset = 0;
            request.limit = pageSize;
            request.max_id = 0;
            request.min_id = 0;
            request.hash = 0;
            ConnectionsManager.getInstance(currentAccount).sendRequest(request, (response, error) -> {
                if (!(response instanceof TLRPC.messages_Messages)) {
                    AndroidUtilities.runOnUIThread(() ->
                            finishFullConversationSave(dialogId, chatTitle, chatType, messages, true));
                    return;
                }
                TLRPC.messages_Messages page = (TLRPC.messages_Messages) response;
                ArrayList<TLRPC.Message> pageMessages = page.messages;
                if (pageMessages != null && !pageMessages.isEmpty()) {
                    messages.addAll(pageMessages);
                    int nextOffset = pageMessages.get(pageMessages.size() - 1).id;
                    if (pageMessages.size() == pageSize && nextOffset != 0 && messages.size() < maxMessages) {
                        loadFullConversationPage(dialogId, chatTitle, chatType, nextOffset, messages);
                        return;
                    }
                    boolean truncated = messages.size() >= maxMessages && pageMessages.size() == pageSize;
                    finishFullConversationSave(dialogId, chatTitle, chatType, messages, truncated);
                } else {
                    finishFullConversationSave(dialogId, chatTitle, chatType, messages, false);
                }
            });
        } catch (Exception e) {
            org.telegram.messenger.FileLog.e(e);
            finishFullConversationSave(dialogId, chatTitle, chatType, messages, true);
        }
    }

    private void finishFullConversationSave(long dialogId, String chatTitle, int chatType,
                                           ArrayList<TLRPC.Message> messages, boolean incomplete) {
        if (isInStandardArchive(dialogId)) {
            Folder42ArchiveManager.removeChatFromArchive(dialogId);
            Context parent = getParentActivity();
            if (parent != null) {
                Toast.makeText(parent, LocaleController.getString("Folder42ArchivedChannelExcluded", R.string.Folder42ArchivedChannelExcluded), Toast.LENGTH_LONG).show();
            }
            return;
        }
        java.util.Collections.reverse(messages);
        Folder42ArchiveManager.saveFullConversation(currentAccount, dialogId, chatTitle, chatType, messages, !incomplete, () -> {
            loadChats();
            Context parent = getParentActivity();
            if (parent != null) {
                String result = incomplete
                        ? LocaleController.formatString(R.string.Folder42HistorySavedPartial, messages.size())
                        : LocaleController.formatString(R.string.Folder42HistorySaved, messages.size());
                Toast.makeText(parent, result, Toast.LENGTH_LONG).show();
            }
        });
    }

    private void loadChats() {
        Context parent = getParentActivity();
        if (parent != null) {
            Folder42ArchiveManager.cleanupExpiredMessages(parent);
            Folder42ArchiveManager.cleanupStaleTemporaryMediaFiles(parent);
        }

        // Folder 42 must exclude every dialog in Telegram's standard Archive,
        // not only broadcast channels. Keep the list in memory while database
        // cleanup runs on the archive screen's worker.
        final java.util.HashSet<String> archivedDialogIds = new java.util.HashSet<>();
        ArrayList<TLRPC.Dialog> archivedDialogs = getMessagesController().getDialogs(1);
        if (archivedDialogs != null) {
            for (TLRPC.Dialog dialog : archivedDialogs) {
                if (dialog != null) archivedDialogIds.add(String.valueOf(dialog.id));
            }
        }
        for (int i = 0; i < getMessagesController().dialogs_dict.size(); i++) {
            TLRPC.Dialog dialog = getMessagesController().dialogs_dict.valueAt(i);
            if (dialog != null && dialog.folder_id == 1) {
                archivedDialogIds.add(String.valueOf(dialog.id));
            }
        }

        final Context appContext = parent == null ? null : parent.getApplicationContext();
        databaseExecutor.execute(() -> {
            if (appContext == null) return;
            Folder42Database db = Folder42Database.getInstance(appContext);
            for (String archivedId : db.folder42Dao().getAllChatIds()) {
                if (archivedDialogIds.contains(archivedId)) {
                    try {
                        // Route cleanup through the archive manager so in-flight media
                        // copies finish before the chat's Folder 42 files are removed.
                        Folder42ArchiveManager.removeChatFromArchive(Long.parseLong(archivedId));
                    } catch (NumberFormatException error) {
                        org.telegram.messenger.FileLog.e(error);
                    }
                }
            }
            List<ArchivedChatEntity> result = db.folder42Dao().getChats();
            AndroidUtilities.runOnUIThread(() -> {
                if (adapter == null || fragmentView == null) return;
                chats.clear();
                if (result != null) chats.addAll(result);
                adapter.notifyDataSetChanged();
                if (emptyView != null) emptyView.setVisibility(chats.isEmpty() ? View.VISIBLE : View.GONE);
            });
        });
    }

    @Override
    public void onResume() {
        super.onResume();
        updateLocalizedUi();
        if (adapter != null) {
            // Retry interrupted media copies when Folder 42 is opened again.
            // This is a background, bounded recovery pass and does not block the UI.
            org.telegram.messenger.Folder42ArchiveManager.resumePendingMediaArchives(currentAccount);
            loadChats();
        }
    }

    @Override
    public void onFragmentDestroy() {
        if (languageObserverAdded) {
            NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.reloadInterface);
            languageObserverAdded = false;
        }
        super.onFragmentDestroy();
        databaseExecutor.shutdown();
        adapter = null;
    }

    private class ChatAdapter extends RecyclerView.Adapter<ChatHolder> {
        @Override
        public ChatHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            LinearLayout row = new LinearLayout(parent.getContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(10), AndroidUtilities.dp(16), AndroidUtilities.dp(10));
            FrameLayout avatarContainer = new FrameLayout(parent.getContext());
            BackupImageView avatar = new BackupImageView(parent.getContext());
            avatar.setRoundRadius(AndroidUtilities.dp(27));
            avatar.getImageReceiver().setCurrentAccount(currentAccount);
            avatarContainer.addView(avatar, LayoutHelper.createFrame(54, 54));
            TextView fallbackAvatar = new TextView(parent.getContext());
            fallbackAvatar.setGravity(Gravity.CENTER);
            fallbackAvatar.setTextColor(0xFFFFFFFF);
            fallbackAvatar.setTextSize(21);
            fallbackAvatar.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            GradientDrawable avatarBackground = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xFF6252B5, 0xFF8067D8});
            avatarBackground.setShape(GradientDrawable.OVAL);
            fallbackAvatar.setBackground(avatarBackground);
            avatarContainer.addView(fallbackAvatar, LayoutHelper.createFrame(54, 54));
            row.addView(avatarContainer, new LinearLayout.LayoutParams(AndroidUtilities.dp(54), AndroidUtilities.dp(54)));
            LinearLayout texts = new LinearLayout(parent.getContext());
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setGravity(Gravity.CENTER_VERTICAL);
            texts.setPadding(AndroidUtilities.dp(14), 0, 0, 0);
            TextView title = new TextView(parent.getContext());
            title.setTextSize(16);
            title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            texts.addView(title, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(24)));
            TextView subtitle = new TextView(parent.getContext());
            subtitle.setTextSize(13);
            subtitle.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            texts.addView(subtitle, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(22)));
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            View divider = new View(parent.getContext());
            divider.setBackgroundColor(Theme.getColor(Theme.key_divider));
            LinearLayout wrapper = new LinearLayout(parent.getContext());
            wrapper.setOrientation(LinearLayout.VERTICAL);
            wrapper.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            wrapper.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(1)));
            return new ChatHolder(wrapper, avatar, fallbackAvatar, title, subtitle);
        }

        @Override
        public void onBindViewHolder(ChatHolder holder, int position) {
            ArchivedChatEntity chat = chats.get(position);
            holder.title.setText(chat.title);
            holder.subtitle.setText(chat.chatType == 2
                    ? LocaleController.getString("Folder42ChannelSubtitle", R.string.Folder42ChannelSubtitle)
                    : chat.chatType == 1
                    ? LocaleController.getString("Folder42GroupSubtitle", R.string.Folder42GroupSubtitle)
                    : LocaleController.getString("Folder42PrivateSubtitle", R.string.Folder42PrivateSubtitle));
            String name = chat.title == null ? "?" : chat.title.trim();
            holder.fallbackAvatar.setText(name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(java.util.Locale.getDefault()));
            holder.fallbackAvatar.setVisibility(View.VISIBLE);
            long dialogId = 0;
            try { dialogId = Long.parseLong(chat.chatId); } catch (Exception ignore) { }
            AvatarDrawable avatarDrawable = new AvatarDrawable();
            if (dialogId > 0) {
                TLRPC.User user = getMessagesController().getUser(dialogId);
                if (user != null) {
                    avatarDrawable.setInfo(user);
                    holder.avatar.setForUserOrChat(user, avatarDrawable);
                    holder.fallbackAvatar.setVisibility(View.GONE);
                }
            } else if (dialogId < 0) {
                TLRPC.Chat telegramChat = getMessagesController().getChat(-dialogId);
                if (telegramChat != null) {
                    avatarDrawable.setInfo(telegramChat);
                    holder.avatar.setForUserOrChat(telegramChat, avatarDrawable);
                    holder.fallbackAvatar.setVisibility(View.GONE);
                }
            }
            holder.itemView.setOnClickListener(v -> presentFragment(new Folder42ChatActivity(chat.chatId, chat.title)));
            holder.itemView.setOnLongClickListener(v -> {
                Context context = getParentActivity();
                if (context == null) return true;
                new AlertDialog.Builder(context)
                        .setTitle(LocaleController.getString("Folder42RemoveChatTitle", R.string.Folder42RemoveChatTitle))
                        .setMessage(LocaleController.getString("Folder42RemoveChatMessage", R.string.Folder42RemoveChatMessage))
                        .setNegativeButton(LocaleController.getString("Folder42Cancel", R.string.Folder42Cancel), null)
                        .setPositiveButton(LocaleController.getString("Folder42Delete", R.string.Folder42Delete), (dialog, which) -> databaseExecutor.execute(() -> {
                            Folder42Database.getInstance(context).folder42Dao().removeChat(chat.chatId);
                            AndroidUtilities.runOnUIThread(Folder42Activity.this::loadChats);
                        })).show();
                return true;
            });
        }

        @Override
        public int getItemCount() {
            return chats.size();
        }
    }

    private static class ChatHolder extends RecyclerView.ViewHolder {
        final BackupImageView avatar;
        final TextView fallbackAvatar;
        final TextView title;
        final TextView subtitle;
        ChatHolder(View itemView, BackupImageView avatar, TextView fallbackAvatar, TextView title, TextView subtitle) {
            super(itemView);
            this.avatar = avatar;
            this.fallbackAvatar = fallbackAvatar;
            this.title = title;
            this.subtitle = subtitle;
        }
    }
}
