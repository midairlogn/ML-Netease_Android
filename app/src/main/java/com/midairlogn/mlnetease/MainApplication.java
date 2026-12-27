package com.midairlogn.mlnetease;

import android.app.Application;
import android.app.Activity;
import android.os.Bundle;

import androidx.appcompat.app.AppCompatDelegate;

import com.midairlogn.mlnetease.download.core.DownloadTaskManager;
import com.midairlogn.mlnetease.image.ImageManager;
import com.midairlogn.mlnetease.settings.SettingsManager;
import com.midairlogn.mlnetease.sharing.ShareCacheCleaner;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class MainApplication extends Application implements Application.ActivityLifecycleCallbacks {

    private int activityCount = 0;
    private List<AppVisibilityListener> listeners = new CopyOnWriteArrayList<>();
    private android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable notifyRunnable;
    private boolean shareCacheCleanupQueued;

    public interface AppVisibilityListener {
        void onAppVisibilityChanged(boolean isForeground);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        AppCompatDelegate.setDefaultNightMode(
                SettingsManager.resolveNightMode(new SettingsManager(this).getAppTheme()));
        registerActivityLifecycleCallbacks(this);
        DownloadTaskManager taskManager = DownloadTaskManager.getInstance(this);
        if (taskManager.hasWaitingOrActiveWork()) {
            taskManager.ensureServiceRunning();
        }
    }

    public void addAppVisibilityListener(AppVisibilityListener listener) {
        listeners.add(listener);
    }

    public void removeAppVisibilityListener(AppVisibilityListener listener) {
        listeners.remove(listener);
    }

    public boolean isAppForeground() {
        return activityCount > 0;
    }

    private void notifyListeners() {
        if (notifyRunnable != null) {
            handler.removeCallbacks(notifyRunnable);
        }

        notifyRunnable = () -> {
            boolean isForeground = activityCount > 0;
            for (AppVisibilityListener listener : listeners) {
                listener.onAppVisibilityChanged(isForeground);
            }
            notifyRunnable = null;
        };

        // Small delay to debounce visibility changes during activity recreation/rotation
        handler.postDelayed(notifyRunnable, 300);
    }

    @Override
    public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}

    @Override
    public void onActivityStarted(Activity activity) {
        activityCount++;
        notifyListeners();
    }

    @Override
    public void onActivityResumed(Activity activity) {
        if (shareCacheCleanupQueued) {
            return;
        }
        shareCacheCleanupQueued = true;
        handler.postDelayed(() -> ShareCacheCleaner.cleanupExpiredAsync(this), 15_000L);
    }

    @Override
    public void onActivityPaused(Activity activity) {}

    @Override
    public void onActivityStopped(Activity activity) {
        activityCount--;
        if (!activity.isChangingConfigurations()) {
            notifyListeners();
        }
    }

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

    @Override
    public void onActivityDestroyed(Activity activity) {}

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        ImageManager.trimMemoryIfInitialized(level);
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        ImageManager.clearMemoryCacheIfInitialized();
    }
}
