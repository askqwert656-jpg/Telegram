package org.telegram.ui;

import android.os.Build;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.webkit.MimeTypeMap;
import android.text.TextUtils;
import android.os.Handler;
import android.os.Looper;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.AudioManager;
import android.graphics.Color;
import android.app.AlertDialog;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.VideoView;
import android.widget.MediaController;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.core.content.FileProvider;

import com.example.tgarchive.database.ArchivedMessageEntity;
import com.example.tgarchive.database.Folder42Database;
import com.example.tgarchive.database.Folder42Dao;
import com.example.tgarchive.database.MessageEditEntity;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.Folder42ArchiveManager;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ProfileActivity;
import org.telegram.ui.Components.LayoutHelper;

import java.io.File;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Calendar;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Displays only messages belonging to the selected Folder 42 chat. */
public class Folder42ChatActivity extends BaseFragment implements NotificationCenter.NotificationCenterDelegate {
    private final String chatId;
    private final String chatTitle;
    private final long targetMessageId;
    private final ExecutorService databaseExecutor = Executors.newSingleThreadExecutor();
    private final ArrayList<ArchivedMessageEntity> messages = new ArrayList<>();
    private MessageAdapter adapter;
    private RecyclerView messageList;
    private TextView emptyView;
    private TextView eventsTab;
    private TextView fullCopyTab;
    private TextView profileButton;
    private boolean showingFullCopy;
    private boolean userSelectedTab;
    private boolean languageObserverAdded;
    private MediaPlayer audioPlayer;
    private AlertDialog activeVideoDialog;
    private String activeAudioPath;
    private MessageHolder activeAudioHolder;
    private boolean audioPrepared;
    private final Handler audioHandler = new Handler(Looper.getMainLooper());
    private final Runnable audioProgressUpdater = new Runnable() {
        @Override
        public void run() {
            if (audioPlayer == null || !audioPrepared || activeAudioHolder == null) return;
            try {
                int duration = Math.max(1, audioPlayer.getDuration());
                int position = Math.max(0, audioPlayer.getCurrentPosition());
                activeAudioHolder.audioSeek.setProgress((int) (position * 1000L / duration));
                activeAudioHolder.audioDuration.setText(formatAudioTime(position) + " / " + formatAudioTime(duration));
                if (audioPlayer.isPlaying()) {
                    audioHandler.postDelayed(this, 250);
                }
            } catch (Exception error) {
                audioHandler.removeCallbacks(this);
            }
        }
    };

    public Folder42ChatActivity(String chatId, String chatTitle) {
        this(chatId, chatTitle, 0);
    }

    public Folder42ChatActivity(String chatId, String chatTitle, long targetMessageId) {
        this.chatId = chatId;
        this.chatTitle = chatTitle;
        this.targetMessageId = targetMessageId;
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(chatTitle);
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == 1) {
                    saveAvailableConversationCopy();
                }
            }
        });
        ActionBarMenu menu = actionBar.createMenu();
        org.telegram.ui.ActionBar.ActionBarMenuItem saveCopyItem = menu.addItem(1, R.drawable.msg_add);
        saveCopyItem.setContentDescription(LocaleController.getString(
                "Folder42SaveAvailableCopyDescription", R.string.Folder42SaveAvailableCopyDescription));

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));

        LinearLayout tabs = new LinearLayout(context);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setGravity(Gravity.CENTER);
        eventsTab = new TextView(context);
        eventsTab.setText(LocaleController.getString("Folder42TabEvents", R.string.Folder42TabEvents));
        eventsTab.setGravity(Gravity.CENTER);
        eventsTab.setTextSize(13);
        eventsTab.setOnClickListener(v -> {
            userSelectedTab = true;
            showingFullCopy = false;
            updateTabs();
            loadMessages();
        });
        fullCopyTab = new TextView(context);
        fullCopyTab.setText(LocaleController.getString("Folder42TabFullCopy", R.string.Folder42TabFullCopy));
        fullCopyTab.setGravity(Gravity.CENTER);
        fullCopyTab.setTextSize(13);
        fullCopyTab.setOnClickListener(v -> {
            userSelectedTab = true;
            showingFullCopy = true;
            updateTabs();
            loadMessages();
        });
        tabs.addView(eventsTab, new LinearLayout.LayoutParams(0, AndroidUtilities.dp(44), 1));
        tabs.addView(fullCopyTab, new LinearLayout.LayoutParams(0, AndroidUtilities.dp(44), 1));
        root.addView(tabs, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 44, Gravity.TOP));
        updateTabs();

        profileButton = new TextView(context);
        profileButton.setText(LocaleController.getString(chatId.startsWith("-") ? "Folder42ChatInfoLink" : "Folder42ProfileLink", chatId.startsWith("-") ? R.string.Folder42ChatInfoLink : R.string.Folder42ProfileLink));
        profileButton.setTextSize(14);
        profileButton.setGravity(Gravity.CENTER_VERTICAL);
        profileButton.setPadding(AndroidUtilities.dp(16), 0, AndroidUtilities.dp(16), 0);
        profileButton.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        profileButton.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        profileButton.setClickable(true);
        profileButton.setOnClickListener(v -> {
            try {
                presentFragment(ProfileActivity.of(Long.parseLong(chatId)));
            } catch (Exception e) {
                android.widget.Toast.makeText(context, LocaleController.getString("Folder42ProfileOpenFailed", R.string.Folder42ProfileOpenFailed), android.widget.Toast.LENGTH_SHORT).show();
            }
        });
        root.addView(profileButton, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 40, Gravity.TOP, 0, 44, 0, 0));

        messageList = new RecyclerView(context);
        messageList.setLayoutManager(new LinearLayoutManager(context));
        adapter = new MessageAdapter();
        messageList.setAdapter(adapter);
        root.addView(messageList, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 84, 0, 0));

        emptyView = new TextView(context);
        emptyView.setText(LocaleController.getString("Folder42EmptyInitial", R.string.Folder42EmptyInitial));
        emptyView.setTextSize(14);
        emptyView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        emptyView.setGravity(Gravity.CENTER);
        root.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 44, 0, 0));
        emptyView.setVisibility(View.GONE);

        fragmentView = root;
        observeLanguageChanges();
        loadMessages();
        return fragmentView;
    }

    private void updateTabs() {
        if (eventsTab == null || fullCopyTab == null) return;
        int selected = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
        int normal = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
        eventsTab.setTextColor(showingFullCopy ? normal : selected);
        fullCopyTab.setTextColor(showingFullCopy ? selected : normal);
        eventsTab.setTypeface(null, showingFullCopy ? android.graphics.Typeface.NORMAL : android.graphics.Typeface.BOLD);
        fullCopyTab.setTypeface(null, showingFullCopy ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
    }

    private void loadMessages() {
        databaseExecutor.execute(() -> {
            Folder42Dao dao = Folder42Database.getInstance(getParentActivity()).folder42Dao();
            List<ArchivedMessageEntity> eventMessages = dao.getMessages(chatId);
            List<ArchivedMessageEntity> fullCopyMessages = dao.getFullMessages(chatId);
            // A full-chat deletion may leave one event marker (usually the last message)
            // while the real conversation is stored in the Full Copy tab. Show that copy
            // by default on first open so the archive cannot appear to contain one message.
            if (!userSelectedTab && !showingFullCopy &&
                    fullCopyMessages != null && fullCopyMessages.size() > 1 &&
                    (eventMessages == null || eventMessages.size() <= 1)) {
                showingFullCopy = true;
            }
            List<ArchivedMessageEntity> result = showingFullCopy ? fullCopyMessages : eventMessages;
            AndroidUtilities.runOnUIThread(() -> {
                updateTabs();
                if (adapter == null || fragmentView == null) return;
                messages.clear();
                if (result != null) messages.addAll(result);
                adapter.notifyDataSetChanged();
                if (emptyView != null) {
                    emptyView.setText(LocaleController.getString(showingFullCopy ? "Folder42EmptyFullCopy" : "Folder42EmptyEvents", showingFullCopy ? R.string.Folder42EmptyFullCopy : R.string.Folder42EmptyEvents));
                    emptyView.setVisibility(messages.isEmpty() ? View.VISIBLE : View.GONE);
                }
                if (targetMessageId != 0 && messageList != null) {
                    for (int i = 0; i < messages.size(); i++) {
                        if (messages.get(i).messageId == targetMessageId) {
                            final int targetPosition = i;
                            messageList.post(() -> messageList.scrollToPosition(targetPosition));
                            break;
                        }
                    }
                } else if (showingFullCopy && messageList != null && !messages.isEmpty()) {
                    // Full-copy history is ordered newest first; open at the latest message.
                    messageList.post(() -> {
                        if (messageList != null && adapter != null && adapter.getItemCount() > 0) {
                            messageList.scrollToPosition(0);
                        }
                    });
                }
            });
        });
    }

    private String getArchivedMediaPath(String metadata) {
        if (metadata == null) return null;
        String[] parts = metadata.split("\\|", 3);
        if (parts.length < 2) return null;
        String path = parts[1];
        if (TextUtils.isEmpty(path) || "not_downloaded".equals(path) ||
                "not_saved".equals(path) || "not_supported".equals(path) || "cleared".equals(path)) return null;
        File file = new File(path);
        return file.isFile() ? path : null;
    }

    private String getArchivedPreviewPath(String metadata) {
        if (metadata == null) return null;
        String[] parts = metadata.split("\\|", 3);
        String path = parts.length >= 3 ? parts[2] : null;
        if (TextUtils.isEmpty(path)) return getArchivedMediaPath(metadata);
        File file = new File(path);
        return file.isFile() ? path : getArchivedMediaPath(metadata);
    }

    private Bitmap decodeArchivedPreview(String path) {
        if (path == null) return null;
        String lower = path.toLowerCase();
        if (lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") ||
                lower.endsWith(".mov") || lower.endsWith(".3gp") || lower.endsWith(".m4v")) {
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(path);
                // Decode a bounded frame on Android 8.1+ instead of allocating the
                // video's full source resolution on memory-constrained devices.
                if (Build.VERSION.SDK_INT >= 27) {
                    return retriever.getScaledFrameAtTime(0,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 640, 640);
                }
                return retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            } catch (OutOfMemoryError error) {
                return null;
            } catch (Exception e) {
                return null;
            } finally {
                try { retriever.release(); } catch (Exception ignored) {}
            }
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        while (bounds.outWidth / sample > 640 || bounds.outHeight / sample > 640) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        try {
            return BitmapFactory.decodeFile(path, options);
        } catch (OutOfMemoryError error) {
            return null;
        }
    }

    private boolean isVideoMedia(String path) {
        if (path == null) return false;
        String lower = path.toLowerCase(java.util.Locale.US);
        return lower.endsWith(".mp4") || lower.endsWith(".mkv") ||
                lower.endsWith(".webm") || lower.endsWith(".mov") ||
                lower.endsWith(".3gp") || lower.endsWith(".m4v");
    }

    private boolean canPlayInlineVideo(String path) {
        if (path == null) return false;
        String lower = path.toLowerCase(java.util.Locale.US);
        // Android's built-in VideoView handles these common container formats
        // on a much wider range of devices than arbitrary desktop formats.
        return lower.endsWith(".mp4") || lower.endsWith(".3gp") ||
                lower.endsWith(".webm") || lower.endsWith(".m4v");
    }

    private void openArchivedMediaSmart(Context context, String path) {
        if (context == null || path == null) return;
        if (isVideoMedia(path)) {
            if (canPlayInlineVideo(path)) {
                openArchivedVideo(context, path);
            } else {
                openArchivedMedia(context, path);
            }
        } else {
            openArchivedMedia(context, path);
        }
    }

    private void openArchivedVideo(Context context, String path) {
        if (context == null || path == null || !new File(path).isFile()) return;
        dismissActiveVideoDialog();

        VideoView videoView = new VideoView(context);
        videoView.setBackgroundColor(Color.BLACK);
        videoView.setVideoPath(path);
        MediaController controls = new MediaController(context);
        controls.setAnchorView(videoView);
        videoView.setMediaController(controls);

        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(LocaleController.getString("Folder42PlayVideo", R.string.Folder42PlayVideo))
                .setView(videoView)
                .setPositiveButton(LocaleController.getString("Folder42Close", R.string.Folder42Close), null)
                .create();
        videoView.setOnPreparedListener(player -> videoView.start());
        videoView.setOnCompletionListener(player -> videoView.seekTo(0));
        videoView.setOnErrorListener((player, what, extra) -> {
            if (dialog.isShowing()) dialog.dismiss();
            android.widget.Toast.makeText(context,
                    LocaleController.getString("Folder42VideoFallback", R.string.Folder42VideoFallback),
                    android.widget.Toast.LENGTH_SHORT).show();
            openArchivedMedia(context, path);
            return true;
        });
        activeVideoDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (activeVideoDialog == dialog) activeVideoDialog = null;
            try {
                videoView.stopPlayback();
            } catch (Exception error) {
                FileLog.e(error);
            }
        });
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(300));
        }
    }

    private void dismissActiveVideoDialog() {
        AlertDialog dialog = activeVideoDialog;
        activeVideoDialog = null;
        if (dialog != null && dialog.isShowing()) {
            dialog.dismiss();
        }
    }

    private boolean isAudioMedia(String path) {
        if (path == null) return false;
        String lower = path.toLowerCase(java.util.Locale.US);
        return lower.endsWith(".ogg") || lower.endsWith(".oga") || lower.endsWith(".opus") ||
                lower.endsWith(".mp3") || lower.endsWith(".m4a") || lower.endsWith(".aac") ||
                lower.endsWith(".wav") || lower.endsWith(".amr") || lower.endsWith(".3gp") ||
                lower.endsWith(".flac");
    }

    private String formatAudioTime(int milliseconds) {
        return android.text.format.DateUtils.formatElapsedTime(Math.max(0, milliseconds) / 1000L);
    }

    private void releaseAudioPlayer(boolean resetUi) {
        audioHandler.removeCallbacks(audioProgressUpdater);
        MediaPlayer oldPlayer = audioPlayer;
        MessageHolder oldHolder = activeAudioHolder;
        audioPlayer = null;
        activeAudioPath = null;
        activeAudioHolder = null;
        audioPrepared = false;
        if (oldPlayer != null) {
            try {
                oldPlayer.setOnPreparedListener(null);
                oldPlayer.setOnCompletionListener(null);
                oldPlayer.setOnErrorListener(null);
                oldPlayer.reset();
                oldPlayer.release();
            } catch (Exception ignored) {
            }
        }
        if (resetUi && oldHolder != null) {
            oldHolder.audioPlayButton.setText("▶");
            oldHolder.audioPlayButton.setContentDescription(
                    LocaleController.getString("Folder42PlayAudio", R.string.Folder42PlayAudio));
            oldHolder.audioSeek.setProgress(0);
            oldHolder.audioDuration.setText("0:00");
        }
    }

    private void toggleArchivedAudio(String path, MessageHolder holder) {
        if (path == null || holder == null) return;
        if (path.equals(activeAudioPath) && audioPlayer != null) {
            if (!audioPrepared) return;
            try {
                if (audioPlayer.isPlaying()) {
                    audioPlayer.pause();
                    audioHandler.removeCallbacks(audioProgressUpdater);
                    holder.audioPlayButton.setText("▶");
                    holder.audioPlayButton.setContentDescription(
                            LocaleController.getString("Folder42PlayAudio", R.string.Folder42PlayAudio));
                } else {
                    audioPlayer.start();
                    audioHandler.post(audioProgressUpdater);
                    holder.audioPlayButton.setText("Ⅱ");
                    holder.audioPlayButton.setContentDescription(
                            LocaleController.getString("Folder42PauseAudio", R.string.Folder42PauseAudio));
                }
            } catch (Exception error) {
                FileLog.e(error);
                releaseAudioPlayer(true);
            }
            return;
        }

        releaseAudioPlayer(true);
        activeAudioPath = path;
        activeAudioHolder = holder;
        holder.audioPlayButton.setText("…");
        holder.audioSeek.setProgress(0);
        holder.audioDuration.setText(LocaleController.getString(
                "Folder42AudioPreparing", R.string.Folder42AudioPreparing));

        MediaPlayer player = new MediaPlayer();
        audioPlayer = player;
        try {
            player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            player.setDataSource(path);
            player.setOnPreparedListener(prepared -> {
                if (audioPlayer != prepared) {
                    prepared.release();
                    return;
                }
                audioPrepared = true;
                try {
                    holder.audioDuration.setText("0:00 / " + formatAudioTime(prepared.getDuration()));
                    holder.audioPlayButton.setText("Ⅱ");
                    holder.audioPlayButton.setContentDescription(
                            LocaleController.getString("Folder42PauseAudio", R.string.Folder42PauseAudio));
                    prepared.start();
                    audioHandler.post(audioProgressUpdater);
                } catch (Exception error) {
                    FileLog.e(error);
                    releaseAudioPlayer(true);
                }
            });
            player.setOnCompletionListener(completed -> {
                if (audioPlayer != completed) return;
                try {
                    completed.seekTo(0);
                } catch (Exception ignored) {
                }
                audioHandler.removeCallbacks(audioProgressUpdater);
                holder.audioSeek.setProgress(0);
                holder.audioDuration.setText("0:00 / " + formatAudioTime(completed.getDuration()));
                holder.audioPlayButton.setText("▶");
                holder.audioPlayButton.setContentDescription(
                        LocaleController.getString("Folder42PlayAudio", R.string.Folder42PlayAudio));
            });
            player.setOnErrorListener((failed, what, extra) -> {
                if (audioPlayer == failed) {
                    FileLog.e("Folder 42 audio playback error: " + what + "/" + extra);
                    releaseAudioPlayer(true);
                    Context context = getParentActivity();
                    if (context != null) {
                        android.widget.Toast.makeText(context,
                                LocaleController.getString("Folder42AudioError", R.string.Folder42AudioError),
                                android.widget.Toast.LENGTH_SHORT).show();
                    }
                }
                return true;
            });
            player.prepareAsync();
        } catch (Exception error) {
            FileLog.e(error);
            releaseAudioPlayer(true);
            Context context = getParentActivity();
            if (context != null) {
                android.widget.Toast.makeText(context,
                        LocaleController.getString("Folder42AudioError", R.string.Folder42AudioError),
                        android.widget.Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void openArchivedMedia(Context context, String path) {
        try {
            File file = new File(path);
            Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".provider", file);
            String extension = MimeTypeMap.getFileExtensionFromUrl(file.getName());
            String mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, mimeType == null ? "*/*" : mimeType);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(intent);
        } catch (Exception e) {
            android.widget.Toast.makeText(context, LocaleController.getString("Folder42AttachmentOpenFailed", R.string.Folder42AttachmentOpenFailed), android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void deleteArchivedMessage(ArchivedMessageEntity message) {
        databaseExecutor.execute(() -> {
            Folder42Database db = Folder42Database.getInstance(getParentActivity());
            db.runInTransaction(() -> {
                db.folder42Dao().removeEdits(message.recordId);
                db.folder42Dao().removeMessage(message.recordId);
            });
            Folder42ArchiveManager.deleteArchivedMediaIfUnused(message.mediaMetadata);
            AndroidUtilities.runOnUIThread(this::loadMessages);
        });
    }

    private void saveAvailableConversationCopy() {
        final long dialogId;
        try {
            dialogId = Long.parseLong(chatId);
        } catch (Exception error) {
            FileLog.e(error);
            return;
        }
        getMessagesStorage().getFolder42Conversation(dialogId, (localMessages, incomplete) -> {
            Context context = getParentActivity();
            if (context == null) return;
            if (localMessages == null || localMessages.isEmpty()) {
                android.widget.Toast.makeText(context,
                        LocaleController.getString("Folder42NoLocalMessages", R.string.Folder42NoLocalMessages),
                        android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            ArrayList<TLRPC.Message> copy = new ArrayList<>(localMessages);
            int chatType = DialogObject.isEncryptedDialog(dialogId) ? 3 : 0;
            if (dialogId < 0 && !DialogObject.isEncryptedDialog(dialogId)) {
                TLRPC.Chat chat = getMessagesController().getChat(-dialogId);
                if (chat != null) chatType = chat.broadcast ? 2 : 1;
            }
            Folder42ArchiveManager.saveFullConversation(currentAccount, dialogId, chatTitle,
                    chatType, copy, !incomplete, () -> {
                        showingFullCopy = true;
                        updateTabs();
                        loadMessages();
                        Context parent = getParentActivity();
                        if (parent != null) {
                            android.widget.Toast.makeText(parent,
                                    LocaleController.formatString(R.string.Folder42LocalCopySaved, copy.size()),
                                    android.widget.Toast.LENGTH_LONG).show();
                        }
                    });
        });
    }

    private void observeLanguageChanges() {
        if (!languageObserverAdded) {
            NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.reloadInterface);
            languageObserverAdded = true;
        }
    }

    private void updateLocalizedUi() {
        if (eventsTab != null) eventsTab.setText(LocaleController.getString("Folder42TabEvents", R.string.Folder42TabEvents));
        if (fullCopyTab != null) fullCopyTab.setText(LocaleController.getString("Folder42TabFullCopy", R.string.Folder42TabFullCopy));
        if (profileButton != null) {
            profileButton.setText(LocaleController.getString(chatId.startsWith("-") ? "Folder42ChatInfoLink" : "Folder42ProfileLink", chatId.startsWith("-") ? R.string.Folder42ChatInfoLink : R.string.Folder42ProfileLink));
        }
        if (emptyView != null) {
            emptyView.setText(LocaleController.getString(showingFullCopy ? "Folder42EmptyFullCopy" : "Folder42EmptyEvents", showingFullCopy ? R.string.Folder42EmptyFullCopy : R.string.Folder42EmptyEvents));
        }
        updateTabs();
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.reloadInterface) {
            updateLocalizedUi();
            loadMessages();
        }
    }

    private String getSenderLabel(long senderId) {
        long ownUserId = UserConfig.getInstance(currentAccount).clientUserId;
        if (senderId == ownUserId) {
            return LocaleController.getString("Folder42You", R.string.Folder42You);
        }
        if (senderId > 0) {
            TLRPC.User user = getMessagesController().getUser(senderId);
            if (user != null && user.username != null && !user.username.trim().isEmpty()) {
                return "@" + user.username;
            }
        } else if (senderId < 0) {
            TLRPC.Chat senderChat = getMessagesController().getChat(-senderId);
            if (senderChat != null && senderChat.username != null && !senderChat.username.trim().isEmpty()) {
                return "@" + senderChat.username;
            }
        }
        if (senderId == 0) {
            return LocaleController.getString("Folder42UnknownSender", R.string.Folder42UnknownSender);
        }
        return LocaleController.formatString(R.string.Folder42SenderId, Math.abs(senderId));
    }

    private boolean isTimedMedia(ArchivedMessageEntity message) {
        return message != null && message.mediaMetadata != null &&
                message.mediaMetadata.startsWith("TTL:");
    }

    private boolean isGeneratedAttachmentText(ArchivedMessageEntity message) {
        if (message == null || message.mediaMetadata == null || message.text == null) return false;
        return message.text.startsWith("Вложение: ") || message.text.startsWith("Attachment: ") || message.text.startsWith("Вкладення: ");
    }

    private String getLocalizedMessageText(ArchivedMessageEntity message) {
        if (message == null || message.text == null) return "";
        if (isGeneratedAttachmentText(message)) {
            int separator = message.text.indexOf(": ");
            return LocaleController.getString("Folder42AttachmentPrefix", R.string.Folder42AttachmentPrefix) + message.text.substring(separator + 2);
        }
        if ("Сообщение без текста".equals(message.text) || "Message without text".equals(message.text) || "Повідомлення без тексту".equals(message.text)) {
            return LocaleController.getString("Folder42MessageWithoutText", R.string.Folder42MessageWithoutText);
        }
        return message.text;
    }

    private void showMessageHistory(ArchivedMessageEntity message) {
        databaseExecutor.execute(() -> {
            List<MessageEditEntity> edits = Folder42Database.getInstance(getParentActivity()).folder42Dao().getEdits(message.recordId);
            AndroidUtilities.runOnUIThread(() -> {
                Context context = getParentActivity();
                if (context == null) return;
                StringBuilder history = new StringBuilder(LocaleController.getString("Folder42SavedText", R.string.Folder42SavedText)).append(getLocalizedMessageText(message));
                if (edits != null) {
                    for (MessageEditEntity edit : edits) {
                        history.append("\n\n").append(LocaleController.getString("Folder42EditedAt", R.string.Folder42EditedAt)).append(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(edit.editedAt))).append("\n").append(LocaleController.getString("Folder42Before", R.string.Folder42Before)).append(edit.previousText).append("\n").append(LocaleController.getString("Folder42After", R.string.Folder42After)).append(edit.newText);
                    }
                }
                if (message.archiveType == 1) {
                    String author = getSenderLabel(message.senderId);
                    String mediaPath = getArchivedMediaPath(message.mediaMetadata);
                    String details = LocaleController.getString("Folder42Sender", R.string.Folder42Sender) + author + "\n\n" + getLocalizedMessageText(message);
                    if (mediaPath != null) {
                        details += "\n\n" + LocaleController.getString("Folder42AttachmentSaved", R.string.Folder42AttachmentSaved);
                    } else if (message.mediaMetadata != null && message.mediaMetadata.contains("|cleared")) {
                        details += "\n\n" + LocaleController.getString("Folder42AttachmentCleared", R.string.Folder42AttachmentCleared);
                    } else if (message.mediaMetadata != null && message.mediaMetadata.contains("|not_downloaded")) {
                        details += "\n\n" + LocaleController.getString("Folder42AttachmentNotDownloaded", R.string.Folder42AttachmentNotDownloaded);
                    }
                    AlertDialog.Builder dialog = new AlertDialog.Builder(context)
                            .setTitle(LocaleController.getString("Folder42FullCopyTitle", R.string.Folder42FullCopyTitle))
                            .setMessage(details)
                            .setNegativeButton(LocaleController.getString("Folder42DeleteFromCopy", R.string.Folder42DeleteFromCopy), (d, which) -> deleteArchivedMessage(message))
                            .setPositiveButton(LocaleController.getString("Folder42Close", R.string.Folder42Close), null);
                    if (mediaPath != null) {
                        dialog.setNeutralButton(LocaleController.getString("Folder42OpenAttachment", R.string.Folder42OpenAttachment), (d, which) -> openArchivedMediaSmart(context, mediaPath));
                    }
                    dialog.show();
                    return;
                }
                if (message.deletedAt != null) {
                    history.append("\n\n").append(LocaleController.getString(
                            isTimedMedia(message) ? "Folder42MessageExpired" : "Folder42MessageDeleted",
                            isTimedMedia(message) ? R.string.Folder42MessageExpired : R.string.Folder42MessageDeleted));
                    String savedMediaPath = getArchivedMediaPath(message.mediaMetadata);
                    if (savedMediaPath != null) {
                        history.append("\n\n").append(LocaleController.getString(
                                "Folder42AttachmentSaved", R.string.Folder42AttachmentSaved));
                    }
                }
                new AlertDialog.Builder(context).setTitle(LocaleController.getString("Folder42MessageDossier", R.string.Folder42MessageDossier)).setMessage(history.toString())
                        .setNeutralButton(LocaleController.getString("Folder42DeleteFromArchive", R.string.Folder42DeleteFromArchive), (dialog, which) -> deleteArchivedMessage(message))
                        .setPositiveButton(LocaleController.getString("Folder42Close", R.string.Folder42Close), null).show();
            });
        });
    }
    @Override
    public void onResume() {
        super.onResume();
        updateLocalizedUi();
        if (adapter != null) {
            loadMessages();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        dismissActiveVideoDialog();
        if (audioPlayer != null && audioPrepared) {
            try {
                if (audioPlayer.isPlaying()) {
                    audioPlayer.pause();
                    audioHandler.removeCallbacks(audioProgressUpdater);
                    if (activeAudioHolder != null) {
                        activeAudioHolder.audioPlayButton.setText("▶");
                        activeAudioHolder.audioPlayButton.setContentDescription(
                                LocaleController.getString("Folder42PlayAudio", R.string.Folder42PlayAudio));
                    }
                }
            } catch (Exception error) {
                FileLog.e(error);
            }
        }
    }

    @Override
    public void onFragmentDestroy() {
        if (languageObserverAdded) {
            NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.reloadInterface);
            languageObserverAdded = false;
        }
        dismissActiveVideoDialog();
        super.onFragmentDestroy();
        releaseAudioPlayer(false);
        databaseExecutor.shutdown();
        adapter = null;
    }

    private long getMessageTimestamp(ArchivedMessageEntity message) {
        if (message == null) return 0;
        // Event rows are displayed by the time the edit/deletion happened,
        // not by the original message creation date. Full-history rows keep
        // their original Telegram timestamp.
        long timestamp = message.date;
        if (message.archiveType == 0) {
            if (message.deletedAt != null && message.deletedAt > 0) {
                timestamp = message.deletedAt;
            } else if (message.editedAt > 0) {
                timestamp = message.editedAt;
            }
        }
        if (timestamp <= 0) return 0;
        // Telegram message dates are Unix seconds; local event timestamps are milliseconds.
        return timestamp > 100000000000L ? timestamp : timestamp * 1000L;
    }

    private boolean isSameCalendarDay(long firstTimestamp, long secondTimestamp) {
        if (firstTimestamp <= 0 || secondTimestamp <= 0) {
            return firstTimestamp == secondTimestamp;
        }
        Calendar first = Calendar.getInstance();
        first.setTimeInMillis(firstTimestamp);
        Calendar second = Calendar.getInstance();
        second.setTimeInMillis(secondTimestamp);
        return first.get(Calendar.ERA) == second.get(Calendar.ERA)
                && first.get(Calendar.YEAR) == second.get(Calendar.YEAR)
                && first.get(Calendar.DAY_OF_YEAR) == second.get(Calendar.DAY_OF_YEAR);
    }

    private class MessageAdapter extends RecyclerView.Adapter<MessageHolder> {
        @Override
        public MessageHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            LinearLayout itemContainer = new LinearLayout(parent.getContext());
            itemContainer.setOrientation(LinearLayout.VERTICAL);
            itemContainer.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView dateHeader = new TextView(parent.getContext());
            dateHeader.setGravity(Gravity.CENTER);
            dateHeader.setTextSize(12);
            dateHeader.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            dateHeader.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(10),
                    AndroidUtilities.dp(12), AndroidUtilities.dp(5));
            itemContainer.addView(dateHeader, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout row = new LinearLayout(parent.getContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            row.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(3), AndroidUtilities.dp(8), AndroidUtilities.dp(3));
            itemContainer.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            int maxBubbleWidth = (int) (AndroidUtilities.displaySize.x * 0.82f);
            MaxWidthLinearLayout bubble = new MaxWidthLinearLayout(parent.getContext(), maxBubbleWidth);
            bubble.setOrientation(LinearLayout.VERTICAL);
            bubble.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(10), AndroidUtilities.dp(14), AndroidUtilities.dp(7));
            GradientDrawable bubbleBackground = new GradientDrawable();
            bubbleBackground.setColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            bubbleBackground.setCornerRadius(AndroidUtilities.dp(16));
            bubble.setBackground(bubbleBackground);

            TextView body = new TextView(parent.getContext());
            body.setSingleLine(false);
            body.setHorizontallyScrolling(false);
            body.setMaxWidth(Math.max(AndroidUtilities.dp(120), maxBubbleWidth - AndroidUtilities.dp(28)));
            body.setTextSize(15);
            body.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            bubble.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            FrameLayout previewContainer = new FrameLayout(parent.getContext());
            previewContainer.setVisibility(View.GONE);
            LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(180));
            previewParams.bottomMargin = AndroidUtilities.dp(4);
            bubble.addView(previewContainer, previewParams);

            ImageView preview = new ImageView(parent.getContext());
            preview.setScaleType(ImageView.ScaleType.CENTER_CROP);
            preview.setAdjustViewBounds(false);
            previewContainer.addView(preview, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            TextView videoPlayOverlay = new TextView(parent.getContext());
            videoPlayOverlay.setText("▶");
            videoPlayOverlay.setTextSize(28);
            videoPlayOverlay.setTextColor(Color.WHITE);
            videoPlayOverlay.setGravity(Gravity.CENTER);
            GradientDrawable playBackground = new GradientDrawable();
            playBackground.setShape(GradientDrawable.OVAL);
            playBackground.setColor(0x99000000);
            videoPlayOverlay.setBackground(playBackground);
            FrameLayout.LayoutParams videoOverlayParams = new FrameLayout.LayoutParams(
                    AndroidUtilities.dp(58), AndroidUtilities.dp(58), Gravity.CENTER);
            previewContainer.addView(videoPlayOverlay, videoOverlayParams);
            videoPlayOverlay.setVisibility(View.GONE);

            LinearLayout audioControls = new LinearLayout(parent.getContext());
            audioControls.setOrientation(LinearLayout.HORIZONTAL);
            audioControls.setGravity(Gravity.CENTER_VERTICAL);
            audioControls.setVisibility(View.GONE);
            LinearLayout.LayoutParams audioControlsParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(42));
            audioControlsParams.topMargin = AndroidUtilities.dp(4);
            bubble.addView(audioControls, audioControlsParams);

            TextView audioPlayButton = new TextView(parent.getContext());
            audioPlayButton.setText("▶");
            audioPlayButton.setTextSize(19);
            audioPlayButton.setGravity(Gravity.CENTER);
            audioPlayButton.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText));
            audioPlayButton.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector)));
            audioControls.addView(audioPlayButton,
                    new LinearLayout.LayoutParams(AndroidUtilities.dp(40), AndroidUtilities.dp(40)));

            SeekBar audioSeek = new SeekBar(parent.getContext());
            audioSeek.setMax(1000);
            LinearLayout.LayoutParams audioSeekParams = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            audioSeekParams.leftMargin = AndroidUtilities.dp(5);
            audioSeekParams.rightMargin = AndroidUtilities.dp(5);
            audioControls.addView(audioSeek, audioSeekParams);

            TextView audioDuration = new TextView(parent.getContext());
            audioDuration.setText("0:00");
            audioDuration.setTextSize(11);
            audioDuration.setSingleLine(true);
            audioDuration.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            audioControls.addView(audioDuration,
                    new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView media = new TextView(parent.getContext());
            media.setTextSize(13);
            media.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText));
            LinearLayout.LayoutParams mediaParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mediaParams.topMargin = AndroidUtilities.dp(5);
            bubble.addView(media, mediaParams);

            TextView meta = new TextView(parent.getContext());
            meta.setTextSize(11);
            meta.setGravity(Gravity.RIGHT);
            meta.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            LinearLayout.LayoutParams metaParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            metaParams.topMargin = AndroidUtilities.dp(4);
            bubble.addView(meta, metaParams);

            row.addView(bubble, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new MessageHolder(itemContainer, row, dateHeader, bubble, body, previewContainer, preview, videoPlayOverlay,
                    audioControls, audioPlayButton, audioSeek, audioDuration, media, meta);
        }

        @Override
        public void onBindViewHolder(MessageHolder holder, int position) {
            ArchivedMessageEntity message = messages.get(position);
            long messageTimestamp = getMessageTimestamp(message);
            boolean showDateHeader = position == 0 ||
                    !isSameCalendarDay(getMessageTimestamp(messages.get(position - 1)), messageTimestamp);
            if (messageTimestamp > 0) {
                holder.dateHeader.setText(DateFormat.getDateInstance(DateFormat.LONG)
                        .format(new Date(messageTimestamp)));
                holder.dateHeader.setVisibility(showDateHeader ? View.VISIBLE : View.GONE);
            } else {
                holder.dateHeader.setVisibility(View.GONE);
            }
            boolean outgoing = message.senderId == UserConfig.getInstance(currentAccount).clientUserId;
            holder.row.setGravity((outgoing ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL);
            boolean hasText = message.text != null && !message.text.trim().isEmpty() && !isGeneratedAttachmentText(message);
            holder.body.setText(hasText ? getLocalizedMessageText(message) : "");
            holder.body.setVisibility(hasText ? View.VISIBLE : View.GONE);
            String mediaPath = getArchivedMediaPath(message.mediaMetadata);
            String previewPath = getArchivedPreviewPath(message.mediaMetadata);
            holder.preview.setImageDrawable(null);
            holder.preview.setTag(previewPath);
            holder.previewContainer.setTag(mediaPath);
            holder.videoPlayOverlay.setVisibility(isVideoMedia(mediaPath) ? View.VISIBLE : View.GONE);
            holder.previewContainer.setOnClickListener(null);
            if (previewPath != null && (previewPath.matches("(?i).*\\.(jpg|jpeg|png|webp|gif|mp4|mkv|webm|mov|3gp|m4v)$"))) {
                holder.previewContainer.setVisibility(View.VISIBLE);
                holder.previewContainer.setContentDescription(LocaleController.getString(
                        isVideoMedia(mediaPath) ? "Folder42PlayVideo" : "Folder42OpenAttachment",
                        isVideoMedia(mediaPath) ? R.string.Folder42PlayVideo : R.string.Folder42OpenAttachment));
                if (mediaPath != null) {
                    holder.previewContainer.setOnClickListener(v -> {
                        if (mediaPath.equals(holder.previewContainer.getTag())) {
                            openArchivedMediaSmart(getParentActivity(), mediaPath);
                        }
                    });
                }
                try {
                    databaseExecutor.execute(() -> {
                        Bitmap bitmap = decodeArchivedPreview(previewPath);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (holder.preview != null && previewPath.equals(holder.preview.getTag())) {
                                if (bitmap != null) {
                                    holder.preview.setImageBitmap(bitmap);
                                } else {
                                    holder.previewContainer.setVisibility(View.GONE);
                                    holder.previewContainer.setOnClickListener(null);
                                }
                            } else if (bitmap != null) {
                                bitmap.recycle();
                            }
                        });
                    });
                } catch (Exception ignored) {
                    holder.previewContainer.setVisibility(View.GONE);
                    holder.previewContainer.setOnClickListener(null);
                }
            } else {
                holder.previewContainer.setVisibility(View.GONE);
                holder.previewContainer.setOnClickListener(null);
            }
            boolean audioMedia = mediaPath != null && isAudioMedia(mediaPath);
            holder.audioControls.setVisibility(audioMedia ? View.VISIBLE : View.GONE);
            holder.media.setOnClickListener(null);
            if (audioMedia) {
                boolean isActiveAudio = mediaPath.equals(activeAudioPath) && audioPlayer != null;
                if (isActiveAudio) {
                    holder.audioPlayButton.setText(audioPrepared && audioPlayer.isPlaying() ? "Ⅱ" :
                            (audioPrepared ? "▶" : "…"));
                    holder.audioDuration.setText(audioPrepared
                            ? formatAudioTime(audioPlayer.getCurrentPosition()) + " / " + formatAudioTime(audioPlayer.getDuration())
                            : LocaleController.getString("Folder42AudioPreparing", R.string.Folder42AudioPreparing));
                    holder.audioSeek.setProgress(audioPrepared && audioPlayer.getDuration() > 0
                            ? (int) (audioPlayer.getCurrentPosition() * 1000L / audioPlayer.getDuration()) : 0);
                } else {
                    holder.audioPlayButton.setText("▶");
                    holder.audioDuration.setText("0:00");
                    holder.audioSeek.setProgress(0);
                }
                boolean currentlyPlaying = isActiveAudio && audioPrepared && audioPlayer.isPlaying();
                holder.audioPlayButton.setContentDescription(LocaleController.getString(
                        currentlyPlaying ? "Folder42PauseAudio" : "Folder42PlayAudio",
                        currentlyPlaying ? R.string.Folder42PauseAudio : R.string.Folder42PlayAudio));
                holder.audioPlayButton.setOnClickListener(v -> toggleArchivedAudio(mediaPath, holder));
                holder.audioSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    @Override
                    public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    }

                    @Override
                    public void onStartTrackingTouch(SeekBar seekBar) {
                    }

                    @Override
                    public void onStopTrackingTouch(SeekBar seekBar) {
                        if (mediaPath.equals(activeAudioPath) && audioPlayer != null && audioPrepared) {
                            try {
                                int duration = audioPlayer.getDuration();
                                audioPlayer.seekTo((int) (duration * (seekBar.getProgress() / 1000.0f)));
                            } catch (Exception error) {
                                FileLog.e(error);
                            }
                        }
                    }
                });
                holder.media.setVisibility(View.GONE);
                holder.media.setText("");
            } else {
                holder.audioPlayButton.setOnClickListener(null);
                holder.audioSeek.setOnSeekBarChangeListener(null);
                holder.audioControls.setVisibility(View.GONE);
                if (mediaPath != null) {
                    holder.media.setText(LocaleController.getString("Folder42OpenAttachment", R.string.Folder42OpenAttachment));
                    holder.media.setVisibility(View.VISIBLE);
                    holder.media.setOnClickListener(v -> openArchivedMediaSmart(getParentActivity(), mediaPath));
                } else if (previewPath != null) {
                    holder.media.setText(LocaleController.getString("Folder42PreviewOnly", R.string.Folder42PreviewOnly));
                    holder.media.setVisibility(View.VISIBLE);
                } else if (message.mediaMetadata != null && message.mediaMetadata.contains("|cleared")) {
                    holder.media.setText(LocaleController.getString("Folder42AttachmentCleared", R.string.Folder42AttachmentCleared));
                    holder.media.setVisibility(View.VISIBLE);
                } else if (message.mediaMetadata != null && message.mediaMetadata.contains("|not_downloaded")) {
                    holder.media.setText(LocaleController.getString("Folder42AttachmentNotDownloaded", R.string.Folder42AttachmentNotDownloaded));
                    holder.media.setVisibility(View.VISIBLE);
                } else {
                    holder.media.setText("");
                    holder.media.setVisibility(View.GONE);
                }
            }
            String date = messageTimestamp > 0
                    ? DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(messageTimestamp))
                    : "";
            String state;
            if (message.archiveType == 1) {
                state = LocaleController.getString("Folder42FullCopyLabel", R.string.Folder42FullCopyLabel);
            } else {
                state = message.deletedAt != null
                        ? LocaleController.getString(isTimedMedia(message) ? "Folder42ExpiredLabel" : "Folder42DeletedLabel",
                                isTimedMedia(message) ? R.string.Folder42ExpiredLabel : R.string.Folder42DeletedLabel)
                        : (message.editedAt > 0 ? LocaleController.getString("Folder42EditedLabel", R.string.Folder42EditedLabel) : "");
            }
            holder.meta.setText(date + (state.isEmpty() ? "" : (date.isEmpty() ? "" : " · ") + state));
            holder.itemView.setOnClickListener(v -> showMessageHistory(message));
            holder.itemView.setOnLongClickListener(v -> {
                Context context = getParentActivity();
                if (context != null) new AlertDialog.Builder(context)
                        .setTitle(LocaleController.getString("Folder42DeleteRecordTitle", R.string.Folder42DeleteRecordTitle))
                        .setMessage(LocaleController.getString("Folder42DeleteRecordMessage", R.string.Folder42DeleteRecordMessage))
                        .setNegativeButton(LocaleController.getString("Folder42Cancel", R.string.Folder42Cancel), null)
                        .setPositiveButton(LocaleController.getString("Folder42Delete", R.string.Folder42Delete), (dialog, which) -> deleteArchivedMessage(message)).show();
                return true;
            });
        }

        @Override
        public void onViewRecycled(MessageHolder holder) {
            if (activeAudioHolder == holder) {
                releaseAudioPlayer(false);
            }
            super.onViewRecycled(holder);
        }

        @Override
        public int getItemCount() {
            return messages.size();
        }
    }

    private static class MaxWidthLinearLayout extends LinearLayout {
        private final int maxWidth;

        MaxWidthLinearLayout(Context context, int maxWidth) {
            super(context);
            this.maxWidth = maxWidth;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int availableWidth = MeasureSpec.getSize(widthMeasureSpec);
            int mode = MeasureSpec.getMode(widthMeasureSpec);
            if (mode == MeasureSpec.UNSPECIFIED || availableWidth > maxWidth) {
                widthMeasureSpec = MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }

    private static class MessageHolder extends RecyclerView.ViewHolder {
        final LinearLayout row;
        final TextView dateHeader;
        final LinearLayout bubble;
        final TextView body;
        final FrameLayout previewContainer;
        final ImageView preview;
        final TextView videoPlayOverlay;
        final LinearLayout audioControls;
        final TextView audioPlayButton;
        final SeekBar audioSeek;
        final TextView audioDuration;
        final TextView media;
        final TextView meta;
        MessageHolder(View itemView, LinearLayout row, TextView dateHeader, LinearLayout bubble,
                      TextView body, FrameLayout previewContainer, ImageView preview,
                      TextView videoPlayOverlay, LinearLayout audioControls,
                      TextView audioPlayButton, SeekBar audioSeek, TextView audioDuration,
                      TextView media, TextView meta) {
            super(itemView);
            this.row = row;
            this.dateHeader = dateHeader;
            this.bubble = bubble;
            this.body = body;
            this.previewContainer = previewContainer;
            this.preview = preview;
            this.videoPlayOverlay = videoPlayOverlay;
            this.audioControls = audioControls;
            this.audioPlayButton = audioPlayButton;
            this.audioSeek = audioSeek;
            this.audioDuration = audioDuration;
            this.media = media;
            this.meta = meta;
        }
    }
}
