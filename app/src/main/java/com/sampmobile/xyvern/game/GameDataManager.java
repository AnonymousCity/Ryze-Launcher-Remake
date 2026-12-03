package com.sampmobile.xyvern.game;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.sampmobile.xyvern.R;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Remote maintenance gate + single-package game-data installer.
 *
 * The launcher downloads ONE complete data package (files.zip hosted on
 * MediaFire) instead of the old Lite/Full per-file manifests. Completion is
 * version-pinned: once the configured data_version is installed and verified,
 * the launcher never asks to download again.
 */
public final class GameDataManager {
    private static final String APP_CONFIG = "https://raw.githubusercontent.com/Kallzzxa/hehehaha/refs/heads/main/app.json";
    private static final String FALLBACK_DATA_PAGE = "https://www.mediafire.com/file/rhkel93l3frrgtn/files.zip/file";
    private static final String FALLBACK_DATA_VERSION = "1";

    private static final String PREFS = "samp_game_data";
    private static final String KEY_DATA_VERSION = "data_version";
    private static final String MARKER = "SAMP/.data_ready";

    /** User-Agent browser: host download (MediaFire) menolak / menyajikan HTML berbeda untuk UA non-browser. */
    public static final String BROWSER_UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    private static final int ACCENT = Color.rgb(240, 180, 41); // emas/amber modern (#F0B429)
    private static final int CARD = Color.rgb(29, 35, 52);
    private static final int WHITE = Color.rgb(245, 247, 255);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();

    public interface ReadyCallback { void onReady(); }

    private static final class DataInfo {
        String url;        // may be a MediaFire file page or a direct link
        String version;
        long size;         // expected bytes, 0 = unknown
        String sentinel;   // relative path that must exist after extract, "" = skip
    }

    private GameDataManager() {}

    public static void checkAndPrepare(Activity activity, ReadyCallback callback) {
        showLoading(activity, "Memeriksa Launcher", "Menghubungkan ke server konfigurasi...");
        IO.execute(() -> {
            try {
                JSONObject config = getJson(APP_CONFIG);
                boolean status = config.optBoolean("status", false)
                        && config.optBoolean("app_status", true)
                        && config.optBoolean("app_server_status", true);
                if (!status) {
                    MAIN.post(() -> showMaintenance(activity));
                    return;
                }
                DataInfo info = new DataInfo();
                info.url = config.optString("data_url", FALLBACK_DATA_PAGE);
                if (info.url.isEmpty()) info.url = FALLBACK_DATA_PAGE;
                info.version = config.optString("data_version", FALLBACK_DATA_VERSION);
                if (info.version.isEmpty()) info.version = FALLBACK_DATA_VERSION;
                info.size = config.optLong("data_size", 0);
                info.sentinel = config.optString("data_sentinel", "SAMP/SAMP.ide");

                String installed = activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE)
                        .getString(KEY_DATA_VERSION, "");
                if (info.version.equals(installed) && isInstalled(activity, info)) {
                    MAIN.post(() -> { dismissLoading(); if (!activity.isFinishing()) callback.onReady(); });
                    return;
                }
                // Data ditempel manual (bukan download): file game sudah ada di
                // storage tapi marker .data_ready + pref data_version belum
                // tercatat (keduanya baru ditulis setelah download+ekstrak),
                // jadi data tempelan tidak akan pernah lolos isInstalled().
                // Adopsi data yang sudah ada: tulis marker + versi, lalu
                // lanjut main tanpa download.
                if (hasPastedData(activity, info)) {
                    android.util.Log.i("GameDataManager",
                            "Adopted pasted game data (sentinel present, version " + info.version + ")");
                    markInstalled(activity, info);
                    MAIN.post(() -> { dismissLoading(); if (!activity.isFinishing()) callback.onReady(); });
                    return;
                }
                final DataInfo fi = info;
                MAIN.post(() -> showDownloadOffer(activity, fi, callback));
            } catch (Exception e) {
                android.util.Log.e("GameDataManager", "Config check failed", e);
                // Offline / server config gagal, tapi data game sudah lengkap: tetap boleh main.
                if (com.sampmobile.xyvern.launcher.util.GameDataVerifier.verifyGameData(activity).isValid) {
                    MAIN.post(() -> { dismissLoading(); if (!activity.isFinishing()) callback.onReady(); });
                    return;
                }
                MAIN.post(() -> showNetworkError(activity, e.getMessage(), callback));
            }
        });
    }

    /** Version-pinned completion check: marker + version + optional sentinel file. */
    private static boolean isInstalled(Activity a, DataInfo info) {
        try {
            File root = a.getExternalFilesDir(null);
            if (root == null) return false;
            File marker = new File(root, MARKER);
            if (!marker.isFile()) return false;
            if (info.sentinel != null && !info.sentinel.isEmpty()) {
                File s = new File(root, info.sentinel);
                if (!s.exists()) return false;
            }
            // game root must not be empty
            String[] list = root.list();
            return list != null && list.length > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Data game sudah ada di storage karena ditempel manual (bukan hasil
     * download launcher): sentinel ada + folder game tidak kosong. Marker
     * .data_ready dan pref data_version SENGAJA tidak dicek di sini —
     * keduanya baru ditulis setelah download+ekstrak, jadi data tempelan
     * tidak akan pernah lolos isInstalled() tanpa cabang ini.
     */
    private static boolean hasPastedData(Activity a, DataInfo info) {
        try {
            // Data yang lolos verifikasi launcher (5 file inti) dianggap sudah ada,
            // walau sentinel dari app.json tidak ditemukan.
            if (com.sampmobile.xyvern.launcher.util.GameDataVerifier.verifyGameData(a).isValid) return true;
            File root = a.getExternalFilesDir(null);
            if (root == null) return false;
            if (info.sentinel == null || info.sentinel.isEmpty()) return false;
            File s = new File(root, info.sentinel);
            if (!s.exists()) return false;
            String[] list = root.list();
            return list != null && list.length > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void markInstalled(Context a, DataInfo info) {
        try {
            File root = a.getExternalFilesDir(null);
            if (root == null) return;
            File marker = new File(root, MARKER);
            File parent = marker.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (OutputStream os = new FileOutputStream(marker)) {
                os.write(info.version.getBytes("UTF-8"));
            }
            a.getSharedPreferences(PREFS, Activity.MODE_PRIVATE)
                    .edit().putString(KEY_DATA_VERSION, info.version).apply();
        } catch (Exception e) {
            android.util.Log.e("GameDataManager", "markInstalled failed", e);
        }
    }

    /** Resolve a MediaFire file-page URL to a direct download URL. */
    private static String resolveDownloadUrl(String url) throws Exception {
        if (url.contains("mediafire.com/file/")) {
            String html = getText(url);
            Matcher m = Pattern.compile("https://download\\d*\\.mediafire\\.com/[^\\s\"'<>]+")
                    .matcher(html);
            if (m.find()) return m.group(0);
            throw new Exception("Tidak bisa menemukan link download langsung dari MediaFire.");
        }
        return url;
    }

    // ---------------------------------------------------------- UI: offer --
    private static volatile AlertDialog loadingDialog;
    private static void showLoading(Activity a, String title, String message) {
        if (a.isFinishing()) return;
        LinearLayout root = panel(a); root.setPadding(dp(a,24),dp(a,22),dp(a,24),dp(a,22));
        TextView h = text(a,title,21,true); TextView m = text(a,message,14,false); m.setTextColor(Color.LTGRAY);
        ProgressBar p = new ProgressBar(a); p.setIndeterminate(true);
        root.addView(h); addGap(a,root,8); root.addView(m); addGap(a,root,18); root.addView(p);
        AlertDialog d = new AlertDialog.Builder(a).setView(root).setCancelable(false).create();
        d.setOnShowListener(v -> styleWindow(a,d)); loadingDialog=d; d.show(); styleWindow(a,d);
    }
    private static void dismissLoading() { try { if (loadingDialog != null && loadingDialog.isShowing()) loadingDialog.dismiss(); } catch(Exception ignored) {} loadingDialog=null; }

    private static void showMaintenance(Activity a) {
        if (a.isFinishing()) return; dismissLoading(); setImmersive(a, false);
        LinearLayout root = panel(a); root.setPadding(dp(a,24),dp(a,24),dp(a,24),dp(a,22));
        ImageView icon=iconView(a,R.drawable.ic_gear,56);
        TextView title=text(a,"M-SAMP Maintenance",22,true); title.setGravity(Gravity.CENTER);
        TextView msg=text(a,"Client SAMP sedang maintenance untuk update.",14,false); msg.setTextColor(Color.LTGRAY); msg.setGravity(Gravity.CENTER);
        Button exit=button(a,"KELUAR"); exit.setOnClickListener(v -> { a.finishAffinity(); android.os.Process.killProcess(android.os.Process.myPid()); });
        root.addView(icon); addGap(a,root,8); root.addView(title); addGap(a,root,10); root.addView(msg); addGap(a,root,22); root.addView(exit);
        AlertDialog d=new AlertDialog.Builder(a).setView(root).setCancelable(false).create(); d.show(); styleWindow(a,d);
    }

    private static void showNetworkError(Activity a, String detail, ReadyCallback cb) {
        if (a.isFinishing()) return; dismissLoading(); setImmersive(a, false);
        new AlertDialog.Builder(a).setTitle("Gagal memuat data game")
                .setMessage("Tidak bisa membaca app.json. Periksa internet lalu coba lagi.\n\n" + (detail == null ? "" : detail))
                .setCancelable(false).setPositiveButton("COBA LAGI", (d,w) -> checkAndPrepare(a,cb))
                .setNegativeButton("KELUAR", (d,w) -> a.finishAffinity()).show();
    }

    private static void showDownloadOffer(Activity a, DataInfo info, ReadyCallback cb) {
        if (a.isFinishing()) return; dismissLoading(); setImmersive(a, true);
        LinearLayout root=panel(a); root.setPadding(dp(a,22),dp(a,22),dp(a,22),dp(a,20));
        ImageView icon=iconView(a,R.drawable.ic_package,56);
        TextView title=text(a,"Download Game Data",22,true); title.setGravity(Gravity.CENTER);
        String sizeTxt = info.size > 0 ? " • " + fmtBytes(info.size) : "";
        TextView sub=text(a,"Paket data lengkap" + sizeTxt + "\nVersi " + info.version + " — cukup download sekali.",14,false);
        sub.setTextColor(Color.LTGRAY); sub.setGravity(Gravity.CENTER);
        Button dl=button(a,"DOWNLOAD SEKARANG");
        root.addView(icon); addGap(a,root,6); root.addView(title); addGap(a,root,8);
        root.addView(sub); addGap(a,root,18); root.addView(dl);
        AlertDialog d=new AlertDialog.Builder(a).setView(root).setCancelable(false).create(); d.show(); styleWindow(a,d);
        dl.setOnClickListener(v -> { d.dismiss(); startInstall(a, info, cb); });
    }

    // ---------------------------------------------------------- UI: progress
    private static final class ProgressUi {
        AlertDialog dialog;
        TextView phase, detail, speed;
        ProgressBar bar;
    }

    private static ProgressUi showProgress(Activity a, DataInfo info) {
        setImmersive(a, true);
        LinearLayout root=panel(a); root.setPadding(dp(a,22),dp(a,22),dp(a,24),dp(a,20));
        ImageView pic=iconView(a,R.drawable.ic_download,48);
        TextView title=text(a,"Menyiapkan Game Data",21,true); title.setGravity(Gravity.CENTER);
        TextView phase=text(a,"Menghubungkan...",14,false); phase.setTextColor(Color.LTGRAY);
        ProgressBar bar=new ProgressBar(a,null,android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000); bar.setProgress(0);
        bar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        TextView detail=text(a,"",13,false); detail.setTextColor(Color.LTGRAY);
        TextView speed=text(a,"",13,false); speed.setTextColor(Color.LTGRAY);
        root.addView(pic); addGap(a,root,6); root.addView(title); addGap(a,root,10); root.addView(phase); addGap(a,root,12);
        root.addView(bar); addGap(a,root,8); root.addView(detail); addGap(a,root,2); root.addView(speed);
        AlertDialog d=new AlertDialog.Builder(a).setView(root).setCancelable(false).create();
        d.show(); styleWindow(a,d);
        ProgressUi ui=new ProgressUi(); ui.dialog=d; ui.phase=phase; ui.detail=detail; ui.speed=speed; ui.bar=bar;
        return ui;
    }

    // ---------------------------------------------------------- install ----
    private static void startInstall(Activity a, DataInfo info, ReadyCallback cb) {
        if (a.isFinishing()) return;
        // Keep the same progress dialog look, but the actual download runs in
        // GameDataDownloadService (foreground service) so it survives the app
        // being closed, resumes via Range + .part, and retries transient errors.
        readyCallback = cb;
        registerProgressUi(a);
        GameDataDownloadService.start(a,
                GameDataDownloadService.ACTION_GAME_DATA,
                info.url, info.version, info.size, info.sentinel);
    }

    /** Active callback wired by the foreground activity, replayed when done. */
    private static volatile ReadyCallback readyCallback;

    /** Show the progress dialog and observe service state; dismiss on DONE. */
    private static void registerProgressUi(Activity a) {
        ProgressUi ui = showProgress(a, null);
        GameDataDownloadService.Listener l = s -> {
            if (a.isFinishing() || a.isDestroyed()) { unregisterProgressUi(); return; }
            MAIN.post(() -> {
                try {
                    if (!ui.dialog.isShowing()) return;
                    if (s.detail != null) {
                        ui.phase.setText(phaseLabel(s.phase));
                        ui.detail.setText(s.detail);
                        ui.speed.setText("");
                    }
                    ui.bar.setProgress(s.percent * 10);
                } catch (Exception ignored) {}
                if (s.phase == GameDataDownloadService.PHASE_DONE) {
                    unregisterProgressUi();
                    dismissLoading();
                    setImmersive(a, false);
                    Toast.makeText(a, "Game data siap dimainkan", Toast.LENGTH_SHORT).show();
                    ReadyCallback cb = readyCallback;
                    if (cb != null && !a.isFinishing()) cb.onReady();
                } else if (s.phase == GameDataDownloadService.PHASE_FAILED) {
                    unregisterProgressUi();
                    if (!a.isFinishing()) {
                        new AlertDialog.Builder(a).setTitle("Download gagal")
                                .setMessage(s.error == null ? "Silakan coba lagi." : s.error)
                                .setCancelable(false)
                                .setPositiveButton("COBA LAGI", (x, w) ->
                                        GameDataDownloadService.autoResume(a))
                                .setNegativeButton("KELUAR", (x, w) -> a.finishAffinity())
                                .show();
                    }
                }
            });
        };
        GameDataDownloadService.addListener(l);
        progressListener = l;
    }

    private static void unregisterProgressUi() {
        if (progressListener != null) { GameDataDownloadService.removeListener(progressListener); progressListener = null; }
    }
    private static volatile GameDataDownloadService.Listener progressListener;

    private static String phaseLabel(int p) {
        switch (p) {
            case GameDataDownloadService.PHASE_CONNECT:  return "Menyiapkan download...";
            case GameDataDownloadService.PHASE_DOWNLOAD: return "Mengunduh game data...";
            case GameDataDownloadService.PHASE_EXTRACT:  return "Mengekstrak data...";
            case GameDataDownloadService.PHASE_DONE:     return "Selesai";
            default: return "Menunggu...";
        }
    }

    /**
     * Called by GameDataDownloadService when its download completes: verify,
     * extract, sentinel-check and drop the .data_ready marker.
     */
    public static void finalizeGameDataInstall(Context c, File zipFile, String version, String sentinel) throws Exception {
        try (ZipFile zip = new ZipFile(zipFile)) {
            int totalEntries = zip.size();
            if (totalEntries <= 0) throw new Exception("File zip kosong / rusak.");
            java.util.ArrayList<String> names = new java.util.ArrayList<>(totalEntries);
            java.util.Enumeration<? extends ZipEntry> scan = zip.entries();
            while (scan.hasMoreElements()) names.add(scan.nextElement().getName());
            final String stripPrefix = detectStripPrefix(names);

            File root = c.getExternalFilesDir(null);
            if (root == null) throw new Exception("Penyimpanan tidak tersedia.");
            final String rootCanon = root.getCanonicalPath() + File.separator;

            java.util.Enumeration<? extends ZipEntry> en = zip.entries();
            byte[] buf = new byte[128 * 1024];
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String name = e.getName();
                if (!stripPrefix.isEmpty()) {
                    if (!name.startsWith(stripPrefix)) continue;
                    name = name.substring(stripPrefix.length());
                }
                if (name.isEmpty()) continue;
                File target = new File(root, name);
                String canon = target.getCanonicalPath();
                if (!canon.startsWith(rootCanon) && !canon.equals(root.getCanonicalPath()))
                    throw new Exception("Entri zip tidak valid: " + name);
                if (e.isDirectory()) {
                    target.mkdirs();
                } else {
 