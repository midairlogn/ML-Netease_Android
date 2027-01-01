package com.midairlogn.mlnetease.playback.lyrics;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.RelativeLayout;

import androidx.core.graphics.ColorUtils;

import com.midairlogn.mlnetease.R;
import com.midairlogn.mlnetease.hearing.HearingProtectionTransportController;
import com.midairlogn.mlnetease.playback.core.MusicPlayerManager;
import com.midairlogn.mlnetease.playback.core.MusicService;
import com.midairlogn.mlnetease.playback.ui.PlayerActivity;
import com.midairlogn.mlnetease.settings.SettingsManager;
import com.midairlogn.mlnetease.shared.model.LyricLine;
import com.midairlogn.mlnetease.shared.model.Song;

import java.util.List;

public class FloatingLyricsManager {
    private static final String TAG = "FloatingLyricsManager";

    public interface OnSettingsActionListener {
        void onFloatingLyricsClosed();
    }

    private static final class OrientationPosition {
        int screenW, screenH, x, y;
        boolean valid;
    }
    private Context context;
    private WindowManager windowManager;
    private View floatingView;
    private WindowManager.LayoutParams params;
    private SettingsManager settingsManager;
    private MusicPlayerManager musicPlayerManager;
    private OnSettingsActionListener settingsActionListener;
    private final int touchSlop;

    // Views
    private TextView tvLyricsCurrent;
    private TextView tvLyricsCurrentTranslation;
    private TextView tvLyricsNext;
    private TextView tvLyricsNextTranslation;
    private TextView tvSongTitle;
    private TextView tvSongArtist;
    private RelativeLayout layoutHeader;
    private LinearLayout layoutControls;
    private LinearLayout layoutSettings;
    private LinearLayout rootLayout;

    // Settings Views
    private View colorRed, colorBlue, colorGreen, colorYellow, colorPurple;
    private Button btnFontPlus, btnFontMinus;
    private ImageButton btnTranslation;
    private ImageButton btnPlay;

    // State
    private boolean isExpanded = false;
    private boolean isSettingsExpanded = false;
    private int preExpandX = 0;
    private int preExpandY = 0;
    private boolean hasPreExpandPosition = false;
    private boolean draggedWhileExpanded = false;
    private int preSettingsY = 0;
    private boolean hasPreSettingsPosition = false;
    private boolean draggedWhileSettingsExpanded = false;
    private int expandedHeaderOffset = 0;
    private int collapsedCenterX = 0;
    private boolean isAppVisible = false;
    private List<LyricLine> currentLyrics;
    private int currentLyricIndex = -1;
    private float currentTextWidth = -1f;
    private float currentTranslationWidth = -1f;
    private int screenWidth, screenHeight;
    private int portraitWidth; // Fixed width based on portrait mode
    private final OrientationPosition portraitPosition = new OrientationPosition();
    private final OrientationPosition landscapePosition = new OrientationPosition();

    private Handler handler = new Handler(Looper.getMainLooper());
    private Runnable lyricUpdateTask;
    private Runnable autoCollapseTask = this::collapse;
    private static final long AUTO_COLLAPSE_DELAY = 5000;

    // Power optimization: the overlay is invisible while the screen is off, so the
    // 50ms polling loop must not run there. Track interactive state via broadcasts.
    private boolean screenOn = true;
    private android.app.KeyguardManager keyguardManager;
    private final android.content.BroadcastReceiver screenStateReceiver = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(Context receiverContext, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                screenOn = false;
                stopLyricUpdates();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                screenOn = true;
                // A TYPE_APPLICATION_OVERLAY window cannot show above the keyguard;
                // wait for USER_PRESENT before restarting the polling loop when the
                // device is still locked.
                if (floatingView != null && !isKeyguardShowing()) {
                    startLyricUpdates();
                }
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                if (floatingView != null) {
                    startLyricUpdates();
                }
            }
        }
    };

    private boolean isKeyguardShowing() {
        return keyguardManager != null && keyguardManager.isKeyguardLocked();
    }

    private final MusicPlayerManager.OnPlaybackStateChangedListener playbackStateListener = new MusicPlayerManager.OnPlaybackStateChangedListener() {
        @Override
        public void onPlaybackStateChanged(boolean isPlaying) {
            updatePlayButtonState(isPlaying);
            // Power optimization: only run the 50ms lyric polling loop while playing.
            // When paused, stop the loop and freeze the overlay on the current line.
            if (floatingView != null) {
                if (isPlaying) {
                    startLyricUpdates();
                } else {
                    stopLyricUpdates();
                    // One-shot refresh so the displayed line matches the paused position,
                    // and reset any in-progress text scroll so the frozen text is stable.
                    updateCurrentLyricLine();
                    if (tvLyricsCurrent != null) tvLyricsCurrent.setScrollX(0);
                    if (tvLyricsCurrentTranslation != null) tvLyricsCurrentTranslation.setScrollX(0);
                }
            }
        }
    };

    private final MusicPlayerManager.OnSeekListener seekListener = new MusicPlayerManager.OnSeekListener() {
        @Override
        public void onSeek(int msec) {
            if (floatingView != null) {
                updateCurrentLyricLine();
            }
        }
    };

    public FloatingLyricsManager(Context context) {
        this.context = context;
        this.settingsManager = new SettingsManager(context);
        this.musicPlayerManager = MusicPlayerManager.getInstance(context);
        this.windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        loadPersistedPositions();
        updateScreenSize();

        android.os.PowerManager powerManager =
                (android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE);
        screenOn = powerManager == null || powerManager.isInteractive();
        keyguardManager = (android.app.KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
        android.content.IntentFilter screenFilter = new android.content.IntentFilter();
        screenFilter.addAction(Intent.ACTION_SCREEN_ON);
        screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
        screenFilter.addAction(Intent.ACTION_USER_PRESENT);
        context.registerReceiver(screenStateReceiver, screenFilter);

        // Register listener
        musicPlayerManager.addOnPlaybackStateChangedListener(playbackStateListener);
        musicPlayerManager.addOnSeekListener(seekListener);
    }

    public void setOnSettingsActionListener(OnSettingsActionListener listener) {
        this.settingsActionListener = listener;
    }

    public void setAppVisible(boolean visible) {
        this.isAppVisible = visible;
        if (isAppVisible) {
            hide();
        } else {
            if (settingsManager.isFloatingLyricsEnabled()) {
                show();
            }
        }
    }

    private void updateScreenSize() {
        int minDimension;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowMetrics windowMetrics = windowManager.getCurrentWindowMetrics();
            Rect bounds = windowMetrics.getBounds();
            Insets insets = windowMetrics.getWindowInsets().getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            screenWidth = Math.max(0, bounds.width() - insets.left - insets.right);
            screenHeight = Math.max(0, bounds.height() - insets.top - insets.bottom);
            minDimension = Math.min(bounds.width(), bounds.height());
        } else {
            DisplayMetrics metrics = new DisplayMetrics();
            windowManager.getDefaultDisplay().getMetrics(metrics);
            screenWidth = metrics.widthPixels;
            screenHeight = metrics.heightPixels;

            DisplayMetrics realMetrics = new DisplayMetrics();
            windowManager.getDefaultDisplay().getRealMetrics(realMetrics);
            minDimension = Math.min(realMetrics.widthPixels, realMetrics.heightPixels);
        }

        // Calculate portrait width (use the smaller physical dimension to ensure consistent width)
        portraitWidth = (int) (minDimension * 0.9f);
        if (screenWidth > 0) {
            portraitWidth = Math.min(portraitWidth, screenWidth);
        }
    }

    private boolean isPortrait(int width, int height) {
        return width <= height;
    }

    private OrientationPosition positionSlot(int width, int height) {
        return isPortrait(width, height) ? portraitPosition : landscapePosition;
    }

    private void loadPersistedPositions() {
        loadPersistedPosition(true, portraitPosition);
        loadPersistedPosition(false, landscapePosition);
    }

    private void loadPersistedPosition(boolean isPortrait, OrientationPosition slot) {
        SettingsManager.FloatingLyricsPosition saved = settingsManager.getFloatingLyricsPosition(isPortrait);
        if (saved == null) return;
        slot.screenW = saved.screenW;
        slot.screenH = saved.screenH;
        slot.x = saved.x;
        slot.y = saved.y;
        slot.valid = true;
    }

    private static int clamp(int value, int min, int max) {
        if (max < min) return min;
        return Math.max(min, Math.min(value, max));
    }

    private int canonicalExpandedX(int width) {
        return clamp(collapsedCenterX - portraitWidth / 2, 0, Math.max(0, width - portraitWidth));
    }

    private void updateLyricMaxWidths() {
        if (rootLayout == null) return;
        int rootHPad = rootLayout.getPaddingLeft() + rootLayout.getPaddingRight();
        applyLyricMaxWidth(tvLyricsCurrent, rootHPad);
        applyLyricMaxWidth(tvLyricsCurrentTranslation, rootHPad);
        applyLyricMaxWidth(tvLyricsNext, rootHPad);
        applyLyricMaxWidth(tvLyricsNextTranslation, rootHPad);
    }

    private void applyLyricMaxWidth(TextView tv, int rootHPad) {
        if (tv == null) return;
        int tvHPad = tv.getPaddingLeft() + tv.getPaddingRight();
        tv.setMaxWidth(Math.max(0, portraitWidth - rootHPad - tvHPad));
    }

    private int measureLineWidth(TextView tv, float cachedWidth) {
        if (tv == null || tv.getVisibility() != View.VISIBLE) return 0;
        CharSequence text = tv.getText();
        if (text == null || text.length() == 0) return 0;
        float textW = cachedWidth > 0f ? cachedWidth : tv.getPaint().measureText(text.toString());
        return (int) Math.ceil(textW) + tv.getPaddingLeft() + tv.getPaddingRight();
    }

    private int measureCollapsedWidth() {
        if (rootLayout == null || portraitWidth <= 0) return portraitWidth;
        int rootHPad = rootLayout.getPaddingLeft() + rootLayout.getPaddingRight();
        int maxContent = 0;
        maxContent = Math.max(maxContent, measureLineWidth(tvLyricsCurrent, currentTextWidth));
        maxContent = Math.max(maxContent, measureLineWidth(tvLyricsCurrentTranslation, currentTranslationWidth));
        maxContent = Math.max(maxContent, measureLineWidth(tvLyricsNext, -1f));
        maxContent = Math.max(maxContent, measureLineWidth(tvLyricsNextTranslation, -1f));

        float density = context.getResources().getDisplayMetrics().density;
        int minWidth = Math.min(portraitWidth, Math.round(48f * density));
        return clamp(maxContent + rootHPad, minWidth, portraitWidth);
    }

    private void applyCollapsedWindowSize(boolean forceUpdate) {
        if (isExpanded || floatingView == null || params == null) return;
        if (floatingView.getWindowToken() == null) return;

        int newWidth = measureCollapsedWidth();
        int newX = clamp(collapsedCenterX - newWidth / 2, 0, Math.max(0, screenWidth - newWidth));
        if (!forceUpdate && params.width == newWidth && params.x == newX) {
            return;
        }
        params.width = newWidth;
        params.x = newX;
        try {
            windowManager.updateViewLayout(floatingView, params);
        } catch (Exception e) {
            Log.d(TAG, "update floating lyrics collapsed size failed", e);
        }
    }

    private void rememberCurrentPosition(int width, int height) {
        OrientationPosition slot = positionSlot(width, height);
        slot.screenW = width;
        slot.screenH = height;
        slot.x = isExpanded ? params.x : canonicalExpandedX(width);
        slot.y = params.y;
        slot.valid = true;
    }

    private void persistCurrentPosition(int width, int height) {
        int canonicalX = isExpanded ? params.x : canonicalExpandedX(width);
        persistPosition(width, height, canonicalX, params.y);
    }

    private void persistPosition(int width, int height, int x, int y) {
        OrientationPosition slot = positionSlot(width, height);
        slot.screenW = width;
        slot.screenH = height;
        slot.x = x;
        slot.y = y;
        slot.valid = true;
        settingsManager.setFloatingLyricsPosition(
                isPortrait(width, height), width, height, x, y);
    }

    private void applyRememberedOrDefaultPosition() {
        OrientationPosition slot = positionSlot(screenWidth, screenHeight);
        if (slot.valid && slot.screenW == screenWidth && slot.screenH == screenHeight) {
            params.x = slot.x;
            params.y = slot.y;
            collapsedCenterX = slot.x + portraitWidth / 2;
        } else {
            params.x = (screenWidth - portraitWidth) / 2;
            collapsedCenterX = screenWidth / 2;
            // Default position: Bottom area (approx 80% down)
            params.y = (int) (screenHeight * 0.8f);
        }
    }

    private void handleDisplayChange() {
        if (floatingView == null || floatingView.getWindowToken() == null) return;
        int prevW = screenWidth, prevH = screenHeight;
        int prevY = params.y;
        int prevCanonicalX = isExpanded ? params.x : canonicalExpandedX(prevW);
        updateScreenSize();
        if (screenWidth == prevW && screenHeight == prevH) return;

        updateLyricMaxWidths();

        int prevPersistY = isExpanded
                ? ((hasPreExpandPosition && !draggedWhileExpanded) ? preExpandY : (prevY + expandedHeaderOffset))
                : prevY;
        persistPosition(prevW, prevH, prevCanonicalX, Math.max(0, prevPersistY));

        applyRememberedOrDefaultPosition();
        if (isExpanded) {
            params.width = portraitWidth;
            preExpandX = params.x;
            preExpandY = params.y;
            hasPreExpandPosition = true;
            draggedWhileExpanded = false;
            expandedHeaderOffset = measureHeaderHeight();
            params.y = Math.max(0, params.y - expandedHeaderOffset);
            if (isSettingsExpanded) {
                preSettingsY = params.y;
                hasPreSettingsPosition = true;
                draggedWhileSettingsExpanded = false;
            } else {
                preSettingsY = 0;
                hasPreSettingsPosition = false;
                draggedWhileSettingsExpanded = false;
            }
            try {
                windowManager.updateViewLayout(floatingView, params);
            } catch (Exception e) {
                Log.d(TAG, "update floating lyrics layout on display change failed", e);
            }
        } else {
            applyCollapsedWindowSize(true);
        }
        checkBoundaries();
    }

    private final Runnable rotationReapplyTask = this::handleDisplayChange;

    private void initView() {
        if (floatingView != null) return;

        updateScreenSize();

        // Use a ContextThemeWrapper to ensure theme attributes can be resolved
        Context themeContext = new android.view.ContextThemeWrapper(context, R.style.Theme_MLNetease);
        floatingView = LayoutInflater.from(themeContext).inflate(R.layout.layout_floating_lyrics, null);

        rootLayout = floatingView.findViewById(R.id.floating_window_root);
        tvLyricsCurrent = floatingView.findViewById(R.id.tv_lyrics_current);
        tvLyricsCurrentTranslation = floatingView.findViewById(R.id.tv_lyrics_current_translation);
        // Removed setSelected(true) to handle custom scrolling manually
        tvLyricsNext = floatingView.findViewById(R.id.tv_lyrics_next);
        tvLyricsNextTranslation = floatingView.findViewById(R.id.tv_lyrics_next_translation);
        tvSongTitle = floatingView.findViewById(R.id.tv_floating_song_title);
        tvSongArtist = floatingView.findViewById(R.id.tv_floating_song_artist);
        layoutHeader = floatingView.findViewById(R.id.layout_header);
        layoutControls = floatingView.findViewById(R.id.layout_controls);
        layoutSettings = floatingView.findViewById(R.id.layout_settings);

        // Controls
        View iconView = floatingView.findViewById(R.id.iv_icon);
        ImageButton btnClose = floatingView.findViewById(R.id.btn_close);
        btnTranslation = floatingView.findViewById(R.id.btn_translation);
        ImageButton btnPrev = floatingView.findViewById(R.id.btn_prev);
        btnPlay = floatingView.findViewById(R.id.btn_play);
        ImageButton btnNext = floatingView.findViewById(R.id.btn_next);
        ImageButton btnSettings = floatingView.findViewById(R.id.btn_settings);

        // Settings
        colorRed = floatingView.findViewById(R.id.color_red);
        colorBlue = floatingView.findViewById(R.id.color_blue);
        colorGreen = floatingView.findViewById(R.id.color_green);
        colorYellow = floatingView.findViewById(R.id.color_yellow);
        colorPurple = floatingView.findViewById(R.id.color_purple);
        btnFontPlus = floatingView.findViewById(R.id.btn_font_plus);
        btnFontMinus = floatingView.findViewById(R.id.btn_font_minus);

        // Apply saved settings and dynamic max widths
        updateLyricMaxWidths();
        applySettings();

        // Listeners
        iconView.setOnClickListener(v -> {
            resetAutoCollapseTimer();
            Intent intent = new Intent(context, PlayerActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            context.startActivity(intent);
            // Optionally collapse the floating window or keep it as is
            // collapse();
        });

        btnClose.setOnClickListener(v -> {
            settingsManager.setFloatingLyricsEnabled(false);
            hide();
            if (settingsActionListener != null) {
                settingsActionListener.onFloatingLyricsClosed();
            }
        });
        btnTranslation.setOnClickListener(v -> {
            resetAutoCollapseTimer();
            boolean newState = !settingsManager.isTranslationIntegrationEnabled();
            settingsManager.setTranslationIntegrationEnabled(newState);
            updateTranslationButtonState();
            onSettingChanged(MusicService.SETTINGS_UPDATE_TRANSLATION_INTEGRATION);
        });
        btnPrev.setOnClickListener(v -> {
            resetAutoCollapseTimer();
            HearingProtectionTransportController.handlePrevious(context);
        });
        btnPlay.setOnClickListener(v -> {
            resetAutoCollapseTimer();
            HearingProtectionTransportController.handlePlayPause(context);
        });
        btnNext.setOnClickListener(v -> {
            resetAutoCollapseTimer();
            HearingProtectionTransportController.handleNext(context);
        });
        btnSettings.setOnClickListener(v -> {
            resetAutoCollapseTimer();
            toggleSettings();
        });

        // Color Listeners
        colorRed.setOnClickListener(v -> {
            resetAutoCollapseTimer();
            updateColor(context.getResources().getColor(R.color.lyrics_color_red, null));
        });
        colorBlue.setOnClickListener(v -> {
            resetAutoCollapseTimer();
            updateColor(context.getResources().getColor(R.color.lyrics_color_blue, null));
        });
        colorGreen.setOnClickListener(v -> {
            resetAutoCollapseTimer();
            updateColor(context.getResources().getColor(R.color.lyrics_color_green, null));
        });
        colorYellow.setOnClickListener(v -> {
            resetAutoCollapseTimer();
            updateColor(context.getResources().getColor(R.color.lyrics_color_yellow, null));
        });
        colorPurple.setOnClickListener(v -> {
            resetAutoCollapseTimer();
            updateColor(context.getResources().getColor(R.color.lyrics_color_purple, null));
        });

        // Font Listeners
        btnFontPlus.setOnClickListener(v -> {
            resetAutoCollapseTimer();
            updateFontSize(2f);
        });
        btnFontMinus.setOnClickListener(v -> {
            resetAutoCollapseTimer();
            updateFontSize(-2f);
        });

        // Initial play button state
        updatePlayButtonState(musicPlayerManager.isPlaying());
        updateTranslationButtonState();

        // Drag & Touch Listener
        rootLayout.setOnTouchListener(new View.OnTouchListener() {
            private int initialX;
            private int initialY;
            private float initialTouchX;
            private float initialTouchY;
            private boolean isClick = false;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_OUTSIDE:
                        if (isExpanded) {
                            collapse();
                        }
                        return true;

                    case MotionEvent.ACTION_DOWN:
                        updateScreenSize();
                        initialX = params.x;
                        initialY = params.y;
                        initialTouchX = event.getRawX();
                        initialTouchY = event.getRawY();
                        isClick = true;
                        return true; // Consume event

                    case MotionEvent.ACTION_UP:
                        if (isClick) {
                            v.performClick();
                            if (!isExpanded) {
                                expand();
                            }
                        } else if (isExpanded) {
                            collapsedCenterX = params.x + portraitWidth / 2;
                            persistPosition(screenWidth, screenHeight, params.x, Math.max(0, params.y + expandedHeaderOffset));
                        } else {
                            collapsedCenterX = params.x + params.width / 2;
                            persistPosition(screenWidth, screenHeight, canonicalExpandedX(screenWidth), params.y);
                        }
                        return true;

                    case MotionEvent.ACTION_MOVE:
                        int dx = (int) (event.getRawX() - initialTouchX);
                        int dy = (int) (event.getRawY() - initialTouchY);

                        if (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop) {
                            isClick = false;
                            resetAutoCollapseTimer();
                        }

                        if (!isClick) {
                            int newX = initialX + dx;
                            int newY = initialY + dy;

                            // Check boundaries
                            // We need to measure view size to keep it inside
                            int width = floatingView.getWidth();
                            int height = floatingView.getHeight();

                            // Ensure it doesn't go off screen
                            if (newX < 0) newX = 0;
                            if (newY < 0) newY = 0;
                            if (newX + width > screenWidth) newX = screenWidth - width;
                            if (newY + height > screenHeight) newY = screenHeight - height;

                            params.x = newX;
                            params.y = newY;
                            if (isExpanded) {
                                draggedWhileExpanded = true;
                                collapsedCenterX = params.x + portraitWidth / 2;
                                if (isSettingsExpanded) {
                                    draggedWhileSettingsExpanded = true;
                                }
                            } else {
                                collapsedCenterX = params.x + params.width / 2;
                                rememberCurrentPosition(screenWidth, screenHeight);
                            }
                            if (floatingView.getWindowToken() != null) {
                                try {
                                    windowManager.updateViewLayout(floatingView, params);
                                } catch (Exception e) {
                                    Log.d(TAG, "update floating lyrics layout during drag failed", e);
                                }
                            }
                        }
                        return true;
                }
                return false;
            }
        });

        // Layout Params
        int layoutType;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            layoutType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        } else {
            layoutType = WindowManager.LayoutParams.TYPE_PHONE;
        }

        // Use portraitWidth to ensure consistent width regardless of orientation
        params = new WindowManager.LayoutParams(
                portraitWidth,
                WindowManager.LayoutParams.WRAP_CONTENT,
                layoutType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT);

        params.gravity = Gravity.TOP | Gravity.LEFT;
        applyRememberedOrDefaultPosition();
        int initialWidth = measureCollapsedWidth();
        params.width = initialWidth;
        params.x = clamp(collapsedCenterX - initialWidth / 2, 0, Math.max(0, screenWidth - initialWidth));

    }

    private void updateTranslationButtonState() {
        if (btnTranslation == null) return;
        boolean isTranslationEnabled = settingsManager.isTranslationIntegrationEnabled();
        btnTranslation.setAlpha(isTranslationEnabled ? 1.0f : 0.4f);
    }

    private void updateColor(int color) {
        settingsManager.setLyricColor(color);
        applySettings();
    }

    private void updateFontSize(float delta) {
        float currentSize = settingsManager.getLyricSize();
        float newSize = Math.max(10f, Math.min(30f, currentSize + delta));
        settingsManager.setLyricSize(newSize);
        applySettings();
        if (floatingView != null) {
            updateCurrentLyricLine();
            if (!musicPlayerManager.isPlaying()) {
                if (tvLyricsCurrent != null) tvLyricsCurrent.setScrollX(0);
                if (tvLyricsCurrentTranslation != null) tvLyricsCurrentTranslation.setScrollX(0);
            }
        }
    }

    private void applySettings() {
        int color = settingsManager.getLyricColor();
        if (color == 0) {
            color = context.getResources().getColor(R.color.lyrics_color_blue, null); // Default blue
        }
        int translationColor = ColorUtils.setAlphaComponent(color, 0xCC);

        // Font Size
        float size = settingsManager.getLyricSize();
        if (tvLyricsCurrent != null) {
            tvLyricsCurrent.setTextSize(size);
            tvLyricsCurrent.setTextColor(color);
            CharSequence currentText = tvLyricsCurrent.getText();
            currentTextWidth = currentText == null ? 0f : tvLyricsCurrent.getPaint().measureText(currentText.toString());
        }
        if (tvLyricsNext != null) {
            tvLyricsNext.setTextSize(Math.max(10f, size - 2f));
        }
        if (tvLyricsCurrentTranslation != null) {
            tvLyricsCurrentTranslation.setTextSize(Math.max(9f, size - 4f));
            tvLyricsCurrentTranslation.setTextColor(translationColor);
            CharSequence transText = tvLyricsCurrentTranslation.getText();
            currentTranslationWidth = (tvLyricsCurrentTranslation.getVisibility() == View.VISIBLE && transText != null)
                    ? tvLyricsCurrentTranslation.getPaint().measureText(transText.toString())
                    : 0f;
        }
        if (tvLyricsNextTranslation != null) {
            tvLyricsNextTranslation.setTextSize(Math.max(9f, size - 5f));
            tvLyricsNextTranslation.setTextColor(context.getResources().getColor(R.color.dim_translation_color, null));
        }

        updateColorSelection(color);
        applyCollapsedWindowSize(false);
    }

    private void updateColorSelection(int activeColor) {
        applyColorSwatch(colorRed, context.getResources().getColor(R.color.lyrics_color_red, null), activeColor);
        applyColorSwatch(colorBlue, context.getResources().getColor(R.color.lyrics_color_blue, null), activeColor);
        applyColorSwatch(colorGreen, context.getResources().getColor(R.color.lyrics_color_green, null), activeColor);
        applyColorSwatch(colorYellow, context.getResources().getColor(R.color.lyrics_color_yellow, null), activeColor);
        applyColorSwatch(colorPurple, context.getResources().getColor(R.color.lyrics_color_purple, null), activeColor);
    }

    private void applyColorSwatch(View swatch, int swatchColor, int activeColor) {
        if (swatch == null) return;
        float density = context.getResources().getDisplayMetrics().density;
        int insetPx = Math.round(6f * density);
        boolean selected = swatchColor == activeColor;

        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(swatchColor);
        if (selected) {
            circle.setStroke(Math.round(2.5f * density), Color.WHITE);
        }
        swatch.setBackground(new InsetDrawable(circle, insetPx));
        swatch.setSelected(selected);
    }

    public void show() {
        if (!settingsManager.isFloatingLyricsEnabled()) return;
        if (isAppVisible) return; // Do not show if app is visible
        if (!android.provider.Settings.canDrawOverlays(context)) return;
        if (musicPlayerManager.getCurrentSong() == null) return; // Nothing to show without a current song
        if (floatingView != null && floatingView.getWindowToken() != null) {
            // Already showing, just update settings and return
            applySettings();
            updateCurrentLyricLine();
            startLyricUpdates();
            return;
        }

        initView();
        try {
            windowManager.addView(floatingView, params);
        } catch (Exception e) {
            Log.w(TAG, "add floating lyrics view failed", e);
            hide();
            return;
        }

        // Update lyrics immediately
        updateLyrics(musicPlayerManager.getCurrentLyric(), musicPlayerManager.getCurrentTLyric());
        updateSongInfo(musicPlayerManager.getCurrentSong());
        startLyricUpdates();
    }

    public void hide() {
        if (floatingView != null) {
            if (isExpanded && draggedWhileExpanded) {
                updateScreenSize();
                params.y = Math.max(0, params.y + expandedHeaderOffset);
                persistCurrentPosition(screenWidth, screenHeight);
            }
            try {
                windowManager.removeView(floatingView);
            } catch (Exception e) {
                Log.d(TAG, "remove floating lyrics view failed", e);
            }
        }
        stopLyricUpdates();
        handler.removeCallbacks(autoCollapseTask);
        handler.removeCallbacks(rotationReapplyTask);
        clearViewReferences();
        currentLyrics = null;
        isExpanded = false;
        isSettingsExpanded = false;
        preExpandX = 0;
        preExpandY = 0;
        hasPreExpandPosition = false;
        draggedWhileExpanded = false;
        preSettingsY = 0;
        hasPreSettingsPosition = false;
        draggedWhileSettingsExpanded = false;
        expandedHeaderOffset = 0;
    }

    private void clearViewReferences() {
        floatingView = null;
        rootLayout = null;
        tvLyricsCurrent = null;
        tvLyricsCurrentTranslation = null;
        tvLyricsNext = null;
        tvLyricsNextTranslation = null;
        tvSongTitle = null;
        tvSongArtist = null;
        layoutHeader = null;
        layoutControls = null;
        layoutSettings = null;
        colorRed = null;
        colorBlue = null;
        colorGreen = null;
        colorYellow = null;
        colorPurple = null;
        btnFontPlus = null;
        btnFontMinus = null;
        btnTranslation = null;
        btnPlay = null;
    }

    private int measureHeaderHeight() {
        if (layoutHeader == null || rootLayout == null) return 0;
        int contentWidth = Math.max(0, portraitWidth - rootLayout.getPaddingLeft() - rootLayout.getPaddingRight());
        int widthSpec = View.MeasureSpec.makeMeasureSpec(contentWidth, View.MeasureSpec.EXACTLY);
        int heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        layoutHeader.measure(widthSpec, heightSpec);
        return layoutHeader.getMeasuredHeight();
    }

    private void expand() {
        if (isExpanded) return;
        isExpanded = true;
        preExpandX = params.x;
        preExpandY = params.y;
        hasPreExpandPosition = true;
        draggedWhileExpanded = false;

        layoutHeader.setVisibility(View.VISIBLE);
        layoutControls.setVisibility(View.VISIBLE);

        // Background semi-transparent with rounded corners
        rootLayout.setBackgroundResource(R.drawable.bg_floating_window);

        expandedHeaderOffset = measureHeaderHeight();
        params.width = portraitWidth;
        params.x = canonicalExpandedX(screenWidth);
        if (expandedHeaderOffset > 0) {
            params.y = Math.max(0, params.y - expandedHeaderOffset);
        }
        if (floatingView != null && floatingView.getWindowToken() != null) {
            try {
                windowManager.updateViewLayout(floatingView, params);
            } catch (Exception e) {
                Log.d(TAG, "update floating lyrics layout on expand failed", e);
            }
        }

        // Check boundaries
        rootLayout.post(() -> checkBoundaries());

        // Start auto-collapse timer
        resetAutoCollapseTimer();
    }

    private void collapse() {
        if (!isExpanded) return;
        isExpanded = false;
        isSettingsExpanded = false;
        layoutHeader.setVisibility(View.GONE);
        layoutControls.setVisibility(View.GONE);
        layoutSettings.setVisibility(View.GONE);

        // Background transparent
        rootLayout.setBackgroundColor(Color.TRANSPARENT);

        if (floatingView != null && floatingView.getWindowToken() != null) {
            updateScreenSize();
            int newWidth = measureCollapsedWidth();
            if (hasPreExpandPosition && !draggedWhileExpanded) {
                params.x = clamp(preExpandX, 0, Math.max(0, screenWidth - newWidth));
                params.y = preExpandY;
            } else {
                collapsedCenterX = params.x + portraitWidth / 2;
                params.x = clamp(collapsedCenterX - newWidth / 2, 0, Math.max(0, screenWidth - newWidth));
                if (expandedHeaderOffset > 0) {
                    params.y += expandedHeaderOffset;
                }
            }
            if (params.y < 0) params.y = 0;
            params.width = newWidth;
            try {
                windowManager.updateViewLayout(floatingView, params);
            } catch (Exception e) {
                Log.d(TAG, "update floating lyrics layout on collapse failed", e);
            }
            if (draggedWhileExpanded) {
                persistPosition(screenWidth, screenHeight, canonicalExpandedX(screenWidth), params.y);
            }
            rootLayout.post(() -> checkBoundaries());
        }

        expandedHeaderOffset = 0;
        preExpandX = 0;
        hasPreExpandPosition = false;
        draggedWhileExpanded = false;
        preSettingsY = 0;
        hasPreSettingsPosition = false;
        draggedWhileSettingsExpanded = false;

        // Cancel auto-collapse timer
        handler.removeCallbacks(autoCollapseTask);
    }

    private void toggleSettings() {
        if (!isExpanded) return;
        isSettingsExpanded = !isSettingsExpanded;
        if (isSettingsExpanded) {
            preSettingsY = params.y;
            hasPreSettingsPosition = true;
            draggedWhileSettingsExpanded = false;
            layoutSettings.setVisibility(View.VISIBLE);
        } else {
            layoutSettings.setVisibility(View.GONE);
            if (hasPreSettingsPosition && !draggedWhileSettingsExpanded
                    && floatingView != null && floatingView.getWindowToken() != null) {
                params.y = Math.max(0, preSettingsY);
                try {
                    windowManager.updateViewLayout(floatingView, params);
                } catch (Exception e) {
                    Log.d(TAG, "restore floating lyrics layout after closing settings failed", e);
                }
            }
            preSettingsY = 0;
            hasPreSettingsPosition = false;
            draggedWhileSettingsExpanded = false;
        }
        rootLayout.post(() -> checkBoundaries());
    }

    private void checkBoundaries() {
        if (floatingView == null || floatingView.getWindowToken() == null) return;

        // Update screen size in case of orientation change
        updateScreenSize();

        boolean changed = false;

        int targetWidth = isExpanded ? portraitWidth : measureCollapsedWidth();
        if (params.width != targetWidth) {
            params.width = targetWidth;
            changed = true;
        }

        int width = floatingView.getWidth();
        int height = floatingView.getHeight();

        // If width or height is 0, the view hasn't been laid out yet.
        // Post again to check when it's ready.
        if (width == 0 || height == 0) {
            rootLayout.postDelayed(this::checkBoundaries, 50);
            return;
        }

        int effectiveWidth = params.width > 0 ? params.width : width;
        if (params.x + effectiveWidth > screenWidth) {
            params.x = Math.max(0, screenWidth - effectiveWidth);
            changed = true;
        }
        if (params.y + height > screenHeight) {
            params.y = Math.max(0, screenHeight - height);
            changed = true;
        }
        if (params.x < 0) { params.x = 0; changed = true; }
        if (params.y < 0) { params.y = 0; changed = true; }

        if (changed) {
            try {
                windowManager.updateViewLayout(floatingView, params);
            } catch (Exception e) {
                Log.d(TAG, "update floating lyrics layout failed", e);
            }
        }
    }

    public void onConfigurationChanged() {
        if (floatingView != null && floatingView.getWindowToken() != null) {
            handleDisplayChange();
            // The config callback may run before the display reports the new
            // rotation, so re-check on the next frame and once more after the
            // rotation has fully settled.
            handler.removeCallbacks(rotationReapplyTask);
            rootLayout.post(rotationReapplyTask);
            handler.postDelayed(rotationReapplyTask, 250);
        }
    }

    public void updateLyrics(String lyrics, String tlyrics) {
        if (settingsManager.isTranslationIntegrationEnabled()) {
            currentLyrics = LyricsUtils.mergeLyricsWithTranslation(lyrics, tlyrics);
        } else {
            currentLyrics = LyricsUtils.parseLyrics(lyrics);
        }

        // Add song title and artist at 00:00.000 if not present
        Song song = musicPlayerManager.getCurrentSong();
        if (song != null) {
            boolean hasStartLyric = false;
            if (!currentLyrics.isEmpty()) {
                LyricLine first = currentLyrics.get(0);
                if (first.time == 0) {
                    hasStartLyric = true;
                }
            }

            if (!hasStartLyric) {
                String text = song.name + "  " + song.artists;
                // Add to the beginning of the list
                currentLyrics.add(0, new LyricLine(0, text));
            }
        }

        currentLyricIndex = -1;
        if (floatingView != null) {
            updateCurrentLyricLine();
        }
    }

    public void onSongChanged(Song song) {
        currentLyrics = null;
        currentLyricIndex = -1;
        if (song == null) {
            // The queue was emptied: take the overlay down instead of showing
            // "No Music" (and do not let it reappear when the app goes to the
            // background, see show()).
            hide();
            return;
        }
        updateSongInfo(song);
        showLyricMessage(R.string.hint_loading);
    }

    public void updateSongInfo(Song song) {
        if (tvSongTitle != null) {
            tvSongTitle.setText(song == null ? context.getString(R.string.no_music) : song.name);
        }
        if (tvSongArtist != null) {
            tvSongArtist.setText(song == null ? "" : song.artists);
        }
    }

    private void startLyricUpdates() {
        if (lyricUpdateTask != null) return;
        // Power optimization: do not run the 50ms polling loop while paused, while
        // the screen is off, or behind the keyguard (the overlay is invisible in all
        // three states). USER_PRESENT restarts the loop after unlock.
        // Still paint the current line once so the overlay reflects the latest state.
        if (!musicPlayerManager.isPlaying() || !screenOn || isKeyguardShowing()) {
            updateCurrentLyricLine();
            return;
        }
        lyricUpdateTask = new Runnable() {
            @Override
            public void run() {
                // Defensive: if playback was paused, the screen turned off, or the
                // keyguard engaged (power-menu Lockdown locks with the screen still
                // on, firing neither SCREEN_OFF nor USER_PRESENT) between scheduled
                // ticks, stop here. USER_PRESENT restarts the loop after unlock.
                if (!musicPlayerManager.isPlaying() || !screenOn || isKeyguardShowing()) {
                    lyricUpdateTask = null;
                    return;
                }
                updateCurrentLyricLine();
                handler.postDelayed(this, 50); // Update frequently for smooth scrolling
            }
        };
        handler.post(lyricUpdateTask);
    }

    private void stopLyricUpdates() {
        if (lyricUpdateTask != null) {
            handler.removeCallbacks(lyricUpdateTask);
            lyricUpdateTask = null;
        }
    }

    private void resetAutoCollapseTimer() {
        handler.removeCallbacks(autoCollapseTask);
        if (isExpanded) {
            handler.postDelayed(autoCollapseTask, AUTO_COLLAPSE_DELAY);
        }
    }

    private void updateCurrentLyricLine() {
        if (musicPlayerManager.getCurrentSong() == null) {
            showLyricMessage(R.string.no_music);
            return;
        }

        if (currentLyrics == null || currentLyrics.isEmpty()) {
            showLyricMessage(R.string.no_lyrics);
            return;
        }

        int pos = musicPlayerManager.getCurrentPosition();
        int newIndex = -1;

        // Optimization: start searching from current index if valid
        int searchStartIndex = (currentLyricIndex != -1 && currentLyricIndex < currentLyrics.size()
                && currentLyrics.get(currentLyricIndex).time <= pos) ? currentLyricIndex : 0;

        for (int i = searchStartIndex; i < currentLyrics.size(); i++) {
            if (currentLyrics.get(i).time > pos) {
                break;
            }
            newIndex = i;
        }

        if (newIndex != -1) {
            // Update text if index changed
            if (newIndex != currentLyricIndex) {
                currentLyricIndex = newIndex;
                LyricLine currentLine = currentLyrics.get(currentLyricIndex);
                String text = currentLine.text;
                boolean showTranslation = settingsManager.isTranslationIntegrationEnabled();
                int highlightColor = settingsManager.getLyricColor();
                if (highlightColor == 0) highlightColor = context.getResources().getColor(R.color.lyrics_color_blue, null); // Default
                int dimTranslationColor = context.getResources().getColor(R.color.dim_translation_color, null);

                if (tvLyricsCurrent != null) {
                    tvLyricsCurrent.setText(text);
                    tvLyricsCurrent.setTextColor(highlightColor);
                    tvLyricsCurrent.setScrollX(0);
                    currentTextWidth = tvLyricsCurrent.getPaint().measureText(text);
                }

                if (tvLyricsCurrentTranslation != null) {
                    if (showTranslation && !TextUtils.isEmpty(currentLine.translation)) {
                        tvLyricsCurrentTranslation.setText(currentLine.translation);
                        tvLyricsCurrentTranslation.setTextColor(ColorUtils.setAlphaComponent(highlightColor, 0xCC));
                        tvLyricsCurrentTranslation.setVisibility(View.VISIBLE);
                        currentTranslationWidth = tvLyricsCurrentTranslation.getPaint().measureText(currentLine.translation);
                    } else {
                        tvLyricsCurrentTranslation.setText("");
                        tvLyricsCurrentTranslation.setVisibility(View.GONE);
                        currentTranslationWidth = 0;
                    }
                    tvLyricsCurrentTranslation.setScrollX(0);
                } else {
                    currentTranslationWidth = 0;
                }

                if (tvLyricsNext != null) {
                    if (currentLyricIndex + 1 < currentLyrics.size()) {
                        tvLyricsNext.setText(currentLyrics.get(currentLyricIndex + 1).text);
                    } else {
                        tvLyricsNext.setText("");
                    }
                }

                if (tvLyricsNextTranslation != null) {
                    tvLyricsNextTranslation.setTextColor(dimTranslationColor);
                    if (currentLyricIndex + 1 < currentLyrics.size()) {
                        LyricLine nextLine = currentLyrics.get(currentLyricIndex + 1);
                        if (showTranslation && !TextUtils.isEmpty(nextLine.translation)) {
                            tvLyricsNextTranslation.setText(nextLine.translation);
                            tvLyricsNextTranslation.setVisibility(View.VISIBLE);
                        } else {
                            tvLyricsNextTranslation.setText("");
                            tvLyricsNextTranslation.setVisibility(View.GONE);
                        }
                    } else {
                        tvLyricsNextTranslation.setText("");
                        tvLyricsNextTranslation.setVisibility(View.GONE);
                    }
                }

                applyCollapsedWindowSize(false);
            }

            // Calculate scrolling
            long posInMs = (long) pos;
            long startTime = currentLyrics.get(currentLyricIndex).time;
            long endTime = (currentLyricIndex + 1 < currentLyrics.size()) ?
                    currentLyrics.get(currentLyricIndex + 1).time :
                    startTime + 5000; // Default 5s for last line
            long duration = endTime - startTime;

            if (tvLyricsCurrent != null) {
                tvLyricsCurrent.setScrollX(calculateScrollX(tvLyricsCurrent, currentTextWidth, posInMs, startTime, duration));
            }
            if (tvLyricsCurrentTranslation != null && tvLyricsCurrentTranslation.getVisibility() == View.VISIBLE) {
                tvLyricsCurrentTranslation.setScrollX(calculateScrollX(tvLyricsCurrentTranslation, currentTranslationWidth, posInMs, startTime, duration));
            }
        }
    }

    private void showLyricMessage(int messageResId) {
        currentTextWidth = 0f;
        currentTranslationWidth = 0f;
        if (tvLyricsCurrent != null) {
            tvLyricsCurrent.setText(messageResId);
            tvLyricsCurrent.setScrollX(0);
        }
        if (tvLyricsCurrentTranslation != null) {
            tvLyricsCurrentTranslation.setText("");
            tvLyricsCurrentTranslation.setVisibility(View.GONE);
            tvLyricsCurrentTranslation.setScrollX(0);
        }
        if (tvLyricsNext != null) {
            tvLyricsNext.setText("");
        }
        if (tvLyricsNextTranslation != null) {
            tvLyricsNextTranslation.setText("");
            tvLyricsNextTranslation.setVisibility(View.GONE);
        }
        applyCollapsedWindowSize(false);
    }

    private int calculateScrollX(TextView textView, float textWidth, long pos, long startTime, long duration) {
        if (duration <= 0) return 0;

        // Use pre-measured text width to avoid frequent allocations in the loop
        int viewWidth = textView.getWidth();
        int contentWidth = 0;
        float maxScroll = 0;

        if (viewWidth > 0) {
            contentWidth = viewWidth - textView.getPaddingLeft() - textView.getPaddingRight();
            maxScroll = Math.max(0, textWidth - contentWidth);
        }

        if (maxScroll <= 0) return 0;

        long defaultDelay = 1000; // 1 second
        long minDelay = 200;      // 0.2 second

        // Calculate comfortable scrolling speed
        // Assume a fast but readable speed: 0.4 px/ms (400 px/s)
        float speedThreshold = 0.4f;

        // Minimum time required to scroll the full distance at threshold speed
        long minScrollTime = (long) (maxScroll / speedThreshold);

        // Remaining time for delays
        long availableDelay = duration - minScrollTime;

        long startDelay, endDelay;

        if (availableDelay >= defaultDelay * 2) {
            // Plenty of time, use default delays
            startDelay = defaultDelay;
            endDelay = defaultDelay;
        } else if (availableDelay > minDelay * 2) {
            // Moderate time, split remaining time
            startDelay = availableDelay / 2;
            endDelay = availableDelay / 2;
        } else {
            // Tight time, use minimum delays and force faster scrolling
            startDelay = Math.min(minDelay, duration / 4);
            endDelay = startDelay;
        }

        long scrollDuration = duration - startDelay - endDelay;
        if (scrollDuration <= 0) scrollDuration = 1; // Prevent divide by zero

        long currentPosWithinLine = pos - startTime;
        float progress = 0f;

        if (currentPosWithinLine <= startDelay) {
            progress = 0f;
        } else if (currentPosWithinLine >= (duration - endDelay)) {
            progress = 1f;
        } else {
            progress = (float) (currentPosWithinLine - startDelay) / scrollDuration;
        }

        if (progress < 0) progress = 0;
        if (progress > 1) progress = 1;

        return (int) (maxScroll * progress);
    }

    private void updatePlayButtonState(boolean isPlaying) {
        if (btnPlay != null) {
            btnPlay.setImageResource(isPlaying ? R.drawable.ic_pause : R.drawable.ic_play);
            btnPlay.setContentDescription(context.getString(isPlaying ? R.string.pause : R.string.play));
        }
    }

    // Call this when user toggles the feature or updates related settings
    public void onSettingChanged() {
        onSettingChanged(MusicService.SETTINGS_UPDATE_ALL_RUNTIME);
    }

    public void onSettingChanged(int updateMask) {
        boolean floatingToggled = (updateMask & MusicService.SETTINGS_UPDATE_FLOATING_LYRICS) != 0;
        boolean appearanceChanged = (updateMask & MusicService.SETTINGS_UPDATE_LYRIC_APPEARANCE) != 0;
        boolean translationChanged = (updateMask & MusicService.SETTINGS_UPDATE_TRANSLATION_INTEGRATION) != 0;

        if (floatingToggled && !settingsManager.isFloatingLyricsEnabled()) {
            hide();
            return;
        }

        boolean wasShowing = floatingView != null && floatingView.getWindowToken() != null;
        if (floatingToggled && !wasShowing) {
            show();
            return;
        }

        if (!wasShowing) {
            return;
        }

        if (appearanceChanged) {
            applySettings();
            updateCurrentLyricLine();
            if (!musicPlayerManager.isPlaying()) {
                if (tvLyricsCurrent != null) tvLyricsCurrent.setScrollX(0);
                if (tvLyricsCurrentTranslation != null) tvLyricsCurrentTranslation.setScrollX(0);
            }
        }
        if (translationChanged) {
            updateTranslationButtonState();
            updateLyrics(musicPlayerManager.getCurrentLyric(), musicPlayerManager.getCurrentTLyric());
        }
    }

    public void release() {
        hide();
        try {
            context.unregisterReceiver(screenStateReceiver);
        } catch (IllegalArgumentException ignored) {
            // Receiver already unregistered.
        }
        musicPlayerManager.removeOnPlaybackStateChangedListener(playbackStateListener);
        musicPlayerManager.removeOnSeekListener(seekListener);
    }
}
