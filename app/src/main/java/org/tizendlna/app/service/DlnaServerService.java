package org.tizendlna.app.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import org.tizendlna.app.MainActivity;
import org.tizendlna.app.R;
import org.tizendlna.app.dlna.SsdpAdvertiser;
import org.tizendlna.app.dlna.SsdpDiscovery;
import org.tizendlna.app.dlna.TizenDlnaServer;
import org.tizendlna.app.dlna.TvController;
import org.tizendlna.app.model.MediaItem;
import org.tizendlna.app.model.TvDevice;
import org.tizendlna.app.net.NetworkUtils;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Foreground service keeping the zero-copy DLNA HTTP server, SSDP DMS, and active playback
 * session alive across short pauses and multi-day/week background pauses until the app is quit.
 */
public final class DlnaServerService extends Service {
    private static final String TAG = "DlnaServerService";
    private static final String CHANNEL_ID = "tizen_dlna_server";
    private static final int NOTIFICATION_ID = 1001;

    public static final String PREFS_NAME = "tizendlna_prefs";
    private static final String KEY_LAST_TV_UDN = "last_tv_udn";

    // Session-scoped keys (persisted across background OOM kills, wiped on Quit / task swipe-close)
    private static final String KEY_SESS_ITEM_PATH = "sess_item_path";
    private static final String KEY_SESS_POS_MS = "sess_pos_ms";
    private static final String KEY_SESS_DUR_MS = "sess_dur_ms";
    private static final String KEY_SESS_TV_UDN = "sess_tv_udn";
    private static final String KEY_SESS_TV_NAME = "sess_tv_name";
    private static final String KEY_SESS_TV_MFR = "sess_tv_mfr";
    private static final String KEY_SESS_TV_MODEL = "sess_tv_model";
    private static final String KEY_SESS_TV_IP = "sess_tv_ip";
    private static final String KEY_SESS_TV_AV_URL = "sess_tv_av_url";
    private static final String KEY_SESS_TV_RC_URL = "sess_tv_rc_url";
    private static final String KEY_SESS_POSITIONS_TABLE = "sess_positions_table";

    private static final long LOCK_IDLE_RELEASE_MS = 45_000L;
    private static final long LOCK_PAUSED_SESSION_RELEASE_MS = 30 * 60_000L; // 30 min zero-drop pause window
    private static final long PERSIST_THROTTLE_MS = 5_000L;

    public static final String ACTION_STOP_SERVER = "org.tizendlna.app.ACTION_STOP_SERVER";
    public static final String ACTION_TOGGLE_PLAY_PAUSE = "org.tizendlna.app.ACTION_TOGGLE_PLAY_PAUSE";

    public static final class SessionSnapshot {
        public final boolean serverRunning;
        public final String hostIp;
        public final int port;
        public final TvDevice selectedTv;
        public final MediaItem item;
        public final boolean playing;
        public final boolean transitioning;
        public final long positionMs;
        public final long durationMs;
        public final int volume;

        SessionSnapshot(
                boolean serverRunning,
                String hostIp,
                int port,
                TvDevice selectedTv,
                MediaItem item,
                boolean playing,
                boolean transitioning,
                long positionMs,
                long durationMs,
                int volume
        ) {
            this.serverRunning = serverRunning;
            this.hostIp = hostIp;
            this.port = port;
            this.selectedTv = selectedTv;
            this.item = item;
            this.playing = playing;
            this.transitioning = transitioning;
            this.positionMs = positionMs;
            this.durationMs = durationMs;
            this.volume = volume;
        }
    }

    public interface StateListener {
        void onSessionChanged(SessionSnapshot snapshot);
        void onDiscoveredTvsUpdated(List<TvDevice> tvs, TvDevice selected);
        void onToastMessage(String message);
    }

    public final class LocalBinder extends Binder {
        public DlnaServerService getService() {
            return DlnaServerService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final TizenDlnaServer dlnaServer = new TizenDlnaServer();

    private final ExecutorService controlExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "tizendlna-ctrl");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService pollExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "tizendlna-poll");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean pollInFlight = new AtomicBoolean(false);

    private SharedPreferences prefs;
    private SsdpAdvertiser ssdpAdvertiser;
    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock multicastLock;
    private PowerManager.WakeLock wakeLock;
    private ConnectivityManager.NetworkCallback wifiCallback;

    private volatile StateListener stateListener;
    private volatile boolean uiVisible;
    private volatile boolean hasWifi = true;

    // Session state (kept until Quit or app task swiped away)
    private final ConcurrentHashMap<Long, Long> sessionPositions = new ConcurrentHashMap<>();
    private volatile TvDevice selectedTv;
    private volatile MediaItem currentItem;
    private volatile boolean activePlaying;
    private volatile boolean transitioning;
    private volatile boolean tvPausedOnOurStream;
    private volatile long currentPositionMs;
    private volatile long currentDurationMs;
    private volatile int currentVolume = -1;
    private long lastPersistUptimeMs;
    private int consecutiveStoppedPolls;
    private int consecutiveFailedPolls;

    private final Runnable releaseIdleLocksRunnable = () -> {
        if (!activePlaying && !transitioning && !dlnaServer.hasActiveStreams()) {
            releaseLocks();
        }
    };

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            mainHandler.removeCallbacks(this);
            final TvDevice tv = selectedTv;
            final MediaItem item = currentItem;
            if (!dlnaServer.isRunning() || tv == null || item == null || !hasWifi) {
                return;
            }
            if (transitioning) {
                mainHandler.postDelayed(this, 1000L);
                return;
            }
            // Do not poll in the background while paused — saves 100% battery across multi-day pauses.
            if (!activePlaying && (!uiVisible || !tvPausedOnOurStream)) {
                return;
            }

            if (pollInFlight.compareAndSet(false, true)) {
                pollExecutor.execute(() -> {
                    try {
                        TvController.PlaybackStatus st = TvController.pollStatus(tv);
                        mainHandler.post(() -> handlePolledStatus(item, st));
                    } catch (IOException e) {
                        mainHandler.post(DlnaServerService.this::handlePollFailure);
                    } finally {
                        pollInFlight.set(false);
                    }
                });
            }

            long nextDelayMs;
            if (activePlaying) {
                nextDelayMs = uiVisible ? 1000L : 3000L;
            } else {
                nextDelayMs = 2500L;
            }
            mainHandler.postDelayed(this, nextDelayMs);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        createNotificationChannel();
        restorePersistedSession();
        dlnaServer.setStreamActivityListener(active -> mainHandler.post(() -> {
            updatePowerLocks();
            // If user resumed playback using the physical Samsung TV remote while paused, wake poller
            if (active && currentItem != null && !activePlaying && !transitioning) {
                tvPausedOnOurStream = true;
                schedulePollerImmediate();
            }
        }));
        registerWifiCallback();
        startServerInternal();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String action = intent.getAction();
            if (ACTION_STOP_SERVER.equals(action)) {
                stopServerAndService();
                return START_NOT_STICKY;
            }
            if (ACTION_TOGGLE_PLAY_PAUSE.equals(action)) {
                togglePlayPause();
                return START_STICKY;
            }
        }
        if (!dlnaServer.isRunning()) {
            startServerInternal();
        } else {
            refreshHostIp();
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // User swiped the app closed from Recents: treat as closing the app session.
        quitAndClearSession();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        Log.w(TAG, "Foreground service timeout reached (type=" + fgsType + "), persisting session cleanly");
        persistSessionNow();
        stopServerInternal();
        stopForeground(STOP_FOREGROUND_REMOVE);
        notifySessionChanged();
        stopSelf();
    }

    @Override
    public void onDestroy() {
        dlnaServer.setStreamActivityListener(null);
        mainHandler.removeCallbacks(releaseIdleLocksRunnable);
        mainHandler.removeCallbacks(pollRunnable);
        unregisterWifiCallback();
        stopServerInternal();
        pollExecutor.shutdownNow();
        controlExecutor.shutdownNow();
        super.onDestroy();
    }

    public static void clearPersistedSession(Context context) {
        SharedPreferences sp = context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        clearSessionKeys(sp.edit()).apply();
    }

    private static SharedPreferences.Editor clearSessionKeys(SharedPreferences.Editor ed) {
        return ed.remove(KEY_SESS_ITEM_PATH)
                .remove(KEY_SESS_POS_MS)
                .remove(KEY_SESS_DUR_MS)
                .remove(KEY_SESS_TV_UDN)
                .remove(KEY_SESS_TV_NAME)
                .remove(KEY_SESS_TV_MFR)
                .remove(KEY_SESS_TV_MODEL)
                .remove(KEY_SESS_TV_IP)
                .remove(KEY_SESS_TV_AV_URL)
                .remove(KEY_SESS_TV_RC_URL)
                .remove(KEY_SESS_POSITIONS_TABLE);
    }

    public void setStateListener(StateListener listener) {
        this.stateListener = listener;
        if (listener != null) {
            listener.onSessionChanged(getSnapshot());
        }
    }

    public void setUiVisible(boolean visible) {
        this.uiVisible = visible;
        if (visible && currentItem != null && selectedTv != null && dlnaServer.isRunning()) {
            schedulePollerImmediate();
        } else if (!visible && !activePlaying) {
            mainHandler.removeCallbacks(pollRunnable);
        }
    }

    public SessionSnapshot getSnapshot() {
        return new SessionSnapshot(
                dlnaServer.isRunning(),
                dlnaServer.getHostIp(),
                dlnaServer.getPort(),
                selectedTv,
                currentItem,
                activePlaying,
                transitioning,
                currentPositionMs,
                currentDurationMs,
                currentVolume
        );
    }

    public TizenDlnaServer getServer() {
        return dlnaServer;
    }

    public boolean isServerRunning() {
        return dlnaServer.isRunning();
    }

    public TvDevice getSelectedTv() {
        return selectedTv;
    }

    public void setSelectedTv(TvDevice tv) {
        TvDevice prev = this.selectedTv;
        this.selectedTv = tv;
        if (prev == null || tv == null || !prev.udn.equals(tv.udn)) {
            this.currentVolume = -1;
            if (currentItem != null && !activePlaying) {
                this.tvPausedOnOurStream = false;
            }
        }
        persistSessionNow();
        notifySessionChanged();
        if (uiVisible && currentItem != null && tv != null && activePlaying) {
            schedulePollerImmediate();
        }
    }

    /**
     * Updates the selected TV when SSDP scan discovers it (including when its DHCP IP changed).
     */
    public void onTvsDiscovered(List<TvDevice> tvs, String preferredUdn) {
        if (tvs == null || tvs.isEmpty()) return;
        TvDevice cur = this.selectedTv;
        TvDevice matched = null;
        if (cur != null) {
            matched = findTvByUdn(tvs, cur.udn);
        }
        if (matched == null && preferredUdn != null) {
            matched = findTvByUdn(tvs, preferredUdn);
        }
        if (matched == null && cur == null) {
            matched = tvs.get(0);
        }
        if (matched != null) {
            this.selectedTv = matched;
            persistSessionNow();
            notifySessionChanged();
        }
    }

    public void startServer() {
        if (!dlnaServer.isRunning()) {
            startServerInternal();
        } else {
            refreshHostIp();
        }
    }

    public void stopServer() {
        final TvDevice tv = selectedTv;
        if (tv != null && activePlaying) {
            controlExecutor.execute(() -> {
                try {
                    TvController.stop(tv);
                } catch (Exception ignored) {
                }
            });
        }
        activePlaying = false;
        transitioning = false;
        tvPausedOnOurStream = false;
        mainHandler.removeCallbacks(pollRunnable);
        persistSessionNow();
        stopServerInternal();
        stopForeground(STOP_FOREGROUND_REMOVE);
        notifySessionChanged();
    }

    public void stopServerAndService() {
        stopServer();
        stopSelf();
    }

    /**
     * Explicit app Quit / swipe-close: stops TV playback, wipes all saved session positions,
     * and shuts down the DLNA server & foreground service.
     */
    public void quitAndClearSession() {
        final TvDevice tv = selectedTv;
        final boolean shouldStopTv = (tv != null && (activePlaying || tvPausedOnOurStream));
        mainHandler.removeCallbacks(pollRunnable);
        sessionPositions.clear();
        currentItem = null;
        activePlaying = false;
        transitioning = false;
        tvPausedOnOurStream = false;
        currentPositionMs = 0L;
        currentDurationMs = 0L;
        dlnaServer.clearPinnedItem();
        if (prefs != null) {
            clearSessionKeys(prefs.edit()).apply();
        }
        if (shouldStopTv) {
            Thread stopThread = new Thread(() -> {
                try {
                    TvController.stop(tv);
                } catch (Exception ignored) {
                }
            }, "dlna-quit-stop");
            stopThread.setDaemon(true);
            stopThread.start();
        }
        stopServerInternal();
        stopForeground(STOP_FOREGROUND_REMOVE);
        notifySessionChanged();
        stopSelf();
    }

    public void refreshHostIp() {
        String ip = NetworkUtils.getLocalWifiIpv4(this);
        if (ip != null) {
            hasWifi = true;
            boolean changed = !ip.equals(dlnaServer.getHostIp());
            if (changed) {
                dlnaServer.setHostIp(ip);
                if (dlnaServer.isRunning()) {
                    restartSsdpAdvertiserAsync();
                }
                refreshNotification();
                notifySessionChanged();
            } else if (dlnaServer.isRunning() && ssdpAdvertiser == null) {
                restartSsdpAdvertiserAsync();
            }
        }
    }

    public void castMedia(MediaItem item) {
        if (item == null) return;
        if (!dlnaServer.isRunning()) {
            postToast("Start the DLNA server first");
            return;
        }
        // Save outgoing item's latest position in this app session before switching
        MediaItem outgoing = this.currentItem;
        if (outgoing != null && currentPositionMs >= 2_000L) {
            recordSessionPosition(outgoing.id, currentPositionMs, currentDurationMs);
        }

        final long resumeMs = getSavedSessionPosition(item.id);
        this.currentItem = item;
        this.currentPositionMs = resumeMs;
        this.currentDurationMs = item.durationMs;
        this.transitioning = true;
        this.consecutiveStoppedPolls = 0;
        this.consecutiveFailedPolls = 0;
        acquireLocks();
        notifySessionChanged();

        controlExecutor.execute(() -> {
            refreshHostIpSync();
            MediaItem fresh = item.withFreshMetadata();
            if (fresh == null) {
                mainHandler.post(() -> {
                    transitioning = false;
                    activePlaying = false;
                    if (currentItem != null && currentItem.id == item.id) {
                        currentItem = null;
                    }
                    updatePowerLocks();
                    notifySessionChanged();
                    postToast("File is no longer available");
                });
                return;
            }

            TvDevice tv = ensureReachableTv(selectedTv);
            if (tv == null) {
                mainHandler.post(() -> {
                    currentItem = fresh;
                    if (fresh.durationMs > 0) currentDurationMs = fresh.durationMs;
                    transitioning = false;
                    activePlaying = false;
                    tvPausedOnOurStream = false;
                    persistSessionNow();
                    updatePowerLocks();
                    refreshNotification();
                    notifySessionChanged();
                    postToast("TV not reachable on Wi-Fi — turn on TV and tap Play");
                });
                return;
            }

            try {
                TvController.pushPlayAndSeek(tv, fresh, dlnaServer, resumeMs);
                int vol = TvController.getVolume(tv);
                mainHandler.post(() -> {
                    selectedTv = tv;
                    currentItem = fresh;
                    if (fresh.durationMs > 0) currentDurationMs = fresh.durationMs;
                    currentPositionMs = resumeMs;
                    activePlaying = true;
                    transitioning = false;
                    tvPausedOnOurStream = true;
                    currentVolume = vol;
                    consecutiveStoppedPolls = 0;
                    consecutiveFailedPolls = 0;
                    persistSessionNow();
                    updatePowerLocks();
                    refreshNotification();
                    notifySessionChanged();
                    schedulePollerDelayed(1000L);
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    currentItem = fresh;
                    if (fresh.durationMs > 0) currentDurationMs = fresh.durationMs;
                    transitioning = false;
                    activePlaying = false;
                    tvPausedOnOurStream = false;
                    persistSessionNow();
                    updatePowerLocks();
                    refreshNotification();
                    notifySessionChanged();
                    postToast("Cast failed: " + e.getMessage());
                });
            }
        });
    }

    public void togglePlayPause() {
        final MediaItem item = this.currentItem;
        if (item == null || transitioning) return;

        if (activePlaying) {
            // Pause immediately and lock in the current session position
            activePlaying = false;
            recordSessionPosition(item.id, currentPositionMs, currentDurationMs);
            persistSessionNow();
            updatePowerLocks();
            refreshNotification();
            notifySessionChanged();

            final TvDevice tv = this.selectedTv;
            if (tv != null) {
                controlExecutor.execute(() -> {
                    try {
                        TvController.pause(tv);
                        mainHandler.post(() -> {
                            tvPausedOnOurStream = true;
                            updatePowerLocks();
                        });
                    } catch (Exception e) {
                        mainHandler.post(() -> {
                            tvPausedOnOurStream = false;
                            updatePowerLocks();
                        });
                    }
                });
            }
            return;
        }

        // Resume ("Continue") — handles 10-min pauses, TV power cycles, other TV apps, and week-long pauses
        final long targetResumeMs = this.currentPositionMs;
        this.transitioning = true;
        this.consecutiveStoppedPolls = 0;
        this.consecutiveFailedPolls = 0;
        acquireLocks();
        notifySessionChanged();

        controlExecutor.execute(() -> {
            if (!dlnaServer.isRunning()) {
                startServerSync();
            }
            refreshHostIpSync();

            MediaItem fresh = item.withFreshMetadata();
            if (fresh == null) {
                mainHandler.post(() -> {
                    transitioning = false;
                    activePlaying = false;
                    updatePowerLocks();
                    notifySessionChanged();
                    postToast("File is no longer available on storage");
                });
                return;
            }
            dlnaServer.pinItem(fresh);

            TvDevice tv = ensureReachableTv(selectedTv);
            if (tv == null) {
                mainHandler.post(() -> {
                    currentItem = fresh;
                    if (fresh.durationMs > 0 && currentDurationMs <= 0) {
                        currentDurationMs = fresh.durationMs;
                    }
                    transitioning = false;
                    activePlaying = false;
                    tvPausedOnOurStream = false;
                    updatePowerLocks();
                    refreshNotification();
                    notifySessionChanged();
                    postToast("TV not reachable — turn on TV, connect to home Wi-Fi, and tap Play");
                });
                return;
            }

            try {
                long resumedMs = TvController.resumeOrRepush(tv, fresh, dlnaServer, targetResumeMs);
                mainHandler.post(() -> {
                    selectedTv = tv;
                    currentItem = fresh;
                    if (fresh.durationMs > 0 && currentDurationMs <= 0) {
                        currentDurationMs = fresh.durationMs;
                    }
                    currentPositionMs = resumedMs;
                    activePlaying = true;
                    transitioning = false;
                    tvPausedOnOurStream = true;
                    consecutiveStoppedPolls = 0;
                    consecutiveFailedPolls = 0;
                    persistSessionNow();
                    updatePowerLocks();
                    refreshNotification();
                    notifySessionChanged();
                    schedulePollerDelayed(1000L);
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    transitioning = false;
                    activePlaying = false;
                    tvPausedOnOurStream = false;
                    persistSessionNow();
                    updatePowerLocks();
                    refreshNotification();
                    notifySessionChanged();
                    postToast("Continue failed: " + e.getMessage());
                });
            }
        });
    }

    public void stopCasting() {
        final TvDevice tv = this.selectedTv;
        final MediaItem item = this.currentItem;
        if (item != null && currentPositionMs >= 2_000L) {
            recordSessionPosition(item.id, currentPositionMs, currentDurationMs);
        }
        mainHandler.removeCallbacks(pollRunnable);
        this.currentItem = null;
        this.activePlaying = false;
        this.transitioning = false;
        this.tvPausedOnOurStream = false;
        this.currentPositionMs = 0L;
        this.currentDurationMs = 0L;
        dlnaServer.clearPinnedItem();
        persistSessionNow();
        updatePowerLocks();
        refreshNotification();
        notifySessionChanged();

        if (tv != null) {
            controlExecutor.execute(() -> {
                try {
                    TvController.stop(tv);
                } catch (Exception ignored) {
                }
            });
        }
    }

    public void seekTo(long targetMs) {
        final MediaItem item = this.currentItem;
        if (item == null) return;
        final long clamped = Math.max(0L, currentDurationMs > 0 ? Math.min(targetMs, currentDurationMs) : targetMs);
        this.currentPositionMs = clamped;
        recordSessionPosition(item.id, clamped, currentDurationMs);
        persistSessionNow();
        notifySessionChanged();

        final TvDevice tv = this.selectedTv;
        if (tv != null && (activePlaying || tvPausedOnOurStream)) {
            controlExecutor.execute(() -> {
                try {
                    TvController.seek(tv, clamped);
                } catch (Exception ignored) {
                }
            });
        }
    }

    public void adjustVolume(int delta) {
        final TvDevice tv = this.selectedTv;
        if (tv == null) return;
        controlExecutor.execute(() -> {
            try {
                int base = currentVolume >= 0 ? currentVolume : TvController.getVolume(tv);
                if (base < 0) base = 15;
                int next = Math.max(0, Math.min(100, base + delta));
                TvController.setVolume(tv, next);
                currentVolume = next;
                mainHandler.post(() -> {
                    notifySessionChanged();
                    postToast("TV Volume: " + next);
                });
            } catch (Exception ignored) {
            }
        });
    }

    private void handlePolledStatus(MediaItem expectedItem, TvController.PlaybackStatus st) {
        if (transitioning || currentItem == null || currentItem.id != expectedItem.id) return;

        // If the TV switched to a different DLNA item from another app/device, freeze our paused session locally
        if (!st.trackUri.isEmpty() && !dlnaServer.isOurItemUri(st.trackUri, expectedItem)) {
            tvPausedOnOurStream = false;
            if (activePlaying) {
                activePlaying = false;
                recordSessionPosition(expectedItem.id, currentPositionMs, currentDurationMs);
                persistSessionNow();
                updatePowerLocks();
                refreshNotification();
                notifySessionChanged();
            } else {
                updatePowerLocks();
            }
            return;
        }

        String state = st.transportState;
        if ("PLAYING".equals(state) || "TRANSITIONING".equals(state)) {
            consecutiveStoppedPolls = 0;
            consecutiveFailedPolls = 0;
            tvPausedOnOurStream = true;
            boolean changed = !activePlaying;
            activePlaying = true;
            if (st.durationMs > 0 && st.durationMs != currentDurationMs) {
                currentDurationMs = st.durationMs;
                changed = true;
            }
            if ("PLAYING".equals(state) && (st.positionMs > 0 || currentPositionMs < 3_000L)) {
                if (st.positionMs != currentPositionMs) {
                    currentPositionMs = st.positionMs;
                    changed = true;
                }
                recordSessionPosition(expectedItem.id, currentPositionMs, currentDurationMs);
                persistSessionThrottled();
            }
            if (changed) {
                updatePowerLocks();
                refreshNotification();
                notifySessionChanged();
            }
        } else if ("PAUSED_PLAYBACK".equals(state)) {
            consecutiveStoppedPolls = 0;
            consecutiveFailedPolls = 0;
            tvPausedOnOurStream = true;
            boolean wasPlaying = activePlaying;
            activePlaying = false;
            if (st.durationMs > 0) currentDurationMs = st.durationMs;
            if (st.positionMs > 0) {
                currentPositionMs = st.positionMs;
                recordSessionPosition(expectedItem.id, currentPositionMs, currentDurationMs);
            }
            if (wasPlaying) {
                persistSessionNow();
                updatePowerLocks();
                refreshNotification();
            }
            notifySessionChanged();
        } else {
            // STOPPED or NO_MEDIA_PRESENT: NEVER overwrite currentPositionMs with 0 on TV timeout/disconnect!
            consecutiveFailedPolls = 0;
            consecutiveStoppedPolls++;
            if (activePlaying && consecutiveStoppedPolls >= 2) {
                activePlaying = false;
                tvPausedOnOurStream = false;
                boolean reachedEnd = currentDurationMs > 0 && currentPositionMs >= (currentDurationMs - 8_000L);
                if (reachedEnd) {
                    currentPositionMs = 0L;
                    sessionPositions.remove(expectedItem.id);
                } else {
                    recordSessionPosition(expectedItem.id, currentPositionMs, currentDurationMs);
                }
                persistSessionNow();
                updatePowerLocks();
                refreshNotification();
                notifySessionChanged();
            } else if (!activePlaying && tvPausedOnOurStream) {
                // TV exited its paused DLNA player (e.g. turned off/switched to other TV apps)
                tvPausedOnOurStream = false;
                persistSessionNow();
                updatePowerLocks();
            }
        }
    }

    private void handlePollFailure() {
        if (transitioning || currentItem == null) return;
        consecutiveFailedPolls++;
        if (activePlaying && consecutiveFailedPolls >= 3) {
            // TV was turned off or Wi-Fi disconnected mid-playback: freeze position and pause locally
            activePlaying = false;
            tvPausedOnOurStream = false;
            recordSessionPosition(currentItem.id, currentPositionMs, currentDurationMs);
            persistSessionNow();
            updatePowerLocks();
            refreshNotification();
            notifySessionChanged();
        } else if (!activePlaying && tvPausedOnOurStream && consecutiveFailedPolls >= 2) {
            tvPausedOnOurStream = false;
            updatePowerLocks();
        }
    }

    private TvDevice ensureReachableTv(TvDevice candidate) {
        if (candidate != null) {
            try {
                TvController.pollTransportState(candidate);
                return candidate;
            } catch (IOException ignored) {
                // TV may have obtained a new DHCP IP on home Wi-Fi; fall through to SSDP re-discovery
            }
        }

        List<TvDevice> discovered = SsdpDiscovery.discover(getApplicationContext(), 2200);
        if (discovered.isEmpty()) return null;

        String targetUdn = (candidate != null)
                ? candidate.udn
                : (prefs != null ? prefs.getString(KEY_LAST_TV_UDN, null) : null);
        TvDevice matched = findTvByUdn(discovered, targetUdn);
        if (matched == null) {
            matched = discovered.get(0);
        }
        final TvDevice resolved = matched;
        mainHandler.post(() -> {
            selectedTv = resolved;
            StateListener l = stateListener;
            if (l != null) {
                l.onDiscoveredTvsUpdated(discovered, resolved);
            }
        });
        return resolved;
    }

    private static TvDevice findTvByUdn(List<TvDevice> list, String udn) {
        if (udn == null || list == null) return null;
        for (TvDevice d : list) {
            if (udn.equals(d.udn)) return d;
        }
        return null;
    }

    private void recordSessionPosition(long mediaId, long posMs, long durMs) {
        if (durMs > 0 && posMs >= durMs - 5_000L) {
            sessionPositions.remove(mediaId);
        } else if (posMs >= 2_000L) {
            sessionPositions.put(mediaId, posMs);
        }
    }

    private long getSavedSessionPosition(long mediaId) {
        Long saved = sessionPositions.get(mediaId);
        return (saved != null && saved >= 2_000L) ? saved : 0L;
    }

    private void persistSessionThrottled() {
        long now = SystemClock.uptimeMillis();
        if (now - lastPersistUptimeMs >= PERSIST_THROTTLE_MS) {
            persistSessionNow();
        }
    }

    private void persistSessionNow() {
        if (prefs == null) return;
        lastPersistUptimeMs = SystemClock.uptimeMillis();
        SharedPreferences.Editor ed = prefs.edit();

        MediaItem item = this.currentItem;
        if (item != null) {
            ed.putString(KEY_SESS_ITEM_PATH, item.videoFile.getAbsolutePath());
            ed.putLong(KEY_SESS_POS_MS, currentPositionMs);
            ed.putLong(KEY_SESS_DUR_MS, currentDurationMs);
            recordSessionPosition(item.id, currentPositionMs, currentDurationMs);
        } else {
            ed.remove(KEY_SESS_ITEM_PATH)
              .remove(KEY_SESS_POS_MS)
              .remove(KEY_SESS_DUR_MS);
        }

        TvDevice tv = this.selectedTv;
        if (tv != null && tv.avTransportControlUrl != null) {
            ed.putString(KEY_SESS_TV_UDN, tv.udn);
            ed.putString(KEY_SESS_TV_NAME, tv.friendlyName);
            ed.putString(KEY_SESS_TV_MFR, tv.manufacturer);
            ed.putString(KEY_SESS_TV_MODEL, tv.modelName);
            ed.putString(KEY_SESS_TV_IP, tv.hostIp);
            ed.putString(KEY_SESS_TV_AV_URL, tv.avTransportControlUrl);
            ed.putString(KEY_SESS_TV_RC_URL, tv.renderingControlUrl);
        }

        if (sessionPositions.isEmpty()) {
            ed.remove(KEY_SESS_POSITIONS_TABLE);
        } else {
            StringBuilder sb = new StringBuilder(sessionPositions.size() * 28);
            int count = 0;
            for (Map.Entry<Long, Long> entry : sessionPositions.entrySet()) {
                if (count++ >= 128) break;
                if (sb.length() > 0) sb.append('\n');
                sb.append(entry.getKey()).append(':').append(entry.getValue());
            }
            ed.putString(KEY_SESS_POSITIONS_TABLE, sb.toString());
        }
        ed.apply();
    }

    private void restorePersistedSession() {
        if (prefs == null) return;

        String table = prefs.getString(KEY_SESS_POSITIONS_TABLE, null);
        if (table != null && !table.isEmpty()) {
            String[] lines = table.split("\n");
            for (String line : lines) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                try {
                    long id = Long.parseLong(line.substring(0, colon).trim());
                    long pos = Long.parseLong(line.substring(colon + 1).trim());
                    if (pos >= 2_000L) {
                        sessionPositions.put(id, pos);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }

        String avUrl = prefs.getString(KEY_SESS_TV_AV_URL, null);
        if (avUrl != null && !avUrl.isEmpty()) {
            selectedTv = new TvDevice(
                    prefs.getString(KEY_SESS_TV_UDN, null),
                    prefs.getString(KEY_SESS_TV_NAME, null),
                    prefs.getString(KEY_SESS_TV_MFR, ""),
                    prefs.getString(KEY_SESS_TV_MODEL, ""),
                    prefs.getString(KEY_SESS_TV_IP, ""),
                    avUrl,
                    prefs.getString(KEY_SESS_TV_RC_URL, null)
            );
        }

        String itemPath = prefs.getString(KEY_SESS_ITEM_PATH, null);
        if (itemPath != null && !itemPath.isEmpty()) {
            File f = new File(itemPath);
            File parent = f.getParentFile();
            if (parent != null) {
                long savedPos = Math.max(0L, prefs.getLong(KEY_SESS_POS_MS, 0L));
                long savedDur = Math.max(0L, prefs.getLong(KEY_SESS_DUR_MS, 0L));
                MediaItem placeholder = MediaItem.fromName(parent, f.getName(), null);
                this.currentItem = placeholder;
                this.currentPositionMs = savedPos;
                this.currentDurationMs = savedDur;
                this.activePlaying = false;
                this.tvPausedOnOurStream = false;
                dlnaServer.pinItem(placeholder);

                // Resolve matching subtitle & live container duration off the main thread
                controlExecutor.execute(() -> {
                    if (!f.isFile()) {
                        mainHandler.post(() -> {
                            if (currentItem != null && currentItem.id == placeholder.id) {
                                currentItem = null;
                                currentPositionMs = 0L;
                                currentDurationMs = 0L;
                                dlnaServer.clearPinnedItem();
                                persistSessionNow();
                                refreshNotification();
                                notifySessionChanged();
                            }
                        });
                        return;
                    }
                    MediaItem full = MediaItem.fromFile(f).withFreshMetadata();
                    if (full == null) return;
                    dlnaServer.pinItem(full);
                    mainHandler.post(() -> {
                        if (currentItem != null && currentItem.id == full.id) {
                            currentItem = full;
                            if (currentDurationMs <= 0 && full.durationMs > 0) {
                                currentDurationMs = full.durationMs;
                            }
                            refreshNotification();
                            notifySessionChanged();
                        }
                    });
                });
            }
        }
    }

    private void schedulePollerImmediate() {
        mainHandler.removeCallbacks(pollRunnable);
        mainHandler.post(pollRunnable);
    }

    private void schedulePollerDelayed(long delayMs) {
        mainHandler.removeCallbacks(pollRunnable);
        mainHandler.postDelayed(pollRunnable, delayMs);
    }

    private void updatePowerLocks() {
        if (!dlnaServer.isRunning() || !hasWifi) {
            mainHandler.removeCallbacks(releaseIdleLocksRunnable);
            releaseLocks();
            return;
        }
        if (activePlaying || transitioning || dlnaServer.hasActiveStreams()) {
            mainHandler.removeCallbacks(releaseIdleLocksRunnable);
            acquireLocks();
        } else if (currentItem != null && tvPausedOnOurStream) {
            // Keep Wi-Fi, Multicast, and CPU awake for up to 30 min while paused on the TV
            // so 10-30 min pauses resume instantaneously; release after 30 min for 0% multi-day drain.
            acquireLocks();
            mainHandler.removeCallbacks(releaseIdleLocksRunnable);
            mainHandler.postDelayed(releaseIdleLocksRunnable, LOCK_PAUSED_SESSION_RELEASE_MS);
        } else {
            mainHandler.removeCallbacks(releaseIdleLocksRunnable);
            mainHandler.postDelayed(releaseIdleLocksRunnable, LOCK_IDLE_RELEASE_MS);
        }
    }

    private void refreshNotification() {
        if (!dlnaServer.isRunning()) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification());
        }
    }

    private void notifySessionChanged() {
        StateListener l = stateListener;
        if (l != null) {
            SessionSnapshot snap = getSnapshot();
            mainHandler.post(() -> l.onSessionChanged(snap));
        }
    }

    private void postToast(String msg) {
        StateListener l = stateListener;
        if (l != null) {
            mainHandler.post(() -> l.onToastMessage(msg));
        }
    }

    private void refreshHostIpSync() {
        String ip = NetworkUtils.getLocalWifiIpv4(this);
        if (ip != null) {
            hasWifi = true;
            boolean changed = !ip.equals(dlnaServer.getHostIp());
            if (changed) {
                dlnaServer.setHostIp(ip);
                if (dlnaServer.isRunning()) {
                    restartSsdpAdvertiserSync();
                }
                mainHandler.post(() -> {
                    refreshNotification();
                    notifySessionChanged();
                });
            } else if (dlnaServer.isRunning() && ssdpAdvertiser == null) {
                restartSsdpAdvertiserSync();
            }
        }
    }

    private void restartSsdpAdvertiserAsync() {
        controlExecutor.execute(this::restartSsdpAdvertiserSync);
    }

    private synchronized void restartSsdpAdvertiserSync() {
        if (ssdpAdvertiser != null) {
            ssdpAdvertiser.stop();
            ssdpAdvertiser = null;
        }
        if (dlnaServer.isRunning() && hasWifi) {
            SsdpAdvertiser adv = new SsdpAdvertiser(dlnaServer);
            adv.start();
            ssdpAdvertiser = adv;
        }
    }

    private void startServerSync() {
        String ip = NetworkUtils.getLocalWifiIpv4(this);
        if (ip != null) {
            hasWifi = true;
            dlnaServer.setHostIp(ip);
        }
        dlnaServer.setFriendlyName(Build.MODEL + " (TizenDLNA)");
        MediaItem item = this.currentItem;
        if (item != null) {
            dlnaServer.pinItem(item);
        }
        try {
            dlnaServer.start();
            restartSsdpAdvertiserSync();
            mainHandler.post(() -> {
                try {
                    startForeground(
                            NOTIFICATION_ID,
                            buildNotification(),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    );
                } catch (Exception e) {
                    Log.e(TAG, "Failed to enter foreground", e);
                }
                refreshNotification();
                notifySessionChanged();
            });
        } catch (Exception e) {
            Log.e(TAG, "Failed to start DLNA server", e);
            mainHandler.post(this::notifySessionChanged);
        }
    }

    private void startServerInternal() {
        try {
            startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            );
        } catch (Exception e) {
            Log.e(TAG, "Failed to enter foreground", e);
        }
        Thread t = new Thread(this::startServerSync, "dlna-boot");
        t.setDaemon(true);
        t.start();
    }

    private synchronized void stopServerInternal() {
        mainHandler.removeCallbacks(releaseIdleLocksRunnable);
        if (ssdpAdvertiser != null) {
            ssdpAdvertiser.stop();
            ssdpAdvertiser = null;
        }
        dlnaServer.stop();
        releaseLocks();
    }

    private void registerWifiCallback() {
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm == null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            wifiCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    hasWifi = true;
                    mainHandler.post(() -> refreshHostIp());
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                    hasWifi = true;
                    mainHandler.post(() -> refreshHostIp());
                }

                @Override
                public void onLost(Network network) {
                    mainHandler.post(() -> {
                        String fallbackIp = NetworkUtils.getLocalWifiIpv4(DlnaServerService.this);
                        if (fallbackIp != null) {
                            refreshHostIp();
                            return;
                        }
                        // Left Wi-Fi (e.g. went out of town): freeze session locally & release locks for 0% battery drain
                        hasWifi = false;
                        tvPausedOnOurStream = false;
                        if (activePlaying) {
                            activePlaying = false;
                            persistSessionNow();
                        }
                        mainHandler.removeCallbacks(pollRunnable);
                        controlExecutor.execute(() -> {
                            synchronized (DlnaServerService.this) {
                                if (!hasWifi && ssdpAdvertiser != null) {
                                    ssdpAdvertiser.stop();
                                    ssdpAdvertiser = null;
                                }
                            }
                        });
                        updatePowerLocks();
                        refreshNotification();
                        notifySessionChanged();
                    });
                }
            };
            cm.registerNetworkCallback(req, wifiCallback);
        } catch (Exception e) {
            Log.d(TAG, "Wi-Fi callback registration skipped: " + e.getMessage());
        }
    }

    private void unregisterWifiCallback() {
        if (wifiCallback == null) return;
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm != null) cm.unregisterNetworkCallback(wifiCallback);
        } catch (Exception ignored) {
        }
        wifiCallback = null;
    }

    private void acquireLocks() {
        try {
            WifiManager wm = getApplicationContext().getSystemService(WifiManager.class);
            if (wm != null) {
                if (wifiLock == null || !wifiLock.isHeld()) {
                    wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "TizenDLNA:Wifi");
                    wifiLock.setReferenceCounted(false);
                    wifiLock.acquire();
                }
                if (multicastLock == null || !multicastLock.isHeld()) {
                    multicastLock = wm.createMulticastLock("TizenDLNA:SsdpMulticast");
                    multicastLock.setReferenceCounted(false);
                    multicastLock.acquire();
                }
            }
        } catch (Exception ignored) {
        }
        try {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null && (wakeLock == null || !wakeLock.isHeld())) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TizenDLNA:Cpu");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(4 * 60 * 60 * 1000L);
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseLocks() {
        if (multicastLock != null && multicastLock.isHeld()) {
            try {
                multicastLock.release();
            } catch (Exception ignored) {
            }
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            try {
                wifiLock.release();
            } catch (Exception ignored) {
            }
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void createNotificationChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                "DLNA Media Server",
                NotificationManager.IMPORTANCE_LOW
        );
        ch.setDescription("Keeps local media, subtitles, and paused session active for Samsung TV");
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(
                this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stopIntent = new Intent(this, DlnaServerService.class);
        stopIntent.setAction(ACTION_STOP_SERVER);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        MediaItem item = this.currentItem;
        String text;
        if (item != null) {
            String posSuffix = currentPositionMs > 0
                    ? " (" + MediaItem.formatHumanPosition(currentPositionMs) + ")"
                    : "";
            text = (activePlaying ? "Playing: " : "Paused: ")
                    + item.title
                    + posSuffix
                    + (item.hasSubtitle() ? " [SUB]" : "");
        } else {
            text = "Server running on " + dlnaServer.getHostIp() + ":" + dlnaServer.getPort();
        }

        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("TizenDLNA")
                .setContentText(text)
                .setContentIntent(openPi)
                .setOngoing(true);

        if (item != null) {
            Intent toggleIntent = new Intent(this, DlnaServerService.class);
            toggleIntent.setAction(ACTION_TOGGLE_PLAY_PAUSE);
            PendingIntent togglePi = PendingIntent.getService(
                    this, 2, toggleIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            builder.addAction(new Notification.Action.Builder(
                    null, activePlaying ? "Pause" : "Play", togglePi).build());
        }

        builder.addAction(new Notification.Action.Builder(null, "Stop Server", stopPi).build());
        return builder.build();
    }
}
