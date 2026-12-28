package org.tizendlna.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.text.Editable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import org.tizendlna.app.dlna.SsdpDiscovery;
import org.tizendlna.app.dlna.TizenDlnaServer;
import org.tizendlna.app.dlna.TvController;
import org.tizendlna.app.fs.NativeDirScanner;
import org.tizendlna.app.model.MediaItem;
import org.tizendlna.app.model.TvDevice;
import org.tizendlna.app.service.DlnaServerService;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure Android 17 Material You native File Manager & Samsung Tizen DLNA Push Controller.
 * Zero third-party libraries, zero background media scanning, Vulkan HWUI accelerated.
 */
public final class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 101;
    private static final String PREFS_NAME = "tizendlna_prefs";
    private static final String KEY_LAST_DIR = "last_dir";
    private static final String KEY_LAST_TV_UDN = "last_tv_udn";
    private static final String KEY_SORT_MODE = "sort_mode";
    private static final String PERM_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK";
    private static final long DIR_LOAD_PUBLISH_INTERVAL_MS = 100L;

    private static final int SORT_NAME_ASC = 0;
    private static final int SORT_NAME_DESC = 1;
    private static final int SORT_TYPE = 2;
    private static final int SORT_SIZE_DESC = 3;
    private static final int SORT_SIZE_ASC = 4;

    private static final String[] SORT_LABELS = {
            "Name (A → Z)",
            "Name (Z → A)",
            "Type / Extension",
            "Size (Largest first)",
            "Size (Smallest first)"
    };
    private static final String[] SORT_BUTTON_LABELS = {
            "A–Z ▾",
            "Z–A ▾",
            "Type ▾",
            "Size ↓ ▾",
            "Size ↑ ▾"
    };

    private SharedPreferences prefs;
    private String preferredTvUdn;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "tizendlna-bg");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService dirExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "tizendlna-dir");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService statExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            r.run();
        }, "tizendlna-stat");
        t.setDaemon(true);
        return t;
    });
    private boolean visibleSizeRefreshScheduled;
    private final Runnable visibleSizeRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            visibleSizeRefreshScheduled = false;
            if (!isDestroyed() && !isFinishing() && fileAdapter != null) {
                fileAdapter.notifyDataSetChanged();
            }
        }
    };

    private DlnaServerService serverService;
    private boolean serviceBound;

    private final List<TvDevice> discoveredTvs = new ArrayList<>();
    private TvDevice selectedTv;

    private File storageRoot;
    private File currentDir;
    private final AtomicInteger dirLoadGen = new AtomicInteger(0);
    private final AtomicInteger treeGen = new AtomicInteger(0);
    private final AtomicBoolean treeBuilding = new AtomicBoolean(false);
    private volatile List<TreeNode> sessionTree;
    private volatile Map<String, List<String>> sessionSubtitlesByDir;
    private final List<FileEntry> allEntries = new ArrayList<>();
    private final List<FileEntry> entries = new ArrayList<>();
    private String searchQuery = "";
    private String[] activeSearchTokens;
    private int sortMode = SORT_NAME_ASC;
    private int highlightBgColor;
    private int highlightFgColor;
    private final Runnable filterDebounceRunnable = () -> applyFilterAndSort(true);
    private FileAdapter fileAdapter;

    private MediaItem currentItem;
    private MediaItem pendingSharedItem;
    private boolean activityStarted;
    private boolean lastHadStorageAccess;
    private boolean listFlinging;
    private boolean isPlaying;
    private boolean userSeeking;
    private long currentDurationMs;
    private long currentPositionMs;
    private int currentVolume = -1;

    // Views
    private TextView tvServerStatus;
    private Button btnToggleServer;
    private TextView tvSelectedTv;
    private LinearLayout permissionBanner;
    private ImageButton btnUpDir;
    private TextView tvCurrentPath;
    private EditText etSearch;
    private Button btnClearSearch;
    private Button btnSort;
    private ProgressBar folderProgress;
    private TextView tvEmpty;
    private ListView fileList;
    private LinearLayout nowPlayingBar;
    private TextView tvNowTitle;
    private TextView tvNowSub;
    private TextView tvTime;
    private SeekBar seekBar;
    private Button btnPlayPause;

    private Object backCallback; // OnBackInvokedCallback on API 33+

    private final Runnable statusPoller = new Runnable() {
        @Override
        public void run() {
            final TvDevice tv = selectedTv;
            final MediaItem item = currentItem;
            if (!activityStarted || tv == null || item == null) return;

            bgExecutor.execute(() -> {
                try {
                    TvController.PlaybackStatus st = TvController.pollStatus(tv);
                    mainHandler.post(() -> {
                        if (!activityStarted || currentItem == null) return;
                        boolean wasPlaying = isPlaying;
                        isPlaying = "PLAYING".equals(st.transportState) || "TRANSITIONING".equals(st.transportState);
                        updatePlayPauseButton(isPlaying);
                        if (wasPlaying != isPlaying && serverService != null) {
                            serverService.updateCastingState(currentItem.title, isPlaying, currentItem.hasSubtitle());
                        }
                        if (st.durationMs > 0) currentDurationMs = st.durationMs;
                        currentPositionMs = st.positionMs;
                        if (!userSeeking && currentDurationMs > 0) {
                            seekBar.setMax((int) (currentDurationMs / 1000L));
                            seekBar.setProgress((int) (currentPositionMs / 1000L));
                        }
                        tvTime.setText(MediaItem.formatHumanDuration(currentPositionMs)
                                + " / " + MediaItem.formatHumanDuration(currentDurationMs));
                    });
                } catch (Exception ignored) {
                }
            });
            if (activityStarted) {
                mainHandler.postDelayed(this, 1000);
            }
        }
    };

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            serverService = ((DlnaServerService.LocalBinder) binder).getService();
            serviceBound = true;
            serverService.setStateListener(new DlnaServerService.StateListener() {
                @Override
                public void onServerStateChanged(boolean running) {
                    if (!running && currentItem != null) {
                        mainHandler.removeCallbacks(statusPoller);
                        currentItem = null;
                        isPlaying = false;
                        nowPlayingBar.setVisibility(View.GONE);
                    }
                    updateServerUi();
                }

                @Override
                public void onTogglePlayPauseRequested() {
                    togglePlayPause();
                }
            });
            updateServerUi();
            syncCurrentFolderToDms();
            tryCastPendingSharedItem();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            serviceBound = false;
            serverService = null;
            updateServerUi();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // Edge-to-edge system bar inset padding (Android 10-17)
        View root = findViewById(R.id.root_container);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                var bars = insets.getInsets(WindowInsets.Type.systemBars());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                v.setPadding(
                        insets.getSystemWindowInsetLeft(),
                        insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(),
                        insets.getSystemWindowInsetBottom()
                );
            }
            return insets;
        });

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        preferredTvUdn = prefs.getString(KEY_LAST_TV_UDN, null);
        sortMode = Math.max(0, Math.min(SORT_LABELS.length - 1, prefs.getInt(KEY_SORT_MODE, SORT_NAME_ASC)));

        storageRoot = Environment.getExternalStorageDirectory();
        String savedPath = (savedInstanceState != null)
                ? savedInstanceState.getString(KEY_LAST_DIR)
                : prefs.getString(KEY_LAST_DIR, null);
        File restoredDir = (savedPath != null) ? new File(savedPath) : null;
        currentDir = (restoredDir != null && restoredDir.isDirectory()) ? restoredDir : storageRoot;

        tvServerStatus = findViewById(R.id.tv_server_status);
        btnToggleServer = findViewById(R.id.btn_toggle_server);
        tvSelectedTv = findViewById(R.id.tv_selected_tv);
        permissionBanner = findViewById(R.id.permission_banner);
        btnUpDir = findViewById(R.id.btn_up_dir);
        tvCurrentPath = findViewById(R.id.tv_current_path);
        etSearch = findViewById(R.id.et_search);
        btnClearSearch = findViewById(R.id.btn_clear_search);
        btnSort = findViewById(R.id.btn_sort);
        folderProgress = findViewById(R.id.folder_progress);
        highlightBgColor = getColor(R.color.m3_primary_container);
        highlightFgColor = getColor(R.color.m3_on_primary_container);
        tvEmpty = findViewById(R.id.tv_empty);
        fileList = findViewById(R.id.file_list);
        nowPlayingBar = findViewById(R.id.now_playing_bar);
        tvNowTitle = findViewById(R.id.tv_now_title);
        tvNowSub = findViewById(R.id.tv_now_sub);
        tvTime = findViewById(R.id.tv_time);
        seekBar = findViewById(R.id.seek_bar);
        btnPlayPause = findViewById(R.id.btn_play_pause);

        fileAdapter = new FileAdapter();
        fileList.setAdapter(fileAdapter);
        fileList.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int scrollState) {
                boolean wasFlinging = listFlinging;
                listFlinging = (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_FLING);
                if (wasFlinging && !listFlinging) {
                    fileAdapter.notifyDataSetChanged();
                }
            }

            @Override
            public void onScroll(AbsListView view, int firstVisibleItem, int visibleItemCount, int totalItemCount) {}
        });
        fileList.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= entries.size()) return;
            FileEntry entry = entries.get(position);
            if (entry.isDirectory) {
                openDirectory(entry.file);
            } else if (entry.mediaItem != null) {
                castMedia(entry.mediaItem);
            }
        });

        btnToggleServer.setOnClickListener(v -> toggleServer());
        findViewById(R.id.btn_quit).setOnClickListener(v -> quitApp());
        findViewById(R.id.btn_scan_tv).setOnClickListener(v -> scanTvs());
        tvSelectedTv.setOnClickListener(v -> showTvPicker());
        findViewById(R.id.btn_grant_files).setOnClickListener(v -> openAllFilesPermission());
        btnUpDir.setOnClickListener(v -> navigateUp());
        findViewById(R.id.btn_refresh_tree).setOnClickListener(v -> refreshTreeAndCurrentFolder());
        findViewById(R.id.btn_home_dir).setOnClickListener(v -> openDirectory(storageRoot));
        btnSort.setText(SORT_BUTTON_LABELS[sortMode]);
        btnSort.setOnClickListener(v -> showSortPicker());
        btnClearSearch.setOnClickListener(v -> etSearch.setText(""));
        etSearch.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                String q = (s != null) ? s.toString().trim() : "";
                btnClearSearch.setVisibility(q.isEmpty() ? View.GONE : View.VISIBLE);
                if (q.equals(searchQuery)) return;
                searchQuery = q;
                mainHandler.removeCallbacks(filterDebounceRunnable);
                if (allEntries.size() > 300) {
                    mainHandler.postDelayed(filterDebounceRunnable, 80L);
                } else {
                    applyFilterAndSort(true);
                }
            }
        });

        btnPlayPause.setOnClickListener(v -> togglePlayPause());
        findViewById(R.id.btn_stop).setOnClickListener(v -> stopCasting());
        findViewById(R.id.btn_rew).setOnClickListener(v -> seekRelative(-15_000));
        findViewById(R.id.btn_fwd).setOnClickListener(v -> seekRelative(15_000));
        findViewById(R.id.btn_vol_down).setOnClickListener(v -> adjustVolume(-3));
        findViewById(R.id.btn_vol_up).setOnClickListener(v -> adjustVolume(3));

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser) {
                    tvTime.setText(MediaItem.formatHumanDuration(progress * 1000L)
                            + " / " + MediaItem.formatHumanDuration(currentDurationMs));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                userSeeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                userSeeking = false;
                seekTo(bar.getProgress() * 1000L);
            }
        });

        // Predictive back navigation on Android 13-17 (onBackPressed handles Android 10-12)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            OnBackInvokedCallback cb = () -> {
                if (!navigateUp()) {
                    finish();
                }
            };
            backCallback = cb;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
        }

        lastHadStorageAccess = hasStorageAccess();
        requestRuntimePermissions();
        handleIncomingIntent(getIntent());
        if (hasLocalNetworkAccess()) {
            startAndBindDlnaService();
            scanTvs();
        } else {
            tvServerStatus.setText("Allow Local Network permission to start server");
            btnToggleServer.setText("Start Server");
            tvSelectedTv.setText("Allow Local Network permission to find TVs");
        }
    }

    private void startAndBindDlnaService() {
        if (serviceBound) return;
        Intent svc = new Intent(this, DlnaServerService.class);
        startForegroundService(svc);
        bindService(svc, serviceConnection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (currentDir != null) {
            outState.putString(KEY_LAST_DIR, currentDir.getAbsolutePath());
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        activityStarted = true;
        if (selectedTv != null && currentItem != null) {
            mainHandler.removeCallbacks(statusPoller);
            mainHandler.post(statusPoller);
        }
    }

    @Override
    protected void onStop() {
        activityStarted = false;
        mainHandler.removeCallbacks(statusPoller);
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePermissionBanner();
        boolean hasStorage = hasStorageAccess();
        if (allEntries.isEmpty() || hasStorage != lastHadStorageAccess) {
            lastHadStorageAccess = hasStorage;
            openDirectory(currentDir != null ? currentDir : storageRoot, entries.isEmpty());
        }
        if (hasLocalNetworkAccess()) {
            if (!serviceBound) {
                startAndBindDlnaService();
            } else if (serverService != null && serverService.isServerRunning()) {
                serverService.refreshHostIp();
            }
            if (discoveredTvs.isEmpty()) {
                scanTvs();
            }
        }
        updateServerUi();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (!navigateUp()) {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(statusPoller);
        mainHandler.removeCallbacks(visibleSizeRefreshRunnable);
        mainHandler.removeCallbacks(filterDebounceRunnable);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallback instanceof OnBackInvokedCallback) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCallback);
        }
        if (serviceBound) {
            if (serverService != null) serverService.setStateListener(null);
            unbindService(serviceConnection);
            serviceBound = false;
        }
        statExecutor.shutdownNow();
        dirExecutor.shutdownNow();
        bgExecutor.shutdownNow();
        super.onDestroy();
    }

    private void requestRuntimePermissions() {
        List<String> needed = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (Build.VERSION.SDK_INT >= 37
                && checkSelfPermission(PERM_ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            needed.add(PERM_ACCESS_LOCAL_NETWORK);
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R
                && checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    private boolean hasLocalNetworkAccess() {
        return Build.VERSION.SDK_INT < 37
                || checkSelfPermission(PERM_ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean ensureLocalNetworkAccess() {
        if (hasLocalNetworkAccess()) return true;
        requestPermissions(new String[]{PERM_ACCESS_LOCAL_NETWORK}, REQ_PERMISSIONS);
        Toast.makeText(this, "Local Network permission is required to connect to your TV", Toast.LENGTH_SHORT).show();
        return false;
    }

    private boolean hasStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void updatePermissionBanner() {
        permissionBanner.setVisibility(hasStorageAccess() ? View.GONE : View.VISIBLE);
    }

    private void openAllFilesPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        } else {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            updatePermissionBanner();
            openDirectory(currentDir != null ? currentDir : storageRoot, entries.isEmpty());
            if (hasLocalNetworkAccess()) {
                if (!serviceBound) {
                    startAndBindDlnaService();
                } else if (serverService != null && serverService.isServerRunning()) {
                    serverService.refreshHostIp();
                }
                if (discoveredTvs.isEmpty()) {
                    scanTvs();
                }
            } else {
                tvSelectedTv.setText("Local Network permission denied — tap Scan TV");
                updateServerUi();
            }
        }
    }

    private void updatePlayPauseButton(boolean playing) {
        if (playing) {
            btnPlayPause.setText("Pause");
            btnPlayPause.setBackgroundResource(R.drawable.bg_pill_primary);
            btnPlayPause.setTextColor(getColor(R.color.m3_on_primary));
        } else {
            btnPlayPause.setText("Play");
            btnPlayPause.setBackgroundResource(R.drawable.bg_pill_tertiary);
            btnPlayPause.setTextColor(getColor(R.color.m3_on_tertiary_container));
        }
    }

    private void updateServerUi() {
        if (serverService != null && serverService.isServerRunning()) {
            TizenDlnaServer s = serverService.getServer();
            tvServerStatus.setText("Running  •  " + s.getHostIp() + ":" + s.getPort());
            btnToggleServer.setText("Stop Server");
            btnToggleServer.setBackgroundResource(R.drawable.bg_pill_tonal);
            btnToggleServer.setTextColor(getColor(R.color.m3_on_secondary_container));
        } else if (!hasLocalNetworkAccess()) {
            tvServerStatus.setText("Allow Local Network permission to start server");
            btnToggleServer.setText("Start Server");
            btnToggleServer.setBackgroundResource(R.drawable.bg_pill_tertiary);
            btnToggleServer.setTextColor(getColor(R.color.m3_on_tertiary_container));
        } else {
            tvServerStatus.setText("Server stopped");
            btnToggleServer.setText("Start Server");
            btnToggleServer.setBackgroundResource(R.drawable.bg_pill_tertiary);
            btnToggleServer.setTextColor(getColor(R.color.m3_on_tertiary_container));
        }
    }

    private void toggleServer() {
        if (serverService == null) {
            if (!ensureLocalNetworkAccess()) return;
            startAndBindDlnaService();
            return;
        }
        if (serverService.isServerRunning()) {
            stopCasting();
            serverService.stopServer();
            Toast.makeText(this, "DLNA server stopped", Toast.LENGTH_SHORT).show();
        } else {
            if (!ensureLocalNetworkAccess()) return;
            Intent svc = new Intent(this, DlnaServerService.class);
            startForegroundService(svc);
            serverService.startServer();
            syncCurrentFolderToDms();
            Toast.makeText(this, "DLNA server started", Toast.LENGTH_SHORT).show();
        }
        updateServerUi();
    }

    private void quitApp() {
        mainHandler.removeCallbacks(statusPoller);
        final TvDevice tv = selectedTv;
        if (tv != null && currentItem != null) {
            bgExecutor.execute(() -> {
                try {
                    TvController.stop(tv);
                } catch (Exception ignored) {
                }
            });
        }
        if (serverService != null) {
            serverService.stopServerAndService();
        } else {
            stopService(new Intent(this, DlnaServerService.class));
        }
        if (serviceBound) {
            if (serverService != null) serverService.setStateListener(null);
            unbindService(serviceConnection);
            serviceBound = false;
        }
        finishAndRemoveTask();
    }

    private boolean navigateUp() {
        if (currentDir == null || storageRoot == null) return false;
        if (currentDir.equals(storageRoot)) return false;
        File parent = currentDir.getParentFile();
        if (parent == null || !parent.getAbsolutePath().startsWith(storageRoot.getAbsolutePath())) {
            openDirectory(storageRoot);
        } else {
            openDirectory(parent);
        }
        return true;
    }

    private void openDirectory(File dir) {
        openDirectory(dir, true);
    }

    private void openDirectory(File dir, boolean resetScroll) {
        if (dir == null || !dir.isDirectory()) return;
        currentDir = dir;
        if (prefs != null) {
            prefs.edit().putString(KEY_LAST_DIR, dir.getAbsolutePath()).apply();
        }

        String rootPath = storageRoot.getAbsolutePath();
        String curPath = dir.getAbsolutePath();
        if (curPath.equals(rootPath)) {
            tvCurrentPath.setText("Internal Storage");
            btnUpDir.setEnabled(false);
            btnUpDir.setAlpha(0.35f);
        } else {
            String rel = curPath.startsWith(rootPath) ? curPath.substring(rootPath.length()) : curPath;
            tvCurrentPath.setText("Internal Storage" + rel.replace("/", " / "));
            btnUpDir.setEnabled(true);
            btnUpDir.setAlpha(1.0f);
        }

        final int gen = dirLoadGen.incrementAndGet();
        final boolean hasAccess = hasStorageAccess();

        folderProgress.setIndeterminate(true);
        folderProgress.setVisibility(View.VISIBLE);
        tvEmpty.setVisibility(View.GONE);
        if (resetScroll) {
            if (!searchQuery.isEmpty()) {
                searchQuery = "";
                mainHandler.removeCallbacks(filterDebounceRunnable);
                if (etSearch != null && etSearch.length() > 0) {
                    etSearch.setText("");
                }
            }
            allEntries.clear();
            entries.clear();
            fileAdapter.notifyDataSetChanged();
        }

        dirExecutor.execute(() -> {
            if (gen != dirLoadGen.get()) return;

            List<FileEntry> dirs = new ArrayList<>();
            List<FileEntry> playable = new ArrayList<>();
            List<FileEntry> others = new ArrayList<>();
            List<String> ambiguous = new ArrayList<>();
            boolean hadPresortedOthers = false;

            // Fast path: Rust POSIX opendir/readdir + d_type (zero stat() syscalls for dirs & regular files).
            List<NativeDirScanner.DirEntry> nativeEntries = NativeDirScanner.list(dir);
            if (gen != dirLoadGen.get()) return;

            if (nativeEntries != null) {
                if (nativeEntries.isEmpty()) {
                    postEmptyDirectory(gen, hasAccess);
                    return;
                }
                nativeEntries.sort(Comparator.comparing(e -> e.name.toLowerCase(Locale.ROOT)));
                if (gen != dirLoadGen.get()) return;

                List<String> subNames = new ArrayList<>();
                for (NativeDirScanner.DirEntry e : nativeEntries) {
                    if (e.kind != NativeDirScanner.KIND_DIR && MediaItem.isSubtitleFile(e.name)) {
                        subNames.add(e.name);
                    }
                }
                MediaItem.SubtitleIndex subtitleIndex = MediaItem.SubtitleIndex.buildFromNames(dir, subNames);

                for (NativeDirScanner.DirEntry e : nativeEntries) {
                    if (e.kind == NativeDirScanner.KIND_DIR) {
                        dirs.add(new FileEntry(new File(dir, e.name), true, null, 0L));
                    } else if (e.kind == NativeDirScanner.KIND_FILE) {
                        if (MediaItem.isPlayableMediaName(e.name)) {
                            MediaItem item = MediaItem.fromName(dir, e.name, subtitleIndex);
                            playable.add(new FileEntry(item.videoFile, false, item, MediaItem.SIZE_UNKNOWN));
                        } else {
                            others.add(new FileEntry(new File(dir, e.name), false, null, MediaItem.SIZE_UNKNOWN));
                        }
                    } else {
                        // DT_UNKNOWN or symlink — resolve with single-syscall Os.stat() below
                        ambiguous.add(e.name);
                    }
                }
                hadPresortedOthers = !others.isEmpty();
            } else {
                // Fallback path: Java dir.list() + single-syscall Os.stat() for ambiguous entries.
                String[] rawNames = dir.list();
                if (gen != dirLoadGen.get()) return;

                if (rawNames == null || rawNames.length == 0) {
                    postEmptyDirectory(gen, hasAccess);
                    return;
                }

                List<String> visibleNames = new ArrayList<>(rawNames.length);
                List<String> subNames = new ArrayList<>();
                for (String name : rawNames) {
                    if (name == null || name.isEmpty() || name.startsWith(".")) continue;
                    visibleNames.add(name);
                    if (MediaItem.isSubtitleFile(name)) {
                        subNames.add(name);
                    }
                }
                if (gen != dirLoadGen.get()) return;

                if (visibleNames.isEmpty()) {
                    postEmptyDirectory(gen, hasAccess);
                    return;
                }

                visibleNames.sort(Comparator.comparing(s -> s.toLowerCase(Locale.ROOT)));
                if (gen != dirLoadGen.get()) return;

                MediaItem.SubtitleIndex subtitleIndex = MediaItem.SubtitleIndex.buildFromNames(dir, subNames);

                for (String name : visibleNames) {
                    if (MediaItem.isPlayableMediaName(name)) {
                        MediaItem item = MediaItem.fromName(dir, name, subtitleIndex);
                        playable.add(new FileEntry(item.videoFile, false, item, MediaItem.SIZE_UNKNOWN));
                    } else if (MediaItem.isSubtitleFile(name)) {
                        others.add(new FileEntry(new File(dir, name), false, null, MediaItem.SIZE_UNKNOWN));
                    } else {
                        ambiguous.add(name);
                    }
                }
                hadPresortedOthers = !subNames.isEmpty();
            }
            if (gen != dirLoadGen.get()) return;

            boolean publishedAny = false;
            final int ambiguousTotal = ambiguous.size();

            if (ambiguousTotal > 0) {
                if (!dirs.isEmpty() || !playable.isEmpty()) {
                    List<FileEntry> initialSnapshot = combineEntries(dirs, playable, others);
                    publishedAny = true;
                    mainHandler.post(() -> {
                        if (gen != dirLoadGen.get() || isDestroyed() || isFinishing()) return;
                        folderProgress.setIndeterminate(false);
                        folderProgress.setMax(ambiguousTotal);
                        folderProgress.setProgress(0);
                        allEntries.clear();
                        allEntries.addAll(initialSnapshot);
                        applyFilterAndSort(resetScroll);
                    });
                } else {
                    mainHandler.post(() -> {
                        if (gen != dirLoadGen.get() || isDestroyed() || isFinishing()) return;
                        folderProgress.setIndeterminate(false);
                        folderProgress.setMax(ambiguousTotal);
                        folderProgress.setProgress(0);
                    });
                }

                long lastPublishMs = SystemClock.uptimeMillis();
                for (int i = 0; i < ambiguousTotal; i++) {
                    if ((i & 15) == 0 && gen != dirLoadGen.get()) return;
                    File f = new File(dir, ambiguous.get(i));
                    try {
                        StructStat st = Os.stat(f.getAbsolutePath());
                        if (OsConstants.S_ISDIR(st.st_mode)) {
                            dirs.add(new FileEntry(f, true, null, 0L));
                        } else if (OsConstants.S_ISREG(st.st_mode)) {
                            others.add(new FileEntry(f, false, null, st.st_size));
                        }
                    } catch (ErrnoException ignored) {
                        // File disappeared or unreadable — skip
                    }

                    int processed = i + 1;
                    if (processed < ambiguousTotal && (processed & 31) == 0) {
                        long now = SystemClock.uptimeMillis();
                        if (now - lastPublishMs >= DIR_LOAD_PUBLISH_INTERVAL_MS) {
                            lastPublishMs = now;
                            List<FileEntry> snapshot = combineEntries(dirs, playable, others);
                            final boolean firstBatch = !publishedAny;
                            publishedAny = true;
                            mainHandler.post(() -> {
                                if (gen != dirLoadGen.get() || isDestroyed() || isFinishing()) return;
                                folderProgress.setProgress(processed);
                                allEntries.clear();
                                allEntries.addAll(snapshot);
                                applyFilterAndSort(firstBatch && resetScroll);
                            });
                        }
                    }
                }
            }

            if (gen != dirLoadGen.get()) return;
            if (ambiguousTotal > 0) {
                if (nativeEntries != null && !dirs.isEmpty()) {
                    dirs.sort(Comparator.comparing(e -> e.file.getName().toLowerCase(Locale.ROOT)));
                }
                if (hadPresortedOthers) {
                    others.sort(Comparator.comparing(e -> e.file.getName().toLowerCase(Locale.ROOT)));
                }
            }
            List<FileEntry> combined = combineEntries(dirs, playable, others);
            final boolean needResetScroll = resetScroll && !publishedAny;

            mainHandler.post(() -> {
                if (gen != dirLoadGen.get() || isDestroyed() || isFinishing()) return;
                allEntries.clear();
                allEntries.addAll(combined);
                if (!treeBuilding.get()) {
                    folderProgress.setVisibility(View.GONE);
                }
                syncCurrentFolderToDms();
                if (isSizeSort(sortMode)) {
                    resolveSizesAndApplySort(gen, needResetScroll);
                } else {
                    applyFilterAndSort(needResetScroll);
                }
            });
        });
    }

    private void postEmptyDirectory(int gen, boolean hasAccess) {
        mainHandler.post(() -> {
            if (gen != dirLoadGen.get() || isDestroyed() || isFinishing()) return;
            allEntries.clear();
            entries.clear();
            fileAdapter.notifyDataSetChanged();
            folderProgress.setVisibility(View.GONE);
            tvEmpty.setText(hasAccess
                    ? "This folder is empty."
                    : "Grant storage access above to browse folders.");
            tvEmpty.setVisibility(View.VISIBLE);
            syncCurrentFolderToDms();
        });
    }

    private static boolean isSizeSort(int mode) {
        return mode == SORT_SIZE_DESC || mode == SORT_SIZE_ASC;
    }

    private void showSortPicker() {
        new AlertDialog.Builder(this)
                .setTitle("Sort folders & files")
                .setSingleChoiceItems(SORT_LABELS, sortMode, (dialog, which) -> {
                    dialog.dismiss();
                    if (which == sortMode) return;
                    sortMode = which;
                    btnSort.setText(SORT_BUTTON_LABELS[sortMode]);
                    if (prefs != null) {
                        prefs.edit().putInt(KEY_SORT_MODE, sortMode).apply();
                    }
                    if (isSizeSort(sortMode)) {
                        resolveSizesAndApplySort(dirLoadGen.get(), true);
                    } else {
                        applyFilterAndSort(true);
                    }
                })
                .show();
    }

    /**
     * Resolves unknown file sizes asynchronously via single-syscall Os.stat() only when
     * the user chooses a Size sort mode, showing the top progress bar without blocking UI.
     */
    private void resolveSizesAndApplySort(int gen, boolean resetScroll) {
        List<FileEntry> needStat = new ArrayList<>();
        for (FileEntry e : allEntries) {
            if (!e.isDirectory && e.sizeBytes < 0) {
                needStat.add(e);
            }
        }
        if (needStat.isEmpty()) {
            applyFilterAndSort(resetScroll);
            return;
        }
        final int total = needStat.size();
        folderProgress.setIndeterminate(false);
        folderProgress.setMax(total);
        folderProgress.setProgress(0);
        folderProgress.setVisibility(View.VISIBLE);

        dirExecutor.execute(() -> {
            long lastTickMs = SystemClock.uptimeMillis();
            for (int i = 0; i < total; i++) {
                if ((i & 15) == 0 && gen != dirLoadGen.get()) return;
                FileEntry e = needStat.get(i);
                if (e.sizeBytes < 0) {
                    try {
                        StructStat st = Os.stat(e.file.getAbsolutePath());
                        e.sizeBytes = OsConstants.S_ISDIR(st.st_mode) ? 0L : st.st_size;
                    } catch (ErrnoException ex) {
                        e.sizeBytes = 0L;
                    }
                }
                int processed = i + 1;
                if (processed < total && (processed & 31) == 0) {
                    long now = SystemClock.uptimeMillis();
                    if (now - lastTickMs >= DIR_LOAD_PUBLISH_INTERVAL_MS) {
                        lastTickMs = now;
                        mainHandler.post(() -> {
                            if (gen == dirLoadGen.get() && !isDestroyed() && !isFinishing()) {
                                folderProgress.setProgress(processed);
                            }
                        });
                    }
                }
            }
            mainHandler.post(() -> {
                if (gen != dirLoadGen.get() || isDestroyed() || isFinishing()) return;
                folderProgress.setVisibility(View.GONE);
                applyFilterAndSort(resetScroll);
            });
        });
    }

    private void refreshTreeAndCurrentFolder() {
        if (!hasStorageAccess()) {
            Toast.makeText(this, "Grant storage access first", Toast.LENGTH_SHORT).show();
            return;
        }
        rebuildSessionTree(true);
        if (currentDir != null) {
            openDirectory(currentDir, false);
        }
    }

    private void ensureSessionTree() {
        if (sessionTree != null || !treeBuilding.compareAndSet(false, true)) return;
        runTreeBuild(false);
    }

    private void rebuildSessionTree(boolean showToast) {
        treeBuilding.set(true);
        runTreeBuild(showToast);
    }

    private void runTreeBuild(boolean showToast) {
        if (storageRoot == null) {
            treeBuilding.set(false);
            return;
        }
        final int gen = treeGen.incrementAndGet();
        mainHandler.post(() -> {
            if (!isDestroyed() && !isFinishing()) {
                folderProgress.setIndeterminate(true);
                folderProgress.setVisibility(View.VISIBLE);
            }
        });

        dirExecutor.execute(() -> {
            try {
                List<NativeDirScanner.DirEntry> raw = NativeDirScanner.buildTree(storageRoot);
                if (gen != treeGen.get()) return;

                if (raw == null) {
                    raw = buildTreeJavaFallback(storageRoot, gen);
                    if (gen != treeGen.get()) return;
                }

                List<TreeNode> nodes = new ArrayList<>(raw.size());
                Map<String, List<String>> subsByDir = new HashMap<>();

                for (int i = 0; i < raw.size(); i++) {
                    if ((i & 511) == 0 && gen != treeGen.get()) return;
                    NativeDirScanner.DirEntry d = raw.get(i);
                    boolean isDir = (d.kind == NativeDirScanner.KIND_DIR);
                    TreeNode node = new TreeNode(d.name, isDir);
                    if (node.isSubtitle) {
                        subsByDir.computeIfAbsent(node.parentRel, k -> new ArrayList<>()).add(node.name);
                    } else if (isDir || node.isVideo) {
                        nodes.add(node);
                    }
                }
                if (gen != treeGen.get()) return;

                sessionTree = nodes;
                sessionSubtitlesByDir = subsByDir;

                mainHandler.post(() -> {
                    if (gen != treeGen.get() || isDestroyed() || isFinishing()) return;
                    folderProgress.setVisibility(View.GONE);
                    if (!searchQuery.isEmpty()) {
                        applyFilterAndSort(true);
                    }
                    if (showToast) {
                        Toast.makeText(this, "Search index refreshed (" + nodes.size() + " items)", Toast.LENGTH_SHORT).show();
                    }
                });
            } finally {
                if (gen == treeGen.get()) {
                    treeBuilding.set(false);
                }
            }
        });
    }

    private List<NativeDirScanner.DirEntry> buildTreeJavaFallback(File root, int gen) {
        List<NativeDirScanner.DirEntry> out = new ArrayList<>();
        Deque<File> stack = new ArrayDeque<>();
        Deque<String> relStack = new ArrayDeque<>();
        stack.push(root);
        relStack.push("");

        while (!stack.isEmpty() && out.size() < 250_000) {
            if (gen != treeGen.get()) return out;
            File dir = stack.pop();
            String dirRel = relStack.pop();
            String[] names = dir.list();
            if (names == null) continue;
            for (String name : names) {
                if (name == null || name.isEmpty() || name.startsWith(".")) continue;
                File child = new File(dir, name);
                boolean isDir = child.isDirectory();
                if (isDir && "Android".equals(dirRel) && ("data".equals(name) || "obb".equals(name))) {
                    continue;
                }
                String childRel = dirRel.isEmpty() ? name : (dirRel + "/" + name);
                if (isDir) {
                    out.add(new NativeDirScanner.DirEntry(childRel, NativeDirScanner.KIND_DIR));
                    stack.push(child);
                    relStack.push(childRel);
                } else if (MediaItem.isVideoFile(name) || MediaItem.isSubtitleFile(name)) {
                    out.add(new NativeDirScanner.DirEntry(childRel, NativeDirScanner.KIND_FILE));
                }
            }
        }
        return out;
    }

    private String currentDirRelativePrefixLower() {
        if (currentDir == null || storageRoot == null) return "";
        String rootPath = storageRoot.getAbsolutePath();
        String curPath = currentDir.getAbsolutePath();
        if (curPath.equals(rootPath) || !curPath.startsWith(rootPath)) return "";
        String rel = curPath.substring(rootPath.length());
        if (rel.startsWith("/")) rel = rel.substring(1);
        if (rel.isEmpty()) return "";
        return (rel + "/").toLowerCase(Locale.ROOT);
    }

    private void applyFilterAndSort(boolean resetScroll) {
        String q = searchQuery.toLowerCase(Locale.ROOT);
        String[] tokens = q.isEmpty() ? null : q.split("\\s+");
        activeSearchTokens = tokens;

        List<FileEntry> filtered;
        if (tokens == null) {
            filtered = new ArrayList<>(allEntries);
        } else {
            List<TreeNode> tree = sessionTree;
            if (tree == null) {
                // First search in session: build the in-memory tree async while showing current-folder hits immediately
                ensureSessionTree();
                filtered = new ArrayList<>();
                for (FileEntry e : allEntries) {
                    if (matchesAllTokens(e, tokens)) {
                        filtered.add(e);
                    }
                }
            } else {
                String scopePrefixLower = currentDirRelativePrefixLower();
                int scopePrefixLen = scopePrefixLower.length();
                Map<String, List<String>> subsByDir = sessionSubtitlesByDir;
                Map<String, MediaItem.SubtitleIndex> subIndexCache = new HashMap<>();
                filtered = new ArrayList<>();

                for (int i = 0; i < tree.size(); i++) {
                    TreeNode node = tree.get(i);
                    if (scopePrefixLen > 0 && !node.relPathLower.startsWith(scopePrefixLower)) {
                        continue;
                    }
                    if (!matchesNodeAllTokens(node, tokens)) {
                        continue;
                    }
                    File f = new File(storageRoot, node.relPath);
                    MediaItem item = null;
                    if (node.isVideo) {
                        MediaItem.SubtitleIndex subIdx = subIndexCache.get(node.parentRel);
                        if (subIdx == null && subsByDir != null) {
                            List<String> dirSubs = subsByDir.get(node.parentRel);
                            if (dirSubs != null && !dirSubs.isEmpty()) {
                                File parentFile = node.parentRel.isEmpty()
                                        ? storageRoot : new File(storageRoot, node.parentRel);
                                subIdx = MediaItem.SubtitleIndex.buildFromNames(parentFile, dirSubs);
                                subIndexCache.put(node.parentRel, subIdx);
                            }
                        }
                        File parentFile = node.parentRel.isEmpty()
                                ? storageRoot : new File(storageRoot, node.parentRel);
                        item = MediaItem.fromName(parentFile, node.name, subIdx);
                    }
                    String parentDisplay = "";
                    if (!node.parentRel.isEmpty()) {
                        String relParent = (scopePrefixLen > 0 && node.parentRel.length() >= scopePrefixLen)
                                ? node.parentRel.substring(scopePrefixLen)
                                : (scopePrefixLen > 0 ? "" : node.parentRel);
                        if (!relParent.isEmpty()) {
                            parentDisplay = relParent.replace("/", " / ");
                        }
                    }
                    filtered.add(new FileEntry(f, node.isDirectory, item, node.isDirectory ? 0L : MediaItem.SIZE_UNKNOWN, parentDisplay));
                    if (filtered.size() >= 1500) break; // cap visible search hits for instant UI
                }
            }
        }

        filtered.sort(comparatorForSortMode(sortMode));

        entries.clear();
        entries.addAll(filtered);
        fileAdapter.notifyDataSetChanged();
        if (resetScroll && !entries.isEmpty()) {
            fileList.setSelection(0);
        }

        if (entries.isEmpty()) {
            if (tokens != null) {
                tvEmpty.setText(treeBuilding.get()
                        ? "Building search index..."
                        : "No files or folders match \"" + searchQuery + "\".");
            } else {
                tvEmpty.setText(hasStorageAccess()
                        ? "This folder is empty."
                        : "Grant storage access above to browse folders.");
            }
            tvEmpty.setVisibility(View.VISIBLE);
        } else {
            tvEmpty.setVisibility(View.GONE);
        }
    }

    private static boolean matchesNodeAllTokens(TreeNode node, String[] tokens) {
        for (String rawTok : tokens) {
            if (rawTok.isEmpty()) continue;
            String tok = (rawTok.charAt(0) == '.' && rawTok.length() > 1) ? rawTok.substring(1) : rawTok;
            boolean matched = node.nameLower.contains(rawTok)
                    || (!node.extLower.isEmpty() && (node.extLower.equals(tok) || node.extLower.contains(tok)))
                    || (!node.hdrLower.isEmpty() && matchesHdrToken(node.hdrLower, tok));
            if (!matched) return false;
        }
        return true;
    }

    private static boolean matchesAllTokens(FileEntry e, String[] tokens) {
        String hdrLower = e.effectiveHdrLower();
        for (String rawTok : tokens) {
            if (rawTok.isEmpty()) continue;
            String tok = (rawTok.charAt(0) == '.' && rawTok.length() > 1) ? rawTok.substring(1) : rawTok;
            boolean matched = e.nameLower.contains(rawTok)
                    || (!e.extLower.isEmpty() && (e.extLower.equals(tok) || e.extLower.contains(tok)))
                    || (!hdrLower.isEmpty() && matchesHdrToken(hdrLower, tok));
            if (!matched) return false;
        }
        return true;
    }

    private static boolean matchesHdrToken(String hdrLower, String tok) {
        if (hdrLower.contains(tok)) return true;
        if ((tok.equals("dv") || tok.equals("dovi")) && hdrLower.contains("dolby vision")) return true;
        if (tok.equals("dv2") && hdrLower.contains("dolby vision advanced")) return true;
        if (tok.equals("hdr10plus") && hdrLower.contains("hdr10+")) return true;
        return false;
    }

    private static Comparator<FileEntry> comparatorForSortMode(int mode) {
        return (a, b) -> {
            // Keep folders grouped first across all sort modes
            int groupA = a.isDirectory ? 0 : (a.mediaItem != null ? 1 : 2);
            int groupB = b.isDirectory ? 0 : (b.mediaItem != null ? 1 : 2);
            if (mode == SORT_SIZE_DESC || mode == SORT_SIZE_ASC) {
                // Group folders first (sorted by name), then all files sorted by size
                if (a.isDirectory != b.isDirectory) return a.isDirectory ? -1 : 1;
                if (a.isDirectory) return a.nameLower.compareTo(b.nameLower);
                long sa = Math.max(0L, a.sizeBytes);
                long sb = Math.max(0L, b.sizeBytes);
                int cmp = (mode == SORT_SIZE_DESC) ? Long.compare(sb, sa) : Long.compare(sa, sb);
                return (cmp != 0) ? cmp : a.nameLower.compareTo(b.nameLower);
            }
            if (groupA != groupB) return Integer.compare(groupA, groupB);
            if (mode == SORT_NAME_DESC) {
                return b.nameLower.compareTo(a.nameLower);
            }
            if (mode == SORT_TYPE) {
                if (!a.isDirectory) {
                    int extCmp = a.extLower.compareTo(b.extLower);
                    if (extCmp != 0) return extCmp;
                }
                return a.nameLower.compareTo(b.nameLower);
            }
            return a.nameLower.compareTo(b.nameLower);
        };
    }

    private static List<FileEntry> combineEntries(
            List<FileEntry> dirs, List<FileEntry> playable, List<FileEntry> others) {
        List<FileEntry> combined = new ArrayList<>(dirs.size() + playable.size() + others.size());
        combined.addAll(dirs);
        combined.addAll(playable);
        combined.addAll(others);
        return combined;
    }

    private void syncCurrentFolderToDms() {
        if (serverService == null || !serverService.isServerRunning()) return;
        List<MediaItem> folderMedia = new ArrayList<>();
        for (FileEntry e : allEntries) {
            if (e.mediaItem != null) folderMedia.add(e.mediaItem);
        }
        serverService.getServer().updateCatalog(folderMedia);
    }

    private void scanTvs() {
        if (!ensureLocalNetworkAccess()) return;
        tvSelectedTv.setText("Scanning Wi-Fi for Samsung TVs...");
        bgExecutor.execute(() -> {
            List<TvDevice> tvs = SsdpDiscovery.discover(getApplicationContext(), 2200);
            mainHandler.post(() -> {
                discoveredTvs.clear();
                discoveredTvs.addAll(tvs);
                if (discoveredTvs.isEmpty()) {
                    selectedTv = null;
                    tvSelectedTv.setText("No TV found — tap Scan TV");
                } else {
                    if (selectedTv == null || !containsTv(discoveredTvs, selectedTv.udn)) {
                        TvDevice preferred = findTvByUdn(discoveredTvs, preferredTvUdn);
                        selectedTv = (preferred != null) ? preferred : discoveredTvs.get(0);
                    }
                    tvSelectedTv.setText(selectedTv.displayLabel()
                            + (discoveredTvs.size() > 1 ? "  ▾" : ""));
                    tryCastPendingSharedItem();
                }
            });
        });
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(action)) {
            uri = intent.getData();
        } else if (Intent.ACTION_SEND.equals(action)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                uri = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            } else {
                @SuppressWarnings("deprecation")
                Uri legacy = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                uri = legacy;
            }
        }
        if (uri == null) return;

        File resolved = resolveUriToFile(uri);
        if (resolved == null || !resolved.isFile()) {
            Toast.makeText(this, "Could not resolve file path (grant All Files Access)", Toast.LENGTH_LONG).show();
            return;
        }
        if (!MediaItem.isPlayableMedia(resolved)) {
            Toast.makeText(this, "Only audio and video files can be cast", Toast.LENGTH_SHORT).show();
            return;
        }
        File parent = resolved.getParentFile();
        if (parent != null && parent.isDirectory()) {
            currentDir = parent;
        }
        pendingSharedItem = MediaItem.fromFile(resolved);
        tryCastPendingSharedItem();
    }

    private void tryCastPendingSharedItem() {
        if (pendingSharedItem == null) return;
        if (selectedTv == null || serverService == null || !serverService.isServerRunning()) return;
        MediaItem item = pendingSharedItem;
        pendingSharedItem = null;
        castMedia(item);
    }

    private File resolveUriToFile(Uri uri) {
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            String path = uri.getPath();
            return path != null ? new File(path) : null;
        }
        // Try MediaStore DATA column
        try (Cursor c = getContentResolver().query(uri, new String[]{MediaStore.MediaColumns.DATA}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(MediaStore.MediaColumns.DATA);
                if (idx >= 0) {
                    String path = c.getString(idx);
                    if (path != null && !path.isEmpty()) {
                        File f = new File(path);
                        if (f.isFile()) return f;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        // Try primary external storage document ID (e.g. primary:Movies/clip.mkv)
        try {
            if (DocumentsContract.isDocumentUri(this, uri)) {
                String docId = DocumentsContract.getDocumentId(uri);
                if (docId != null && docId.startsWith("primary:")) {
                    File f = new File(Environment.getExternalStorageDirectory(), docId.substring("primary:".length()));
                    if (f.isFile()) return f;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean containsTv(List<TvDevice> list, String udn) {
        return findTvByUdn(list, udn) != null;
    }

    private static TvDevice findTvByUdn(List<TvDevice> list, String udn) {
        if (udn == null) return null;
        for (TvDevice d : list) {
            if (d.udn.equals(udn)) return d;
        }
        return null;
    }

    private void showTvPicker() {
        if (discoveredTvs.isEmpty()) {
            scanTvs();
            return;
        }
        String[] names = new String[discoveredTvs.size()];
        for (int i = 0; i < discoveredTvs.size(); i++) {
            TvDevice d = discoveredTvs.get(i);
            names[i] = (d.isSamsung ? "[Samsung] " : "") + d.displayLabel() + " (" + d.hostIp + ")";
        }
        new AlertDialog.Builder(this)
                .setTitle("Select TV")
                .setItems(names, (dialog, which) -> {
                    selectedTv = discoveredTvs.get(which);
                    preferredTvUdn = selectedTv.udn;
                    if (prefs != null) {
                        prefs.edit().putString(KEY_LAST_TV_UDN, preferredTvUdn).apply();
                    }
                    currentVolume = -1;
                    tvSelectedTv.setText(selectedTv.displayLabel()
                            + (discoveredTvs.size() > 1 ? "  ▾" : ""));
                })
                .setNeutralButton("Rescan", (d, w) -> scanTvs())
                .show();
    }

    private void castMedia(MediaItem item) {
        if (selectedTv == null) {
            Toast.makeText(this, "No TV selected — tap Scan TV first", Toast.LENGTH_SHORT).show();
            scanTvs();
            return;
        }
        if (serverService == null || !serverService.isServerRunning()) {
            Toast.makeText(this, "Start the DLNA server first", Toast.LENGTH_SHORT).show();
            return;
        }
        serverService.refreshHostIp();
        updateServerUi();

        final TvDevice tv = selectedTv;
        final TizenDlnaServer server = serverService.getServer();

        nowPlayingBar.setVisibility(View.VISIBLE);
        tvNowTitle.setText(item.title);
        if (item.isAudio) {
            tvNowSub.setText(item.sizeBytes >= 0
                    ? "Audio  •  " + MediaItem.formatHumanSize(item.sizeBytes)
                    : "Audio");
        } else if (item.hasSubtitle()) {
            tvNowSub.setText("SUB: " + item.subtitleFile.getName());
        } else {
            tvNowSub.setText("No matching subtitle in folder");
        }
        btnPlayPause.setText("...");

        bgExecutor.execute(() -> {
            try {
                // Always stat live from disk before casting (never relies on cached size/subtitle).
                MediaItem fresh = item.withFreshMetadata();
                if (fresh == null) {
                    boolean isDir = item.videoFile.isDirectory();
                    mainHandler.post(() -> {
                        nowPlayingBar.setVisibility(View.GONE);
                        if (isDir) {
                            openDirectory(item.videoFile);
                        } else {
                            Toast.makeText(this, "File is no longer available", Toast.LENGTH_SHORT).show();
                        }
                    });
                    return;
                }
                TvController.pushAndPlay(tv, fresh, server);
                int vol = TvController.getVolume(tv);
                mainHandler.post(() -> {
                    currentItem = fresh;
                    currentDurationMs = fresh.durationMs;
                    currentPositionMs = 0;
                    isPlaying = true;
                    currentVolume = vol;
                    updatePlayPauseButton(true);
                    if (currentDurationMs > 0) {
                        seekBar.setMax((int) (currentDurationMs / 1000L));
                        seekBar.setProgress(0);
                        tvTime.setText("0:00 / " + MediaItem.formatHumanDuration(currentDurationMs));
                    }
                    if (fresh.isAudio) {
                        tvNowSub.setText("Audio  •  " + MediaItem.formatHumanSize(fresh.sizeBytes));
                    } else if (fresh.hasSubtitle()) {
                        tvNowSub.setText("SUB: " + fresh.subtitleFile.getName());
                    } else {
                        tvNowSub.setText("No matching subtitle in folder");
                    }
                    if (serverService != null) {
                        serverService.updateCastingState(fresh.title, true, fresh.hasSubtitle());
                    }
                    mainHandler.removeCallbacks(statusPoller);
                    if (activityStarted) {
                        mainHandler.postDelayed(statusPoller, 1000);
                    }
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    updatePlayPauseButton(false);
                    Toast.makeText(this, "Cast failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void togglePlayPause() {
        final TvDevice tv = selectedTv;
        if (tv == null) return;
        final boolean pauseNow = isPlaying;
        bgExecutor.execute(() -> {
            try {
                if (pauseNow) TvController.pause(tv);
                else TvController.play(tv);
                mainHandler.post(() -> {
                    isPlaying = !pauseNow;
                    updatePlayPauseButton(isPlaying);
                    if (serverService != null && currentItem != null) {
                        serverService.updateCastingState(currentItem.title, isPlaying, currentItem.hasSubtitle());
                    }
                });
            } catch (Exception ignored) {
            }
        });
    }

    private void stopCasting() {
        final TvDevice tv = selectedTv;
        mainHandler.removeCallbacks(statusPoller);
        currentItem = null;
        isPlaying = false;
        nowPlayingBar.setVisibility(View.GONE);
        if (serverService != null && serverService.isServerRunning()) {
            serverService.updateCastingState(null, false, false);
        }
        if (tv != null) {
            bgExecutor.execute(() -> {
                try {
                    TvController.stop(tv);
                } catch (Exception ignored) {
                }
            });
        }
    }

    private void seekRelative(long deltaMs) {
        seekTo(Math.max(0, currentPositionMs + deltaMs));
    }

    private void seekTo(long targetMs) {
        final TvDevice tv = selectedTv;
        if (tv == null) return;
        currentPositionMs = targetMs;
        bgExecutor.execute(() -> {
            try {
                TvController.seek(tv, targetMs);
            } catch (Exception ignored) {
            }
        });
    }

    private void adjustVolume(int delta) {
        final TvDevice tv = selectedTv;
        if (tv == null) return;
        bgExecutor.execute(() -> {
            try {
                int base = currentVolume >= 0 ? currentVolume : TvController.getVolume(tv);
                if (base < 0) base = 15;
                int next = Math.max(0, Math.min(100, base + delta));
                TvController.setVolume(tv, next);
                currentVolume = next;
                mainHandler.post(() ->
                        Toast.makeText(this, "TV Volume: " + next, Toast.LENGTH_SHORT).show());
            } catch (Exception ignored) {
            }
        });
    }

    private void requestLazyStat(FileEntry entry) {
        final int gen = dirLoadGen.get();
        entry.statRequested = true;
        statExecutor.execute(() -> {
            if (gen != dirLoadGen.get()) return;
            if (entry.mediaItem != null) {
                NativeDirScanner.MediaProbe probe = NativeDirScanner.probeMedia(entry.file);
                if (probe != null) {
                    entry.probe = probe;
                    entry.sizeBytes = probe.sizeBytes;
                    if (gen == dirLoadGen.get()) {
                        mainHandler.post(this::scheduleVisibleSizeRefresh);
                    }
                    return;
                }
            }
            try {
                StructStat st = Os.stat(entry.file.getAbsolutePath());
                if (OsConstants.S_ISDIR(st.st_mode)) {
                    entry.isDirectory = true;
                    entry.sizeBytes = 0L;
                } else {
                    entry.sizeBytes = st.st_size;
                }
            } catch (ErrnoException e) {
                entry.sizeBytes = 0L;
            }
            if (gen == dirLoadGen.get()) {
                mainHandler.post(this::scheduleVisibleSizeRefresh);
            }
        });
    }

    private void scheduleVisibleSizeRefresh() {
        if (!visibleSizeRefreshScheduled) {
            visibleSizeRefreshScheduled = true;
            mainHandler.postDelayed(visibleSizeRefreshRunnable, 50L);
        }
    }

    private static String formatMediaMeta(boolean isAudio, long sizeBytes, NativeDirScanner.MediaProbe probe) {
        StringBuilder sb = new StringBuilder(64);
        if (probe != null && probe.durationMs > 0) {
            sb.append(MediaItem.formatHumanDuration(probe.durationMs));
        }
        if (isAudio) {
            String codec = (probe != null && !probe.audioCodec.isEmpty()) ? probe.audioCodec : "Audio";
            if (sb.length() > 0) sb.append("  •  ");
            sb.append(codec);
        } else {
            String res = (probe != null) ? probe.resolutionLabel() : "";
            String vc = (probe != null) ? probe.videoCodec : "";
            String ac = (probe != null) ? probe.audioCodec : "";
            if (!res.isEmpty() || !vc.isEmpty()) {
                if (sb.length() > 0) sb.append("  •  ");
                if (!res.isEmpty()) {
                    sb.append(res);
                    if (!vc.isEmpty()) sb.append(' ');
                }
                if (!vc.isEmpty()) sb.append(vc);
            } else if (sb.length() == 0) {
                sb.append("Video");
            }
            if (!ac.isEmpty()) {
                sb.append("  •  ").append(ac);
            }
        }
        if (sizeBytes >= 0) {
            if (sb.length() > 0) sb.append("  •  ");
            sb.append(MediaItem.formatHumanSize(sizeBytes));
        }
        return sb.toString();
    }

    private static final class TreeNode {
        final String relPath;
        final String relPathLower;
        final String parentRel;
        final String name;
        final String nameLower;
        final String extLower;
        final String hdrLower;
        final boolean isDirectory;
        final boolean isVideo;
        final boolean isSubtitle;

        TreeNode(String relPath, boolean isDirectory) {
            this.relPath = relPath;
            this.relPathLower = relPath.toLowerCase(Locale.ROOT);
            int slash = relPath.lastIndexOf('/');
            this.parentRel = (slash > 0) ? relPath.substring(0, slash) : "";
            this.name = (slash >= 0) ? relPath.substring(slash + 1) : relPath;
            this.nameLower = this.name.toLowerCase(Locale.ROOT);
            this.isDirectory = isDirectory;
            this.extLower = isDirectory ? "" : MediaItem.extensionOf(this.nameLower);
            this.isVideo = !isDirectory && MediaItem.isVideoFile(this.name);
            this.isSubtitle = !isDirectory && MediaItem.isSubtitleFile(this.name);
            this.hdrLower = this.isVideo ? FileEntry.inferHdrFromNameLower(this.nameLower) : "";
        }
    }

    private static final class FileEntry {
        final File file;
        final String nameLower;
        final String extLower;
        final String filenameHdrLower;
        final String parentHint; // non-empty for recursive subfolder search results
        volatile boolean isDirectory;
        final MediaItem mediaItem; // non-null only for playable audio/video files
        volatile long sizeBytes;
        volatile NativeDirScanner.MediaProbe probe;
        volatile boolean statRequested;

        FileEntry(File file, boolean isDirectory, MediaItem mediaItem, long sizeBytes) {
            this(file, isDirectory, mediaItem, sizeBytes, "");
        }

        FileEntry(File file, boolean isDirectory, MediaItem mediaItem, long sizeBytes, String parentHint) {
            this.file = file;
            this.nameLower = file.getName().toLowerCase(Locale.ROOT);
            this.extLower = isDirectory ? "" : MediaItem.extensionOf(this.nameLower);
            this.filenameHdrLower = (!isDirectory && mediaItem != null && !mediaItem.isAudio)
                    ? inferHdrFromNameLower(this.nameLower) : "";
            this.parentHint = (parentHint != null) ? parentHint : "";
            this.isDirectory = isDirectory;
            this.mediaItem = mediaItem;
            this.sizeBytes = sizeBytes;
        }

        String effectiveHdrLower() {
            NativeDirScanner.MediaProbe p = probe;
            if (p != null && !p.hdrFormat.isEmpty()) {
                return p.hdrFormat.toLowerCase(Locale.ROOT);
            }
            return filenameHdrLower;
        }

        private static String inferHdrFromNameLower(String lower) {
            if (lower.contains("dolby.vision.advanced") || lower.contains("dolby vision advanced")
                    || lower.contains("dv.advanced") || hasAsciiToken(lower, "dv2")) {
                return "dolby vision advanced";
            }
            if (lower.contains("dolby.vision") || lower.contains("dolby vision")
                    || lower.contains("dovi") || hasAsciiToken(lower, "dv")) {
                return "dolby vision";
            }
            if (lower.contains("hdr10+ advanced") || lower.contains("hdr10+.advanced")
                    || lower.contains("hdr10plus.advanced") || lower.contains("hdr10plus advanced")
                    || lower.contains("hdr10p.adv")) {
                return "hdr10+ advanced";
            }
            if (lower.contains("hdr10+") || lower.contains("hdr10plus") || hasAsciiToken(lower, "hdr10p")) {
                return "hdr10+";
            }
            if (hasAsciiToken(lower, "hdr10")) return "hdr10";
            if (hasAsciiToken(lower, "hdr") || hasAsciiToken(lower, "hlg")) return "hdr";
            return "";
        }

        private static boolean hasAsciiToken(String s, String token) {
            int idx = s.indexOf(token);
            while (idx >= 0) {
                boolean leftOk = idx == 0 || !Character.isLetterOrDigit(s.charAt(idx - 1));
                int end = idx + token.length();
                boolean rightOk = end == s.length() || !Character.isLetterOrDigit(s.charAt(end));
                if (leftOk && rightOk) return true;
                idx = s.indexOf(token, idx + 1);
            }
            return false;
        }

        boolean isSelectable() {
            return isDirectory || mediaItem != null;
        }
    }

    private final class FileAdapter extends BaseAdapter {
        private final LayoutInflater inflater = LayoutInflater.from(MainActivity.this);

        @Override
        public int getCount() {
            return entries.size();
        }

        @Override
        public FileEntry getItem(int position) {
            return entries.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public boolean areAllItemsEnabled() {
            return false;
        }

        @Override
        public boolean isEnabled(int position) {
            return position >= 0 && position < entries.size() && entries.get(position).isSelectable();
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            ViewHolder vh;
            if (convertView == null) {
                convertView = inflater.inflate(R.layout.item_file, parent, false);
                vh = new ViewHolder(convertView);
                convertView.setTag(vh);
            } else {
                vh = (ViewHolder) convertView.getTag();
            }

            FileEntry entry = entries.get(position);
            String[] tokens = activeSearchTokens;
            if (tokens != null && tokens.length > 0) {
                vh.title.setMaxLines(Integer.MAX_VALUE);
                vh.title.setEllipsize(null);
                vh.title.setText(buildHighlightedTitle(entry.file.getName(), entry.nameLower, tokens));
            } else {
                vh.title.setMaxLines(1);
                vh.title.setEllipsize(TextUtils.TruncateAt.END);
                vh.title.setText(entry.file.getName());
            }

            String parentPrefix = entry.parentHint.isEmpty() ? "" : (entry.parentHint + "  •  ");
            if (entry.isDirectory) {
                vh.icon.setImageResource(R.drawable.ic_folder);
                vh.meta.setText(parentPrefix + "Folder");
                vh.hdrBadge.setVisibility(View.GONE);
                vh.subBadge.setVisibility(View.GONE);
                convertView.setAlpha(1.0f);
            } else if (entry.mediaItem != null) {
                MediaItem item = entry.mediaItem;
                vh.icon.setImageResource(item.isAudio ? R.drawable.ic_audio : R.drawable.ic_video);
                long sz = entry.sizeBytes;
                if (sz >= 0) {
                    vh.meta.setText(parentPrefix + formatMediaMeta(item.isAudio, sz, entry.probe));
                } else {
                    vh.meta.setText(parentPrefix + (item.isAudio ? "Audio" : "Video"));
                    if (!listFlinging && !entry.statRequested) {
                        requestLazyStat(entry);
                    }
                }
                if (!item.isAudio && entry.probe != null && !entry.probe.hdrFormat.isEmpty()) {
                    vh.hdrBadge.setVisibility(View.VISIBLE);
                    vh.hdrBadge.setText(entry.probe.hdrFormat);
                } else {
                    vh.hdrBadge.setVisibility(View.GONE);
                }
                if (item.hasSubtitle()) {
                    vh.subBadge.setVisibility(View.VISIBLE);
                    vh.subBadge.setText(item.subtitleType.toUpperCase(Locale.ROOT));
                } else {
                    vh.subBadge.setVisibility(View.GONE);
                }
                convertView.setAlpha(1.0f);
            } else {
                vh.icon.setImageResource(R.drawable.ic_file);
                long sz = entry.sizeBytes;
                if (sz >= 0) {
                    vh.meta.setText(parentPrefix + MediaItem.formatHumanSize(sz) + "  •  Not selectable");
                } else {
                    vh.meta.setText(parentPrefix + "Not selectable");
                }
                vh.hdrBadge.setVisibility(View.GONE);
                vh.subBadge.setVisibility(View.GONE);
                convertView.setAlpha(0.42f);
            }
            return convertView;
        }
    }

    private CharSequence buildHighlightedTitle(String rawName, String nameLower, String[] tokens) {
        int rawLen = rawName.length();
        SpannableString span = null;
        for (String tok : tokens) {
            if (tok == null || tok.isEmpty()) continue;
            int tokLen = tok.length();
            int idx = nameLower.indexOf(tok);
            while (idx >= 0 && idx < rawLen) {
                int end = Math.min(rawLen, idx + tokLen);
                if (span == null) {
                    span = new SpannableString(rawName);
                }
                span.setSpan(new BackgroundColorSpan(highlightBgColor), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                span.setSpan(new ForegroundColorSpan(highlightFgColor), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                span.setSpan(new StyleSpan(Typeface.BOLD), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                idx = nameLower.indexOf(tok, idx + tokLen);
            }
        }
        return span != null ? span : rawName;
    }

    private static final class ViewHolder {
        final ImageView icon;
        final TextView title;
        final TextView meta;
        final TextView hdrBadge;
        final TextView subBadge;

        ViewHolder(View root) {
            icon = root.findViewById(R.id.item_icon);
            title = root.findViewById(R.id.item_title);
            meta = root.findViewById(R.id.item_meta);
            hdrBadge = root.findViewById(R.id.item_hdr_badge);
            subBadge = root.findViewById(R.id.item_sub_badge);
        }
    }
}
