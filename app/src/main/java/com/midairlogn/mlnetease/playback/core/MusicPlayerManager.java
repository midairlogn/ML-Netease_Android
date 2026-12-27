package com.midairlogn.mlnetease.playback.core;

import android.content.Context;
import android.net.Uri;
import android.media.MediaPlayer;
import android.media.audiofx.LoudnessEnhancer;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import com.midairlogn.mlnetease.local.media.LocalAudioMetadata;
import com.midairlogn.mlnetease.local.media.LocalAudioMetadataReader;
import com.midairlogn.mlnetease.R;
import com.midairlogn.mlnetease.network.NeteaseApi;
import com.midairlogn.mlnetease.settings.SettingsManager;
import com.midairlogn.mlnetease.shared.model.Song;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;

public class MusicPlayerManager {
    private static final String TAG = "MusicPlayerManager";

    public static final int MODE_ORDER = 0;
    public static final int MODE_LOOP_ONE = 1;
    public static final int MODE_LOOP_ALL = 2;
    public static final int MODE_SHUFFLE = 3;

    private static MusicPlayerManager instance;
    private MediaPlayer mediaPlayer;
    private boolean mediaPlayerNeedsRecreation = false;
    private volatile boolean mediaPlayerPrepared = false;
    private List<Song> playlist = new ArrayList<>();
    private int currentIndex = -1;
    private boolean isPaused = false;
    private volatile boolean isSwitchingSong = false;
    private volatile boolean playbackActive = false;
    private boolean lastNotifiedState = false;
    private volatile boolean forceNextPlaybackStateDispatch = false;
    private Context context;
    private Handler mainHandler = new Handler(Looper.getMainLooper());
    private NeteaseApi neteaseApi;
    private SettingsManager settingsManager;
    private int currentMode;
    private Random random = new Random();
    private int retryCount = 0;
    private static final int MAX_RETRY = 3;
    private static final long PROGRESS_UPDATE_INTERVAL_MS = 500L;
    private static final int MILLIBELS_PER_DECIBEL = 100;
    private static final float MAX_NORMALIZED_OUTPUT_PEAK = 0.98f;
    private static final float MAX_FALLBACK_POSITIVE_GAIN_DB = 3.0f;
    private static final float MIN_ALLOWED_GAIN_DB = -20.0f;
    private static final float MAX_ALLOWED_GAIN_DB = 6.0f;
    private static final float MIN_EFFECTIVE_GAIN_DB = 0.1f;
    private static final long APP_VOLUME_RAMP_DURATION_MS = 180L;
    private static final long APP_VOLUME_RAMP_STEP_MS = 16L;
    private static final long LOUDNESS_RAMP_DURATION_MS = 220L;
    private static final long LOUDNESS_RAMP_STEP_MS = 16L;
    private int resumePosition = 0;
    private boolean seekPending = false;
    private boolean mediaSeekInFlight = false;
    private int issuedSeekPosition = 0;
    private boolean keepResumePositionForNextPrepare = false;
    private boolean playWhenPrepared = false;
    private boolean snapshotRestoredPendingMedia = false;
    private boolean restoredWasPlaying = false;
    private boolean isCompletionListenerEnabled = false;
    private final AtomicLong playRequestIdGenerator = new AtomicLong(0);
    private volatile long activePlayRequestId = 0;
    private volatile NeteaseApi.CancelableRequest activeFullInfoRequest = NeteaseApi.CancelableRequest.NONE;
    private LoudnessEnhancer loudnessEnhancer;
    private int loudnessEnhancerAudioSessionId = -1;
    private float pendingLoudnessGainDb = 0f;
    private boolean hasPendingLoudnessNormalization = false;
    private float currentLoudnessGainDb = 0f;
    private Runnable loudnessRampRunnable;
    private float currentAppVolumeScalar = 1f;
    private Runnable appVolumeRampRunnable;
    private static final class NormalizationMetadata {
        final boolean hasGain;
        final float gainDb;
        final boolean hasPeak;
        final float peak;
        final String source;

        NormalizationMetadata(boolean hasGain, float gainDb, boolean hasPeak, float peak, String source) {
            this.hasGain = hasGain;
            this.gainDb = gainDb;
            this.hasPeak = hasPeak;
            this.peak = peak;
            this.source = source;
        }
    }

    private volatile boolean isAutoSkipping = false;
    private int continuousSkipCount = 0;
    private Runnable pendingSongNotifyRunnable;
    private static final int NOTIFY_DEBOUNCE_MS = 500;

    // Callbacks. CopyOnWriteArrayList: listeners may be added/removed while a
    // notification dispatch is iterating the list on the main thread.
    private List<OnSongChangedListener> songChangedListeners = new CopyOnWriteArrayList<>();
    private List<OnPlaybackStateChangedListener> playbackStateChangedListeners = new CopyOnWriteArrayList<>();
    private List<OnPlaybackBufferingListener> playbackBufferingListeners = new CopyOnWriteArrayList<>();
    private List<OnPlaylistChangedListener> playlistChangedListeners = new CopyOnWriteArrayList<>();
    private List<OnPlaybackModeChangedListener> playbackModeChangedListeners = new CopyOnWriteArrayList<>();
    private List<OnFullInfoAvailableListener> fullInfoAvailableListeners = new CopyOnWriteArrayList<>();
    private List<OnSeekListener> seekListeners = new CopyOnWriteArrayList<>();
    private List<OnProgressUpdateListener> progressUpdateListeners = new CopyOnWriteArrayList<>();
    private List<OnSongCompletionListener> songCompletionListeners = new CopyOnWriteArrayList<>();
    private List<OnPlaybackActionListener> playbackActionListeners = new CopyOnWriteArrayList<>();
    private boolean isProgressDispatcherRunning = false;
    private final Runnable progressUpdateRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isProgressDispatcherRunning) {
                return;
            }

            notifyProgressUpdate(getCurrentPosition(), getDuration());

            if (shouldRunProgressDispatcher()) {
                mainHandler.postDelayed(this, PROGRESS_UPDATE_INTERVAL_MS);
            } else {
                stopProgressDispatcher();
            }
        }
    };

    // Current extended info
    private String currentLyric = "";
    private String currentTLyric = "";

    public interface OnSongChangedListener {
        void onSongChanged(Song song);
    }

    public interface OnPlaybackStateChangedListener {
        void onPlaybackStateChanged(boolean isPlaying);
    }

    public interface OnPlaybackBufferingListener {
        void onPlaybackBuffering();
    }

    public interface OnPlaylistChangedListener {
        void onPlaylistChanged(List<Song> playlist);
    }

    public interface OnPlaybackModeChangedListener {
        void onPlaybackModeChanged(int mode);
    }

    public interface OnFullInfoAvailableListener {
        void onFullInfoAvailable(Song song);
    }

    public interface OnSeekListener {
        void onSeek(int msec);
    }

    public interface OnProgressUpdateListener {
        void onProgressUpdate(int current, int total);
    }

    public interface OnSongCompletionListener {
        boolean onSongCompleted(Song song, int completedIndex);
    }

    public interface OnPlaybackActionListener {
        void onPlaybackAction(boolean userInitiated, String action);
    }

    public static final String PLAYBACK_ACTION_PLAY = "play";
    public static final String PLAYBACK_ACTION_PAUSE = "pause";
    public static final String PLAYBACK_ACTION_RESUME = "resume";
    public static final String PLAYBACK_ACTION_NEXT = "next";
    public static final String PLAYBACK_ACTION_PREVIOUS = "previous";

    private MusicPlayerManager(Context context) {
        this.context = context.getApplicationContext();
        this.settingsManager = new SettingsManager(this.context);
        this.neteaseApi = new NeteaseApi(this.context, settingsManager);
        this.currentMode = settingsManager.getPlayMode();
        mediaPlayer = createMediaPlayer();
        setAppVolume(settingsManager.getAppVolume());
    }

    private MediaPlayer createMediaPlayer() {
        MediaPlayer player = new MediaPlayer();
        // Hold a partial wake lock during playback so the CPU does not doze while
        // streaming with the screen off; MediaPlayer acquires/releases it around
        // start/pause/stop automatically.
        player.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK);
        android.media.AudioAttributes audioAttributes = new android.media.AudioAttributes.Builder()
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .build();
        player.setAudioAttributes(audioAttributes);

        player.setOnSeekCompleteListener(mp -> {
            if (mp != mediaPlayer) {
                return;
            }
            if (!mediaSeekInFlight) {
                return;
            }
            mediaSeekInFlight = false;
            if (!seekPending) {
                return;
            }
            if (resumePosition != issuedSeekPosition) {
                issuePendingMediaSeek(mp);
                return;
            }
            seekPending = false;
            resumePosition = 0;
            notifyProgressUpdate(getCurrentPosition(), getDuration());
            persistPlaybackStateSnapshot();
        });

        player.setOnCompletionListener(mp -> {
            if (mp != mediaPlayer) {
                return;
            }
            playbackActive = false;
            if (isCompletionListenerEnabled) {
                playWhenPrepared = false;
                isPaused = true;
                Song completedSong = getCurrentSong();
                int completedIndex = currentIndex;
                if (!notifySongCompleted(completedSong, completedIndex)) {
                    playNext(false, false);
                } else {
                    notifyPlaybackStateChanged(false);
                    persistPlaybackStateSnapshot();
                }
            }
        });
        return player;
    }

    private MediaPlayer resetMediaPlayerForNewSource() {
        mediaPlayerPrepared = false;
        if (!mediaPlayerNeedsRecreation) {
            try {
                mediaPlayer.reset();
                return mediaPlayer;
            } catch (RuntimeException ignored) {
                mediaPlayerNeedsRecreation = true;
            }
        }

        cancelAppVolumeRamp();
        releaseLoudnessEnhancer();
        MediaPlayer oldPlayer = mediaPlayer;
        mediaPlayer = createMediaPlayer();
        mediaPlayerNeedsRecreation = false;
        try {
            oldPlayer.release();
        } catch (RuntimeException ignored) {
        }
        applyAppVolumeScalar(volumePercentToScalar(settingsManager.getAppVolume()));
        return mediaPlayer;
    }

    public static MusicPlayerManager getInstance(Context context) {
        if (instance == null) {
            instance = new MusicPlayerManager(context);
            instance.restorePlaybackSnapshotIfNeeded();
        }
        return instance;
    }

    public void restorePlaybackSnapshotIfNeeded() {
        if (!playlist.isEmpty()) {
            return;
        }
        SettingsManager.PlaybackSnapshot snapshot = settingsManager.getPlaybackSnapshot();
        if (snapshot.songs.isEmpty()) {
            return;
        }
        playlist = new ArrayList<>(snapshot.songs);
        currentIndex = snapshot.currentIndex;
        if (currentIndex < -1) {
            currentIndex = -1;
        }
        if (currentIndex >= playlist.size()) {
            currentIndex = playlist.isEmpty() ? -1 : 0;
        }
        resumePosition = Math.max(0, snapshot.positionMs);
        seekPending = resumePosition > 0;
        mediaSeekInFlight = false;
        issuedSeekPosition = 0;
        isPaused = true;
        playbackActive = false;
        playWhenPrepared = false;
        snapshotRestoredPendingMedia = currentIndex >= 0;
        restoredWasPlaying = snapshot.wasPlaying;
        keepResumePositionForNextPrepare = false;

        notifyPlaylistChanged();
        Song song = getCurrentSong();
        if (song != null) {
            notifySongChanged(song);
            int duration = song.durationMs > 0 ? (int) song.durationMs : 0;
            notifyProgressUpdate(resumePosition, duration);
            notifyPlaybackStateChanged(false);
        }
    }

    public boolean hasRestoredPlaybackPendingMedia() {
        return snapshotRestoredPendingMedia && currentIndex >= 0 && currentIndex < playlist.size();
    }

    public boolean shouldAutoPlayRestoredSnapshot() {
        return hasRestoredPlaybackPendingMedia() && restoredWasPlaying;
    }

    public void prepareRestoredMediaIfNeeded(boolean autoPlay) {
        if (!hasRestoredPlaybackPendingMedia()) {
            return;
        }
        snapshotRestoredPendingMedia = false;
        keepResumePositionForNextPrepare = true;
        playWhenPrepared = autoPlay;
        isAutoSkipping = false;
        continuousSkipCount = 0;
        play(currentIndex, false);
    }

    /**
     * If restored media is preparing to stay paused, switch to auto-start when ready.
     * Used when a headset/media PLAY arrives during cold-start restore prepare.
     */
    public void promotePendingPrepareToPlay() {
        if (!isMediaPrepareInFlight()) {
            return;
        }
        playWhenPrepared = true;
        isPaused = false;
        persistPlaybackStateSnapshot();
    }

    /** True while play()/prepareAsync is in flight for the current track. */
    public boolean isMediaPrepareInFlight() {
        return isSwitchingSong && !playbackActive;
    }

    public boolean hasPendingPlaybackRequest() {
        return playWhenPrepared
                && !playbackActive
                && currentIndex >= 0
                && currentIndex < playlist.size();
    }

    public void checkpointPlaybackState() {
        persistPlaybackStateSnapshot();
    }

    private void persistPlaybackQueueSnapshot() {
        if (playlist.isEmpty()) {
            settingsManager.clearPlaybackSnapshot();
            return;
        }
        settingsManager.setPlaybackQueueSnapshot(
                playlist,
                currentIndex,
                resolvePositionForSnapshot(),
                playbackActive || playWhenPrepared
        );
    }

    private void persistPlaybackStateSnapshot() {
        if (playlist.isEmpty()) {
            settingsManager.clearPlaybackSnapshot();
            return;
        }
        settingsManager.setPlaybackStateSnapshot(
                currentIndex,
                resolvePositionForSnapshot(),
                playbackActive || playWhenPrepared
        );
    }

    private int resolvePositionForSnapshot() {
        if (isSwitchingSong || seekPending) {
            return Math.max(0, resumePosition);
        }
        return getCurrentPosition();
    }

    private boolean issuePendingMediaSeek(MediaPlayer player) {
        if (!seekPending || mediaSeekInFlight || !mediaPlayerPrepared || player != mediaPlayer) {
            return false;
        }
        issuedSeekPosition = Math.max(0, resumePosition);
        try {
            mediaSeekInFlight = true;
            player.seekTo(issuedSeekPosition);
            return true;
        } catch (Exception ignored) {
            mediaSeekInFlight = false;
            return false;
        }
    }

    /**
     * Clears the whole queue and fully stops playback: the media player is stopped
     * and reset, every in-flight play request is invalidated so late callbacks
     * become no-ops, and listeners are told the queue, the playing state, and the
     * current song are all gone. Used by the playlist sheet's clear action and
     * whenever a queue mutation leaves it empty.
     */
    public void clearPlaylist() {
        // Invalidate any in-flight play request first, so a stale full-info response,
        // prepare callback, error, or retry/auto-skip timer is ignored afterwards.
        cancelActiveFullInfoRequest();
        activePlayRequestId = playRequestIdGenerator.incrementAndGet();
        if (pendingSongNotifyRunnable != null) {
            mainHandler.removeCallbacks(pendingSongNotifyRunnable);
            pendingSongNotifyRunnable = null;
        }

        try {
            if (playbackActive) {
                mediaPlayer.stop();
            }
            mediaPlayer.reset();
        } catch (Exception e) {
            Log.w(TAG, "clearPlaylist: mediaPlayer reset failed", e);
        }
        playbackActive = false;
        mediaPlayerPrepared = false;
        isSwitchingSong = false;
        isAutoSkipping = false;
        continuousSkipCount = 0;
        retryCount = 0;
        isPaused = true;
        playWhenPrepared = false;
        isCompletionListenerEnabled = false;
        cancelAppVolumeRamp();
        clearLoudnessNormalization();
        currentLyric = "";
        currentTLyric = "";

        // A fresh list instead of clear(): the playlist sheet adapter holds the old
        // list reference until it is notified, and RecyclerView rebinds against it.
        playlist = new ArrayList<>();
        currentIndex = -1;
        resumePosition = 0;
        seekPending = false;
        mediaSeekInFlight = false;
        issuedSeekPosition = 0;
        snapshotRestoredPendingMedia = false;
        restoredWasPlaying = false;
        keepResumePositionForNextPrepare = false;
        persistPlaybackQueueSnapshot();

        // Notify: the queue change first (the sheet collapses, and MusicService
        // drops to its idle placeholder), then the stopped state (forced so idle
        // listeners also see it), then the gone song (mini player hides, full
        // player closes, placeholder metadata is published).
        updateProgressDispatcherState();
        notifyProgressUpdate(0, 0);
        forceNextPlaybackStateDispatch = true;
        notifyPlaylistChanged();
        notifyPlaybackStateChanged(false);
        notifySongChanged(null);
    }

    public void setPlaylist(List<Song> songs) {
        if (songs == null || songs.isEmpty()) {
            clearPlaylist();
            return;
        }
        this.playlist = new ArrayList<>(songs);
        this.currentIndex = -1; // Reset current index since playlist changed
        resumePosition = 0;
        seekPending = false;
        mediaSeekInFlight = false;
        issuedSeekPosition = 0;
        snapshotRestoredPendingMedia = false;
        restoredWasPlaying = false;
        keepResumePositionForNextPrepare = false;
        playWhenPrepared = false;
        persistPlaybackQueueSnapshot();
        notifyPlaylistChanged();
    }

    public List<Song> getPlaylist() {
        return playlist;
    }

    public void setPlaybackMode(int mode) {
        this.currentMode = mode;
        settingsManager.setPlayMode(mode);
        notifyPlaybackModeChanged(mode);
    }

    public void reloadPlaybackModeFromSettings() {
        currentMode = settingsManager.getPlayMode();
        notifyPlaybackModeChanged(currentMode);
    }

    public void togglePlaybackMode() {
        int nextMode;
        switch (currentMode) {
            case MODE_ORDER: nextMode = MODE_LOOP_ALL; break;
            case MODE_LOOP_ALL: nextMode = MODE_LOOP_ONE; break;
            case MODE_LOOP_ONE: nextMode = MODE_SHUFFLE; break;
            case MODE_SHUFFLE: nextMode = MODE_ORDER; break;
            default: nextMode = MODE_ORDER; break;
        }
        setPlaybackMode(nextMode);
    }

    public int getPlaybackMode() {
        return currentMode;
    }

    public int getCurrentIndex() {
        return currentIndex;
    }

    public void addToPlaylist(Song song) {
        playlist.add(song);
        persistPlaybackQueueSnapshot();
        notifyPlaylistChanged();
    }

    public void addPlaylistAndPlayFirstNew(List<Song> songs) {
        if (songs == null || songs.isEmpty()) return;

        Map<String, Integer> idMap = new HashMap<>();
        for (int i = 0; i < playlist.size(); i++) {
            idMap.put(playlist.get(i).id, i);
        }

        int firstSongIndex = -1;
        boolean playlistChanged = false;

        for (int i = 0; i < songs.size(); i++) {
            Song song = songs.get(i);
            Integer existingIndex = idMap.get(song.id);

            if (existingIndex == null) {
                playlist.add(song);
                int newIndex = playlist.size() - 1;
                idMap.put(song.id, newIndex);
                playlistChanged = true;

                if (i == 0) {
                    firstSongIndex = newIndex;
                }
            } else if (i == 0) {
                firstSongIndex = existingIndex;
            }
        }

        if (playlistChanged) {
            persistPlaybackQueueSnapshot();
            notifyPlaylistChanged();
        }

        if (firstSongIndex != -1) {
            play(firstSongIndex);
        }
    }

    public void addOrPlaySong(Song song) {
        // Check if song already exists in playlist
        for (int i = 0; i < playlist.size(); i++) {
            if (playlist.get(i).id.equals(song.id)) {
                play(i);
                return;
            }
        }
        // If not found, add to end and play
        addToPlaylist(song);
        play(playlist.size() - 1);
    }

    public void removeFromPlaylist(int index) {
        if (index < 0 || index >= playlist.size()) return;

        playlist.remove(index);

        if (playlist.isEmpty()) {
            // The queue just emptied: full stop, same as clearing the playlist
            // (clearPlaylist persists the cleared snapshot and notifies listeners).
            clearPlaylist();
            return;
        }

        if (index < currentIndex) {
            currentIndex--;
        } else if (index == currentIndex) {
            // Removed currently playing song
            // Play next or previous depending on availability
            if (currentIndex >= playlist.size()) {
                currentIndex = 0; // Wrap to start if was last
            }
            play(currentIndex);
        }
        persistPlaybackQueueSnapshot();
        notifyPlaylistChanged();
    }

    public void moveInPlaylist(int from, int to) {
        if (from < 0 || from >= playlist.size() || to < 0 || to >= playlist.size()) return;

        // Track current song
        Song currentSong = null;
        if (currentIndex >= 0 && currentIndex < playlist.size()) {
            currentSong = playlist.get(currentIndex);
        }

        if (from < to) {
            for (int i = from; i < to; i++) {
                Collections.swap(playlist, i, i + 1);
            }
        } else {
            for (int i = from; i > to; i--) {
                Collections.swap(playlist, i, i - 1);
            }
        }

        // Update currentIndex
        if (currentSong != null) {
            currentIndex = playlist.indexOf(currentSong);
        }
        persistPlaybackQueueSnapshot();
        notifyPlaylistChanged();
    }


    public void play(int index) {
        if (index < 0 || index >= playlist.size()) {
            return;
        }
        notifyPlaybackAction(true, PLAYBACK_ACTION_PLAY);
        isAutoSkipping = false;
        continuousSkipCount = 0;
        playWhenPrepared = true;
        if (pendingSongNotifyRunnable != null) {
            mainHandler.removeCallbacks(pendingSongNotifyRunnable);
            pendingSongNotifyRunnable = null;
        }
        play(index, false);
    }

    private static final int RETRY_DELAY_MS = 2000;
    private static final int AUTO_SKIP_DELAY_MS = 1000;

    public void replacePlaylistAndPlay(List<Song> songs, int startIndex) {
        if (songs == null || songs.isEmpty()) {
            clearPlaylist();
            return;
        }
        this.playlist = new ArrayList<>(songs);
        this.currentIndex = -1;
        persistPlaybackQueueSnapshot();
        notifyPlaylistChanged();
        play(Math.max(0, Math.min(startIndex, this.playlist.size() - 1)));
    }

    private void handlePlaybackFailure(int index, long requestId, String reason) {
        if (requestId != activePlayRequestId || currentIndex != index) return;

        Log.e(TAG, "Playback failure: " + reason + " for index " + index);

        if (retryCount < MAX_RETRY) {
            retryCount++;
            Log.d(TAG, "Retrying playback in " + RETRY_DELAY_MS + "ms... Attempt " + retryCount);
            // Delay retry to prevent rapid loops (especially when internet is down)
            mainHandler.postDelayed(() -> {
                if (requestId == activePlayRequestId && currentIndex == index) {
                    play(currentIndex, true);
                }
            }, RETRY_DELAY_MS);
        } else {
            Log.e(TAG, "MAX_RETRY reached. Auto skipping in " + AUTO_SKIP_DELAY_MS + "ms...");
            isAutoSkipping = true;
            continuousSkipCount++;

            if (continuousSkipCount < playlist.size()) {
                mainHandler.postDelayed(() -> {
                    if (requestId == activePlayRequestId && currentIndex == index) {
                        playNext(true, false);
                    }
                }, AUTO_SKIP_DELAY_MS);
            } else {
                Log.e(TAG, "No playable songs found in the entire playlist.");
                isAutoSkipping = false;
                continuousSkipCount = 0;
                isSwitchingSong = false;
                playWhenPrepared = false;
                isPaused = true;
                notifyPlaybackStateChanged(false);
                persistPlaybackStateSnapshot();
            }
        }
    }

    private void play(int index, boolean isRetry) {
        if (index < 0 || index >= playlist.size()) return;

        final long requestId = playRequestIdGenerator.incrementAndGet();
        activePlayRequestId = requestId;
        notifyPlaybackBuffering();
        cancelActiveFullInfoRequest();
        forceNextPlaybackStateDispatch = true;

        boolean preserveResumePosition = keepResumePositionForNextPrepare && resumePosition > 0;
        if (!isRetry) {
            // Cancel any pending post-restore media prepare once an intentional play starts.
            snapshotRestoredPendingMedia = false;
            retryCount = 0;
            if (!keepResumePositionForNextPrepare) {
                resumePosition = 0;
                seekPending = false;
                mediaSeekInFlight = false;
            }
            keepResumePositionForNextPrepare = false;
        }

        boolean wasPlaying = playbackActive;
        int previousIndex = currentIndex;
        Song previousSong = previousIndex >= 0 && previousIndex < playlist.size()
                ? playlist.get(previousIndex)
                : null;
        boolean isNewSong = (index != previousIndex);
        currentIndex = index;
        // Mark switching before snapshot write so we persist the new index with the
        // new track position (0 / restore offset), not the previous track's offset.
        isSwitchingSong = true;
        if (!preserveResumePosition && !isRetry) {
            resumePosition = 0;
            seekPending = false;
            mediaSeekInFlight = false;
        }
        persistPlaybackStateSnapshot();
        updateProgressDispatcherState();
        // Temporarily disable completion listener to prevent race conditions during song loading/switching
        isCompletionListenerEnabled = false;

        if (isNewSong) {
            // Stop previous playback to prevent onCompletion events from firing for the old song
            // while we are loading the new one. This prevents race conditions where the old song
            // finishes and triggers playNext() -> play(index+1).
            try {
                if (playbackActive) {
                    mediaPlayer.stop();
                }
                playbackActive = false;
                mediaPlayerPrepared = false;
                mediaPlayer.reset();
            } catch (Exception e) {
                playbackActive = false;
                mediaPlayerPrepared = false;
                Log.w(TAG, "mediaPlayer reset failed", e);
            }
            // Release large mutable data from the previous song to allow GC.
            // These fields are repopulated by getSongFullInfo or local metadata read.
            Song nextSong = playlist.get(index);
            if (previousSong != null && previousSong != nextSong) {
                previousSong.embeddedPicture = null;
                previousSong.lyric = null;
                previousSong.translatedLyric = null;
            }
        }

        Song song = playlist.get(index);

        // Notify change immediately ONLY if it's a new song and not a retry.
        // During retries or auto-skips, we've already notified the change (or it's debounced).
        if (!isRetry && !isAutoSkipping) {
            notifySongChanged(song);
            if (preserveResumePosition) {
                int duration = song.durationMs > 0 ? (int) song.durationMs : 0;
                notifyProgressUpdate(resumePosition, duration);
            } else {
                notifyProgressUpdate(0, 0);
            }
        }

        if (wasPlaying) {
            // Emit one stable pause/loading transition at switch start.
            notifyPlaybackStateChanged(false);
        }
        currentLyric = context.getString(R.string.hint_loading);
        currentTLyric = "";

        if (song.isLocal()) {
            playLocalSong(song, index, requestId);
            return;
        }

        // Fetch full info
        activeFullInfoRequest = neteaseApi.getSongFullInfo(song.id, new NeteaseApi.ApiCallback() {
            @Override
            public void onSuccess(String result) {
                // Ignore stale callback from previous play request.
                if (requestId != activePlayRequestId || currentIndex != index) return;
                if (activeFullInfoRequest != null && activeFullInfoRequest.isCanceled()) {
                    return;
                }
                activeFullInfoRequest = NeteaseApi.CancelableRequest.NONE;

                try {
                    JSONObject root = new JSONObject(result);
                    if (root.getInt("status") == 200) {
                        String url = root.optString("url", "");
                        currentLyric = root.optString("lyric", "");
                        currentTLyric = root.optString("tlyric", "");
                        boolean hasGain = root.has("gain") && !root.isNull("gain");
                        boolean hasPeak = root.has("peak") && !root.isNull("peak");
                        boolean hasClosedGain = root.has("closedGain") && !root.isNull("closedGain");
                        boolean hasClosedPeak = root.has("closedPeak") && !root.isNull("closedPeak");

                        // Update Song object with better info if available
                        song.picUrl = root.optString("pic", song.picUrl);
                        song.name = root.optString("name", song.name);
                        song.artists = root.optString("ar_name", song.artists);
                        song.album = root.optString("al_name", song.album);
                        song.hasLoudnessNormalization = hasClosedGain || hasGain;
                        song.gainDb = hasGain ? (float) root.optDouble("gain", 0d) : 0f;
                        song.peak = hasPeak ? (float) root.optDouble("peak", 0d) : 0f;
                        song.closedGainDb = hasClosedGain ? (float) root.optDouble("closedGain", 0d) : 0f;
                        song.closedPeak = hasClosedPeak ? (float) root.optDouble("closedPeak", 0d) : 0f;
                        clearLoudnessNormalization();
                        if (settingsManager.isDynamicVolumeEnabled()) {
                            NormalizationMetadata normalizationMetadata = resolveNormalizationMetadata(
                                    song,
                                    hasGain,
                                    hasPeak,
                                    hasClosedGain,
                                    hasClosedPeak
                            );
                            song.hasLoudnessNormalization = normalizationMetadata.hasGain;
                            if (normalizationMetadata.hasGain) {
                                float effectiveGainDb = resolveEffectiveNormalizationGainDb(
                                        normalizationMetadata.gainDb,
                                        normalizationMetadata.peak,
                                        normalizationMetadata.hasPeak
                                );
                                if (Math.abs(effectiveGainDb) >= MIN_EFFECTIVE_GAIN_DB) {
                                    pendingLoudnessGainDb = effectiveGainDb;
                                    hasPendingLoudnessNormalization = true;
                                }
                            }
                            if (normalizationMetadata.hasGain) {
                                Log.d(
                                        TAG,
                                        "Loudness normalization rawGainDb=" + song.gainDb
                                                + " peak=" + song.peak
                                                + " closedGainDb=" + song.closedGainDb
                                                + " closedPeak=" + song.closedPeak
                                                + " source=" + normalizationMetadata.source
                                                + " selectedGainDb=" + normalizationMetadata.gainDb
                                                + " selectedPeak=" + normalizationMetadata.peak
                                                + " hasPeak=" + normalizationMetadata.hasPeak
                                                + " appliedGainDb=" + (hasPendingLoudnessNormalization ? pendingLoudnessGainDb : 0f)
                                );
                            }
                        } else {
                            song.hasLoudnessNormalization = false;
                        }

                        // Notify that full info (lyrics, picUrl, etc.) is now available.
                        // UI components like LyricsFragment and FloatingLyricsManager use this
                        // to refresh lyrics. MusicService uses this to update notification with album art.
                        persistPlaybackQueueSnapshot();
                        notifyFullInfoAvailable(song);

                        if (!url.isEmpty() && !"null".equals(url)) {
                            Log.d(TAG, "Playing URL: " + url);
                            playUrl(url, index, requestId);
                        } else {
                            handlePlaybackFailure(index, requestId, "Empty URL (Copyright/VIP/Deleted)");
                        }
                    } else {
                        handlePlaybackFailure(index, requestId, "API Status: " + root.getInt("status"));
                    }
                } catch (Exception e) {
                    Log.w(TAG, "parse song url response failed", e);
                    handlePlaybackFailure(index, requestId, "JSON Parsing Exception: " + e.getMessage());
                }
            }

            @Override
            public void onError(String error) {
                activeFullInfoRequest = NeteaseApi.CancelableRequest.NONE;
                if (requestId != activePlayRequestId || currentIndex != index) return;
                handlePlaybackFailure(index, requestId, "API Network Error: " + error);
            }
        });
    }

    private void cancelActiveFullInfoRequest() {
        NeteaseApi.CancelableRequest request = activeFullInfoRequest;
        activeFullInfoRequest = NeteaseApi.CancelableRequest.NONE;
        if (request != null) {
            request.cancel();
        }
    }

    private void playLocalSong(Song song, int index, long requestId) {
        Uri mediaUri = song.getMediaUri();
        if (mediaUri == null) {
            handlePlaybackFailure(index, requestId, "Missing local media uri");
            return;
        }

        try {
            LocalAudioMetadata metadata = LocalAudioMetadataReader.read(context, mediaUri);
            if (!metadata.isPlayable) {
                handlePlaybackFailure(index, requestId, "Local file is not a readable audio source");
                return;
            }
            if (!metadata.title.isEmpty()) {
                song.name = metadata.title;
            }
            if (!metadata.artist.isEmpty()) {
                song.artists = metadata.artist;
            }
            song.album = metadata.album;
            song.mimeType = metadata.mimeType;
            song.durationMs = metadata.durationMs;
            song.lyric = metadata.lyric;
            song.translatedLyric = metadata.translatedLyric;
            song.embeddedPicture = metadata.artworkData;
            song.gainDb = metadata.gainDb;
            song.peak = metadata.peak;
            song.closedGainDb = metadata.closedGainDb;
            song.closedPeak = metadata.closedPeak;
            song.hasLoudnessNormalization = metadata.hasLoudnessNormalization;
            currentLyric = metadata.lyric;
            currentTLyric = metadata.translatedLyric;
            clearLoudnessNormalization();
            if (settingsManager.isDynamicVolumeEnabled() && metadata.hasLoudnessNormalization) {
                NormalizationMetadata normalizationMetadata = resolveStoredNormalizationMetadata(song);
                song.hasLoudnessNormalization = normalizationMetadata.hasGain;
                if (normalizationMetadata.hasGain) {
                    float effectiveGainDb = resolveEffectiveNormalizationGainDb(
                            normalizationMetadata.gainDb,
                            normalizationMetadata.peak,
                            normalizationMetadata.hasPeak
                    );
                    if (Math.abs(effectiveGainDb) >= MIN_EFFECTIVE_GAIN_DB) {
                        pendingLoudnessGainDb = effectiveGainDb;
                        hasPendingLoudnessNormalization = true;
                    }
                }
            } else if (!settingsManager.isDynamicVolumeEnabled()) {
                song.hasLoudnessNormalization = false;
            }
            persistPlaybackQueueSnapshot();
            notifyFullInfoAvailable(song);
            playUri(mediaUri, index, requestId);
        } catch (Exception e) {
            handlePlaybackFailure(index, requestId, "Local metadata/read failure: " + e.getMessage());
        }
    }

    private void playUrl(String url, int expectedIndex, long requestId) {
        if (url == null || url.trim().isEmpty() || "null".equals(url)) {
            Log.e(TAG, "playUrl called with invalid url: " + url);
            if (requestId == activePlayRequestId) {
                isSwitchingSong = false;
            }
            return;
        }
        java.util.Map<String, String> headers = new java.util.HashMap<>();
        headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) Safari/537.36 Chrome/91.0.4472.164 NeteaseMusicDesktop/2.10.2.200154");
        headers.put("Referer", "https://music.163.com/");
        playUri(Uri.parse(url), expectedIndex, requestId, headers);
    }

    private void playUri(Uri uri, int expectedIndex, long requestId) {
        playUri(uri, expectedIndex, requestId, null);
    }

    private void playUri(Uri uri, int expectedIndex, long requestId, Map<String, String> headers) {
        if (uri == null) {
            handlePlaybackFailure(expectedIndex, requestId, "Invalid media uri");
            return;
        }
        AtomicBoolean failureReported = new AtomicBoolean(false);
        try {
            playbackActive = false;
            mediaSeekInFlight = false;
            issuedSeekPosition = 0;
            MediaPlayer player = resetMediaPlayerForNewSource();
            setAppVolume(settingsManager.getAppVolume());

            String scheme = uri.getScheme();
            boolean isNetwork = scheme != null && (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"));

            if (isNetwork) {
                if (headers != null && !headers.isEmpty()) {
                    try {
                        player.setDataSource(context, uri, headers);
                    } catch (Exception e) {
                        Log.w(TAG, "setDataSource with headers failed, falling back to string path: " + e.getMessage());
                        player.reset();
                        player.setDataSource(uri.toString());
                    }
                } else {
                    player.setDataSource(uri.toString());
                }
            } else {
                player.setDataSource(context, uri);
            }

            player.setOnPreparedListener(mp -> {
                if (mp != mediaPlayer || requestId != activePlayRequestId || currentIndex != expectedIndex) {
                    return;
                }

                mediaPlayerPrepared = true;
                isAutoSkipping = false;
                continuousSkipCount = 0;
                isSwitchingSong = false;
                int seekPosition = Math.max(0, resumePosition);
                boolean shouldSeek = seekPending || seekPosition > 0;
                if (shouldSeek) {
                    seekPending = true;
                    issuePendingMediaSeek(mp);
                }
                resumePosition = seekPosition;
                // Apply per-track gain without touching the user-configured app volume scalar.
                if (hasPendingLoudnessNormalization) {
                    applyLoudnessNormalization(pendingLoudnessGainDb);
                } else {
                    releaseLoudnessEnhancer();
                }
                isCompletionListenerEnabled = true;
                if (!playWhenPrepared) {
                    playbackActive = false;
                    isPaused = true;
                    notifyPlaybackStateChanged(false);
                    notifyProgressUpdate(resumePosition, getDuration());
                    persistPlaybackStateSnapshot();
                    return;
                }
                try {
                    mp.start();
                } catch (RuntimeException e) {
                    playbackActive = false;
                    mediaPlayerPrepared = false;
                    isSwitchingSong = false;
                    mediaPlayerNeedsRecreation = true;
                    if (failureReported.compareAndSet(false, true)) {
                        handlePlaybackFailure(expectedIndex, requestId,
                                "MediaPlayer start failure: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                    }
                    return;
                }
                playbackActive = true;
                isPaused = false;
                notifyPlaybackStateChanged(true);
                persistPlaybackStateSnapshot();
            });

            player.setOnErrorListener((mp, what, extra) -> {
                if (mp != mediaPlayer || requestId != activePlayRequestId || currentIndex != expectedIndex) {
                    return true;
                }
                playbackActive = false;
                mediaPlayerPrepared = false;
                if (what == MediaPlayer.MEDIA_ERROR_SERVER_DIED) {
                    mediaPlayerNeedsRecreation = true;
                }
                if (!failureReported.compareAndSet(false, true)) {
                    return true;
                }
                String errorType;
                switch (what) {
                    case MediaPlayer.MEDIA_ERROR_UNKNOWN: errorType = "MEDIA_ERROR_UNKNOWN"; break;
                    case MediaPlayer.MEDIA_ERROR_SERVER_DIED: errorType = "MEDIA_ERROR_SERVER_DIED"; break;
                    default: errorType = "Unknown what (" + what + ")"; break;
                }
                String extraType;
                switch (extra) {
                    case MediaPlayer.MEDIA_ERROR_IO: extraType = "MEDIA_ERROR_IO"; break;
                    case MediaPlayer.MEDIA_ERROR_MALFORMED: extraType = "MEDIA_ERROR_MALFORMED"; break;
                    case MediaPlayer.MEDIA_ERROR_UNSUPPORTED: extraType = "MEDIA_ERROR_UNSUPPORTED"; break;
                    case MediaPlayer.MEDIA_ERROR_TIMED_OUT: extraType = "MEDIA_ERROR_TIMED_OUT"; break;
                    default: extraType = "Unknown extra (" + extra + ")"; break;
                }
                handlePlaybackFailure(expectedIndex, requestId, "MediaPlayer Error: " + errorType + ", extra: " + extraType);
                return true;
            });

            player.prepareAsync();
        } catch (Exception e) {
            playbackActive = false;
            mediaPlayerPrepared = false;
            if (requestId == activePlayRequestId) {
                isSwitchingSong = false;
            }
            Log.e(TAG, "playUri exception", e);
            if (failureReported.compareAndSet(false, true)) {
                handlePlaybackFailure(expectedIndex, requestId, e.getMessage() == null ? "playback exception" : e.getMessage());
            }
        }
    }

    public void pause() {
        pause(true);
    }

    /**
     * @param userInitiated false for system-driven pauses (audio focus loss,
     *                      headphones disconnected, hearing-protection rest start).
     */
    public void pause(boolean userInitiated) {
        notifyPlaybackAction(userInitiated, PLAYBACK_ACTION_PAUSE);
        playWhenPrepared = false;
        if (!playbackActive) {
            isPaused = true;
            notifyPlaybackStateChanged(false);
            updateProgressDispatcherState();
            persistPlaybackStateSnapshot();
            return;
        }
        try {
            mediaPlayer.pause();
            playbackActive = false;
            isPaused = true;
            if (!seekPending) {
                try {
                    resumePosition = Math.max(0, mediaPlayer.getCurrentPosition());
                } catch (Exception ignored) {
                }
            }
            notifyPlaybackStateChanged(false);
        } catch (IllegalStateException ignored) {
            playbackActive = false;
            isPaused = true;
        }
        updateProgressDispatcherState();
        persistPlaybackStateSnapshot();
    }

    public void markPausedForResume() {
        if (playlist.isEmpty() || currentIndex < 0 || currentIndex >= playlist.size()) {
            return;
        }
        if (isPaused && !playbackActive) {
            return;
        }
        if (!seekPending) {
            try {
                if (playbackActive) {
                    resumePosition = Math.max(0, mediaPlayer.getCurrentPosition());
                }
            } catch (Exception ignored) {
            }
        }
        playWhenPrepared = false;
        isPaused = true;
        playbackActive = false;
        notifyPlaybackStateChanged(false);
        updateProgressDispatcherState();
        persistPlaybackStateSnapshot();
    }

    public void resume() {
        notifyPlaybackAction(true, PLAYBACK_ACTION_RESUME);
        playWhenPrepared = true;
        if (isMediaPrepareInFlight()) {
            isPaused = false;
            persistPlaybackStateSnapshot();
            return;
        }
        if (isPaused && !playbackActive) {
            boolean reloadMedia = !mediaPlayerPrepared;
            if (!reloadMedia) {
                try {
                    mediaPlayer.start();
                    playbackActive = true;
                    isPaused = false;
                    if (!seekPending) {
                        resumePosition = 0;
                    }
                    notifyPlaybackStateChanged(true);
                } catch (IllegalStateException ignored) {
                    mediaPlayerPrepared = false;
                    reloadMedia = true;
                }
            }
            if (reloadMedia) {
                if (currentIndex >= 0 && currentIndex < playlist.size()) {
                    keepResumePositionForNextPrepare = true;
                    seekPending = resumePosition > 0;
                    play(currentIndex, false);
                } else {
                    playbackActive = false;
                    playWhenPrepared = false;
                }
            }
        } else if (!playbackActive && currentIndex >= 0 && currentIndex < playlist.size()) {
            keepResumePositionForNextPrepare = true;
            seekPending = resumePosition > 0;
            play(currentIndex, false);
        }
        updateProgressDispatcherState();
        persistPlaybackStateSnapshot();
    }

    public void continueAfterHearingProtectionRest() {
        if (playlist.isEmpty()) {
            return;
        }

        int targetIndex = resolveNextIndexForHearingProtection();
        if (targetIndex < 0) {
            return;
        }

        if (targetIndex == currentIndex && currentIndex >= 0) {
            resumePosition = 0;
            seekPending = false;
            mediaSeekInFlight = false;
            issuedSeekPosition = 0;
        }
        play(targetIndex);
    }

    public boolean canContinueAfterHearingProtectionRest() {
        if (playlist.isEmpty()) {
            return false;
        }
        return resolveNextIndexForHearingProtection() >= 0;
    }

    public void togglePlayPause() {
        if (playbackActive) {
            pause();
        } else {
            resume();
        }
    }

    public void playNext() {
        playNext(false, true);
    }

    public void playNext(boolean force) {
        playNext(force, true);
    }

    private void playNext(boolean force, boolean userInitiated) {
        if (userInitiated) {
            notifyPlaybackAction(true, PLAYBACK_ACTION_NEXT);
        }
        if (playlist.isEmpty()) return;

        int nextIndex = currentIndex;
        int effectiveMode = force ? MODE_LOOP_ALL : currentMode;
        switch (effectiveMode) {
            case MODE_LOOP_ONE:
                // Keep current index, just replay
                break;
            case MODE_SHUFFLE:
                nextIndex = random.nextInt(playlist.size());
                break;
            case MODE_LOOP_ALL:
                nextIndex = (currentIndex + 1) % playlist.size();
                break;
            case MODE_ORDER:
            default:
                if (currentIndex < playlist.size() - 1) {
                    nextIndex = currentIndex + 1;
                } else {
                    playbackActive = false;
                    playWhenPrepared = false;
                    isPaused = true;
                    notifyPlaybackStateChanged(false);
                    persistPlaybackStateSnapshot();
                    return;
                }
                break;
        }

        // When auto-skipping, we trigger the song changed notification manually
        // and let it be debounced, so that it's the last song we land on that shows up.
        if (isAutoSkipping && nextIndex >= 0 && nextIndex < playlist.size()) {
            notifySongChanged(playlist.get(nextIndex));
        }

        if (isAutoSkipping) {
            play(nextIndex, false);
        } else {
            play(nextIndex);
        }
    }

    private int resolveNextIndexForHearingProtection() {
        if (playlist.isEmpty()) {
            return -1;
        }
        if (currentIndex < 0 || currentIndex >= playlist.size()) {
            return 0;
        }

        switch (currentMode) {
            case MODE_LOOP_ONE:
                return currentIndex;
            case MODE_SHUFFLE:
                return random.nextInt(playlist.size());
            case MODE_LOOP_ALL:
                return (currentIndex + 1) % playlist.size();
            case MODE_ORDER:
            default:
                if (currentIndex < playlist.size() - 1) {
                    return currentIndex + 1;
                }
                return -1;
        }
    }

    public void playPrevious() {
        notifyPlaybackAction(true, PLAYBACK_ACTION_PREVIOUS);
        if (playlist.isEmpty()) return;

        int prevIndex = currentIndex;
        switch (currentMode) {
            case MODE_LOOP_ONE:
                break;
            case MODE_SHUFFLE:
                prevIndex = random.nextInt(playlist.size());
                break;
            case MODE_LOOP_ALL:
                prevIndex = (currentIndex - 1 + playlist.size()) % playlist.size();
                break;
            case MODE_ORDER:
            default:
                if (currentIndex > 0) {
                    prevIndex = currentIndex - 1;
                } else {
                    return; // Stop at start
                }
                break;
        }
        play(prevIndex);
    }


    public void seekTo(int msec) {
        int target = Math.max(0, msec);
        resumePosition = target;
        seekPending = true;
        if (!isSwitchingSong) {
            issuePendingMediaSeek(mediaPlayer);
        }
        notifySeek(target);
        notifyProgressUpdate(target, getDuration());
        notifyPlaybackStateChanged(isPlaying());
        persistPlaybackStateSnapshot();
    }

    public int getCurrentPosition() {
        if (isSwitchingSong || seekPending || !mediaPlayerPrepared) {
            return Math.max(0, resumePosition);
        }
        try {
            return Math.max(0, mediaPlayer.getCurrentPosition());
        } catch (Exception e) {
            return Math.max(0, resumePosition);
        }
    }

    public int getDuration() {
        if (isSwitchingSong || !mediaPlayerPrepared) {
            Song song = getCurrentSong();
            return song != null && song.durationMs > 0 ? (int) song.durationMs : 0;
        }
        try {
            int duration = mediaPlayer.getDuration();
            if (duration > 0) {
                return duration;
            }
        } catch (Exception ignored) {
        }
        Song song = getCurrentSong();
        return song != null && song.durationMs > 0 ? (int) song.durationMs : 0;
    }

    public boolean isPlaying() {
        return playbackActive;
    }

    public Song getCurrentSong() {
        if (currentIndex >= 0 && currentIndex < playlist.size()) {
            return playlist.get(currentIndex);
        }
        return null;
    }

    public String getCurrentLyric() {
        return currentLyric;
    }

    public String getCurrentTLyric() {
        return currentTLyric;
    }

    private void runOnMainThread(Runnable runnable) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runnable.run();
        } else {
            mainHandler.post(runnable);
        }
    }

    public void addOnSongChangedListener(OnSongChangedListener listener) {
        if (!songChangedListeners.contains(listener)) {
            songChangedListeners.add(listener);
        }
    }

    public void removeOnSongChangedListener(OnSongChangedListener listener) {
        songChangedListeners.remove(listener);
    }

    public void addOnPlaylistChangedListener(OnPlaylistChangedListener listener) {
        if (!playlistChangedListeners.contains(listener)) {
            playlistChangedListeners.add(listener);
        }
    }

    public void removeOnPlaylistChangedListener(OnPlaylistChangedListener listener) {
        playlistChangedListeners.remove(listener);
    }

    private void notifyPlaylistChanged() {
        runOnMainThread(() -> {
            for (OnPlaylistChangedListener listener : playlistChangedListeners) {
                listener.onPlaylistChanged(playlist);
            }
        });
    }

    private void notifySongChanged(Song song) {
        if (isAutoSkipping) {
            if (pendingSongNotifyRunnable != null) {
                mainHandler.removeCallbacks(pendingSongNotifyRunnable);
            }
            Runnable notifyTask = new Runnable() {
                @Override
                public void run() {
                    if (pendingSongNotifyRunnable == this) {
                        pendingSongNotifyRunnable = null;
                    }
                    for (OnSongChangedListener listener : songChangedListeners) {
                        listener.onSongChanged(song);
                    }
                }
            };
            pendingSongNotifyRunnable = notifyTask;
            mainHandler.postDelayed(notifyTask, NOTIFY_DEBOUNCE_MS);
        } else {
            runOnMainThread(() -> {
                for (OnSongChangedListener listener : songChangedListeners) {
                    listener.onSongChanged(song);
                }
            });
        }
    }

    public void addOnPlaybackStateChangedListener(OnPlaybackStateChangedListener listener) {
        if (!playbackStateChangedListeners.contains(listener)) {
            playbackStateChangedListeners.add(listener);
        }
    }

    public void removeOnPlaybackStateChangedListener(OnPlaybackStateChangedListener listener) {
        playbackStateChangedListeners.remove(listener);
    }

    public void addOnPlaybackBufferingListener(OnPlaybackBufferingListener listener) {
        if (!playbackBufferingListeners.contains(listener)) {
            playbackBufferingListeners.add(listener);
        }
    }

    public void removeOnPlaybackBufferingListener(OnPlaybackBufferingListener listener) {
        playbackBufferingListeners.remove(listener);
    }

    public void addOnPlaybackModeChangedListener(OnPlaybackModeChangedListener listener) {
        if (!playbackModeChangedListeners.contains(listener)) {
            playbackModeChangedListeners.add(listener);
        }
    }

    public void removeOnPlaybackModeChangedListener(OnPlaybackModeChangedListener listener) {
        playbackModeChangedListeners.remove(listener);
    }

    public void addOnFullInfoAvailableListener(OnFullInfoAvailableListener listener) {
        if (!fullInfoAvailableListeners.contains(listener)) {
            fullInfoAvailableListeners.add(listener);
        }
    }

    public void removeOnFullInfoAvailableListener(OnFullInfoAvailableListener listener) {
        fullInfoAvailableListeners.remove(listener);
    }

    public void addOnSeekListener(OnSeekListener listener) {
        if (!seekListeners.contains(listener)) {
            seekListeners.add(listener);
        }
    }

    public void removeOnSeekListener(OnSeekListener listener) {
        seekListeners.remove(listener);
    }

    public void addOnSongCompletionListener(OnSongCompletionListener listener) {
        if (!songCompletionListeners.contains(listener)) {
            songCompletionListeners.add(listener);
        }
    }

    public void removeOnSongCompletionListener(OnSongCompletionListener listener) {
        songCompletionListeners.remove(listener);
    }

    public void addOnPlaybackActionListener(OnPlaybackActionListener listener) {
        if (!playbackActionListeners.contains(listener)) {
            playbackActionListeners.add(listener);
        }
    }

    public void removeOnPlaybackActionListener(OnPlaybackActionListener listener) {
        playbackActionListeners.remove(listener);
    }

    public void addOnProgressUpdateListener(OnProgressUpdateListener listener) {
        if (!progressUpdateListeners.contains(listener)) {
            progressUpdateListeners.add(listener);
        }
        notifyProgressUpdate(getCurrentPosition(), getDuration());
        updateProgressDispatcherState();
    }

    private float volumePercentToScalar(int percent) {
        int clamped = Math.max(0, Math.min(percent, 100));
        return clamped / 100f;
    }

    public void setAppVolume(int percent) {
        setAppVolume(percent, true);
    }

    private void setAppVolume(int percent, boolean smooth) {
        float volumeScalar = volumePercentToScalar(percent);
        if (!smooth || !playbackActive) {
            cancelAppVolumeRamp();
            applyAppVolumeScalar(volumeScalar);
            return;
        }

        startAppVolumeRamp(volumeScalar);
    }

    private void startAppVolumeRamp(float targetScalar) {
        cancelAppVolumeRamp();
        final float startScalar = currentAppVolumeScalar;
        final long startTimeMs = android.os.SystemClock.uptimeMillis();
        appVolumeRampRunnable = new Runnable() {
            @Override
            public void run() {
                long elapsedMs = android.os.SystemClock.uptimeMillis() - startTimeMs;
                float fraction = Math.min(1f, elapsedMs / (float) APP_VOLUME_RAMP_DURATION_MS);
                float nextScalar = startScalar + ((targetScalar - startScalar) * fraction);
                applyAppVolumeScalar(nextScalar);
                if (fraction < 1f && appVolumeRampRunnable == this) {
                    mainHandler.postDelayed(this, APP_VOLUME_RAMP_STEP_MS);
                } else if (appVolumeRampRunnable == this) {
                    appVolumeRampRunnable = null;
                    applyAppVolumeScalar(targetScalar);
                }
            }
        };
        mainHandler.post(appVolumeRampRunnable);
    }

    private void cancelAppVolumeRamp() {
        if (appVolumeRampRunnable != null) {
            mainHandler.removeCallbacks(appVolumeRampRunnable);
            appVolumeRampRunnable = null;
        }
    }

    private void applyAppVolumeScalar(float volumeScalar) {
        try {
            mediaPlayer.setVolume(volumeScalar, volumeScalar);
            currentAppVolumeScalar = volumeScalar;
        } catch (IllegalStateException ignored) {
        }
    }

    public void applyLoudnessNormalization(float gainDb) {
        if (!Float.isFinite(gainDb)) {
            clearLoudnessNormalization(playbackActive);
            return;
        }

        pendingLoudnessGainDb = gainDb;
        hasPendingLoudnessNormalization = true;

        if (playbackActive) {
            startLoudnessRamp(gainDb, false);
            return;
        }

        cancelLoudnessRamp();
        applyLoudnessGainDb(gainDb);
    }

    private void startLoudnessRamp(float targetGainDb, boolean releaseAtEnd) {
        cancelLoudnessRamp();
        final float startGainDb = currentLoudnessGainDb;
        if (Math.abs(targetGainDb - startGainDb) < 0.01f) {
            if (releaseAtEnd) {
                releaseLoudnessEnhancer();
            } else {
                applyLoudnessGainDb(targetGainDb);
            }
            return;
        }

        final long startTimeMs = android.os.SystemClock.uptimeMillis();
        loudnessRampRunnable = new Runnable() {
            @Override
            public void run() {
                long elapsedMs = android.os.SystemClock.uptimeMillis() - startTimeMs;
                float fraction = Math.min(1f, elapsedMs / (float) LOUDNESS_RAMP_DURATION_MS);
                float nextGainDb = startGainDb + ((targetGainDb - startGainDb) * fraction);
                if (!applyLoudnessGainDb(nextGainDb)) {
                    if (loudnessRampRunnable == this) {
                        loudnessRampRunnable = null;
                    }
                    return;
                }
                if (fraction < 1f && loudnessRampRunnable == this) {
                    mainHandler.postDelayed(this, LOUDNESS_RAMP_STEP_MS);
                } else if (loudnessRampRunnable == this) {
                    loudnessRampRunnable = null;
                    if (releaseAtEnd) {
                        releaseLoudnessEnhancer();
                    } else {
                        applyLoudnessGainDb(targetGainDb);
                    }
                }
            }
        };
        mainHandler.post(loudnessRampRunnable);
    }

    private void cancelLoudnessRamp() {
        if (loudnessRampRunnable != null) {
            mainHandler.removeCallbacks(loudnessRampRunnable);
            loudnessRampRunnable = null;
        }
    }

    private boolean applyLoudnessGainDb(float gainDb) {
        if (!Float.isFinite(gainDb)) {
            releaseLoudnessEnhancer();
            return false;
        }

        int audioSessionId;
        try {
            audioSessionId = mediaPlayer.getAudioSessionId();
        } catch (IllegalStateException e) {
            return false;
        }
        if (audioSessionId <= 0) {
            return false;
        }

        int gainmB = Math.round(gainDb * MILLIBELS_PER_DECIBEL);
        try {
            if (loudnessEnhancer != null && loudnessEnhancerAudioSessionId != audioSessionId) {
                releaseLoudnessEnhancer();
            }
            if (loudnessEnhancer == null) {
                loudnessEnhancer = new LoudnessEnhancer(audioSessionId);
                loudnessEnhancerAudioSessionId = audioSessionId;
            }
            loudnessEnhancer.setTargetGain(gainmB);
            loudnessEnhancer.setEnabled(true);
            currentLoudnessGainDb = gainDb;
            return true;
        } catch (RuntimeException e) {
            releaseLoudnessEnhancer();
            return false;
        }
    }

    public void onDynamicVolumeSettingChanged() {
        Song currentSong = getCurrentSong();
        if (!settingsManager.isDynamicVolumeEnabled()) {
            clearLoudnessNormalization(playbackActive);
            setAppVolume(settingsManager.getAppVolume());
            return;
        }
        if (currentSong == null) {
            clearLoudnessNormalization(playbackActive);
            return;
        }
        NormalizationMetadata normalizationMetadata = resolveStoredNormalizationMetadata(currentSong);
        currentSong.hasLoudnessNormalization = normalizationMetadata.hasGain;
        if (!normalizationMetadata.hasGain) {
            clearLoudnessNormalization(playbackActive);
            return;
        }
        float effectiveGainDb = resolveEffectiveNormalizationGainDb(
                normalizationMetadata.gainDb,
                normalizationMetadata.peak,
                normalizationMetadata.hasPeak
        );
        if (Math.abs(effectiveGainDb) < MIN_EFFECTIVE_GAIN_DB) {
            clearLoudnessNormalization(playbackActive);
            return;
        }
        pendingLoudnessGainDb = effectiveGainDb;
        hasPendingLoudnessNormalization = true;
        applyLoudnessNormalization(effectiveGainDb);
    }

    private void clearLoudnessNormalization() {
        clearLoudnessNormalization(false);
    }

    private void clearLoudnessNormalization(boolean smooth) {
        pendingLoudnessGainDb = 0f;
        hasPendingLoudnessNormalization = false;
        if (smooth && loudnessEnhancer != null && Math.abs(currentLoudnessGainDb) >= MIN_EFFECTIVE_GAIN_DB) {
            startLoudnessRamp(0f, true);
            return;
        }
        cancelLoudnessRamp();
        releaseLoudnessEnhancer();
    }

    private NormalizationMetadata resolveNormalizationMetadata(Song song,
                                                               boolean hasGain,
                                                               boolean hasPeak,
                                                               boolean hasClosedGain,
                                                               boolean hasClosedPeak) {
        if (song == null) {
            return new NormalizationMetadata(false, 0f, false, 0f, "none");
        }
        if (hasClosedGain && Float.isFinite(song.closedGainDb)) {
            boolean validClosedPeak = hasClosedPeak && Float.isFinite(song.closedPeak) && song.closedPeak > 0f;
            return new NormalizationMetadata(true, song.closedGainDb, validClosedPeak, song.closedPeak, "closed");
        }
        if (hasGain && Float.isFinite(song.gainDb)) {
            boolean validPeak = hasPeak && Float.isFinite(song.peak) && song.peak > 0f;
            return new NormalizationMetadata(true, song.gainDb, validPeak, song.peak, "raw");
        }
        return new NormalizationMetadata(false, 0f, false, 0f, "none");
    }

    private NormalizationMetadata resolveStoredNormalizationMetadata(Song song) {
        if (song == null) {
            return new NormalizationMetadata(false, 0f, false, 0f, "none");
        }
        boolean hasClosedPeak = Float.isFinite(song.closedPeak) && song.closedPeak > 0f;
        if (Float.isFinite(song.closedGainDb) && (song.closedGainDb != 0f || hasClosedPeak)) {
            return new NormalizationMetadata(true, song.closedGainDb, hasClosedPeak, song.closedPeak, "closed");
        }
        boolean hasPeak = Float.isFinite(song.peak) && song.peak > 0f;
        if (Float.isFinite(song.gainDb) && (song.gainDb != 0f || hasPeak)) {
            return new NormalizationMetadata(true, song.gainDb, hasPeak, song.peak, "raw");
        }
        return new NormalizationMetadata(false, 0f, false, 0f, "none");
    }

    private float resolveEffectiveNormalizationGainDb(float gainDb, float peak, boolean hasPeak) {
        float clampedGainDb = clampGainDb(gainDb);
        if (!Float.isFinite(clampedGainDb)) {
            return 0f;
        }
        if (clampedGainDb <= 0f) {
            return clampedGainDb;
        }
        if (hasPeak && Float.isFinite(peak) && peak > 0f) {
            float safePeak = Math.max(peak, 0.0001f);
            double safeBoostDb = 20d * Math.log10(MAX_NORMALIZED_OUTPUT_PEAK / safePeak);
            return clampGainDb((float) Math.min(clampedGainDb, safeBoostDb));
        }
        return Math.min(clampedGainDb, MAX_FALLBACK_POSITIVE_GAIN_DB);
    }

    private float clampGainDb(float gainDb) {
        return Math.max(MIN_ALLOWED_GAIN_DB, Math.min(gainDb, MAX_ALLOWED_GAIN_DB));
    }

    private void releaseLoudnessEnhancer() {
        cancelLoudnessRamp();
        if (loudnessEnhancer == null) {
            currentLoudnessGainDb = 0f;
            return;
        }
        try {
            loudnessEnhancer.setEnabled(false);
        } catch (RuntimeException ignored) {
        }
        try {
            loudnessEnhancer.release();
        } catch (RuntimeException ignored) {
        }
        loudnessEnhancer = null;
        loudnessEnhancerAudioSessionId = -1;
        currentLoudnessGainDb = 0f;
    }

    public void removeOnProgressUpdateListener(OnProgressUpdateListener listener) {
        progressUpdateListeners.remove(listener);
        updateProgressDispatcherState();
    }

    private void notifySeek(int msec) {
        runOnMainThread(() -> {
            for (OnSeekListener listener : seekListeners) {
                listener.onSeek(msec);
            }
        });
    }

    private void notifyFullInfoAvailable(Song song) {
        // Only notify full info if we are not auto-skipping.
        if (isAutoSkipping) {
            return;
        }

        runOnMainThread(() -> {
            for (OnFullInfoAvailableListener listener : fullInfoAvailableListeners) {
                listener.onFullInfoAvailable(song);
            }
        });
    }

    private void notifyPlaybackModeChanged(int mode) {
        runOnMainThread(() -> {
            for (OnPlaybackModeChangedListener listener : playbackModeChangedListeners) {
                listener.onPlaybackModeChanged(mode);
            }
        });
    }

    private void notifyPlaybackStateChanged(boolean isPlaying) {
        boolean shouldForceDispatch = forceNextPlaybackStateDispatch;
        if (isPlaying == lastNotifiedState && !shouldForceDispatch) {
            updateProgressDispatcherState();
            return;
        }
        forceNextPlaybackStateDispatch = false;
        lastNotifiedState = isPlaying;
        runOnMainThread(() -> {
            for (OnPlaybackStateChangedListener listener : playbackStateChangedListeners) {
                listener.onPlaybackStateChanged(isPlaying);
            }
        });
        updateProgressDispatcherState();
    }

    private void notifyPlaybackBuffering() {
        runOnMainThread(() -> {
            for (OnPlaybackBufferingListener listener : playbackBufferingListeners) {
                listener.onPlaybackBuffering();
            }
        });
    }

    private boolean shouldRunProgressDispatcher() {
        return !progressUpdateListeners.isEmpty() && !isSwitchingSong && playbackActive;
    }

    private void startProgressDispatcher() {
        if (isProgressDispatcherRunning) {
            return;
        }
        isProgressDispatcherRunning = true;
        mainHandler.removeCallbacks(progressUpdateRunnable);
        mainHandler.post(progressUpdateRunnable);
    }

    private void stopProgressDispatcher() {
        if (!isProgressDispatcherRunning) {
            return;
        }
        isProgressDispatcherRunning = false;
        mainHandler.removeCallbacks(progressUpdateRunnable);
    }

    private void updateProgressDispatcherState() {
        if (shouldRunProgressDispatcher()) {
            startProgressDispatcher();
        } else {
            stopProgressDispatcher();
        }
    }

    private void notifyProgressUpdate(int current, int total) {
        final int safeCurrent = Math.max(0, current);
        final int safeTotal = Math.max(0, total);
        runOnMainThread(() -> {
            for (OnProgressUpdateListener listener : progressUpdateListeners) {
                listener.onProgressUpdate(safeCurrent, safeTotal);
            }
        });
    }

    private boolean notifySongCompleted(Song song, int completedIndex) {
        // ...
        boolean consumed = false;
        for (OnSongCompletionListener listener : songCompletionListeners) {
            if (listener.onSongCompleted(song, completedIndex)) {
                consumed = true;
            }
        }
        return consumed;
    }

    private void notifyPlaybackAction(boolean userInitiated, String action) {
        if (playbackActionListeners.isEmpty()) {
            return;
        }
        runOnMainThread(() -> {
            for (OnPlaybackActionListener listener : playbackActionListeners) {
                listener.onPlaybackAction(userInitiated, action);
            }
        });
    }
}
