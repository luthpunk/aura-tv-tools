package com.gathin.auratvtools.mirror;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import io.github.muntashirakon.adb.AdbStream;
import io.konnecttv.TvViewModel;
import io.konnecttv.adb.Adb;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.Random;

/**
 * Modern STB Screen Mirroring matching Aura TV Tools Dark Aesthetic:
 * - 3-Tier Ultra Low-Latency Engine for maximum STB compatibility (Android 5-15):
 *     Tier 1 (Default): scrcpy-server v3.1 via app_process + localabstract ADB tunnel (zero stuck frames, ~60-150ms)
 *     Tier 2 (Auto-fallback): screenrecord H.264 with low-latency NAL flush
 *     Tier 3 (Last-resort): Optimized screencap PNG Snapshot
 * - 16:9 Live Video / Snapshot Viewport docked strictly left
 * - Sleek Matte Dark Remote Sidebar with unified circular D-Pad and tactile feedback
 * - Instant Screenshot capture with dialog preview
 */
public class MirrorActivity extends Activity implements SurfaceHolder.Callback {

    private static final String SCRCPY_ASSET = "scrcpy-server.jar";
    private static final String SCRCPY_REMOTE_PATH = "/data/local/tmp/aura-scrcpy-3.1.jar";
    private static final String SCRCPY_VERSION = "3.1";
    private static final long PACKET_FLAG_CONFIG = 1L << 63;
    private static final long PACKET_FLAG_KEY_FRAME = 1L << 62;
    private static final long PACKET_PTS_MASK = 0x3FFFFFFFFFFFFFFFL;

    private static final int COLOR_BG = 0xFF0C0C0F;
    private static final int COLOR_CARD = 0xFF16161B;
    private static final int COLOR_BORDER = 0xFF222229;
    private static final int COLOR_RAISED = 0xFF1F1F26;
    private static final int COLOR_TEXT = 0xFFECEEF4;
    private static final int COLOR_MUTED = 0xFF8A8D99;
    private static final int COLOR_ACCENT = 0xFF7CF0B0;
    private static final int COLOR_ACCENT_BG = 0xFF10201A;
    private static final int COLOR_DANGER = 0xFFFF7A7A;

    private SurfaceView surfaceView;
    private ImageView frameView;
    private TextView statusBadge;
    private TextView modeBtn;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private volatile boolean running = false;
    private volatile boolean surfaceReady = false;
    private Thread streamThread;
    private volatile AdbStream activeServerStream;
    private volatile AdbStream activeVideoStream;

    // 0 = 720p Live (scrcpy -> screenrecord -> snapshot), 1 = 480p Fast, 2 = Snapshot
    private volatile int currentMode = 0;
    private volatile Bitmap latestFrameBitmap = null;
    private volatile boolean scrcpyPushedThisSession = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);

        buildUi();

        Adb adb = TvViewModel.Companion.getActiveAdb();
        if (adb == null || !adb.isConnected()) {
            Toast.makeText(this, "STB belum terhubung di aplikasi! Silakan hubungkan TV terlebih dahulu.", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        if (statusBadge != null) {
            statusBadge.setText("● MENGHUBUNGKAN 720p...");
        }
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(COLOR_BG);

        // -------------------------------------------------------------
        // LEFT: 16:9 Video Viewport (Full height, docked strictly left)
        // -------------------------------------------------------------
        FrameLayout videoContainer = new FrameLayout(this) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int totalH = MeasureSpec.getSize(heightMeasureSpec);
                int totalW = MeasureSpec.getSize(widthMeasureSpec);
                int targetW = (totalH * 16) / 9;
                int maxVideoW = totalW - dp(220);
                if (maxVideoW > 0 && targetW > maxVideoW) {
                    targetW = maxVideoW;
                }
                super.onMeasure(
                        MeasureSpec.makeMeasureSpec(targetW, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(totalH, MeasureSpec.EXACTLY));
            }
        };
        videoContainer.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        videoContainer.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        frameView = new ImageView(this);
        frameView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        frameView.setVisibility(View.GONE);
        videoContainer.addView(frameView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(videoContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // -------------------------------------------------------------
        // RIGHT: Dedicated Modern Dark Remote Sidebar
        // -------------------------------------------------------------
        ScrollView sidebarScroll = new ScrollView(this);
        sidebarScroll.setFillViewport(true);
        sidebarScroll.setBackgroundColor(COLOR_BG);

        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        sidebarScroll.setLayoutParams(scrollLp);

        LinearLayout sidebar = new LinearLayout(this);
        sidebar.setOrientation(LinearLayout.VERTICAL);
        sidebar.setGravity(Gravity.CENTER_HORIZONTAL);
        sidebar.setPadding(dp(12), dp(10), dp(12), dp(12));

        // 1. Top Section: Mode, Screenshot, Close
        LinearLayout topControls = new LinearLayout(this);
        topControls.setOrientation(LinearLayout.HORIZONTAL);
        topControls.setGravity(Gravity.CENTER_VERTICAL);
        topControls.setPadding(0, 0, 0, dp(8));

        modeBtn = createSidebarTopBtn("⚡ 720p Live", this::cycleMode);
        topControls.addView(modeBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView shotBtn = createSidebarTopBtn("📸", this::captureAndSaveShot);
        LinearLayout.LayoutParams shotLp = new LinearLayout.LayoutParams(dp(42), dp(36));
        shotLp.setMargins(dp(6), 0, dp(6), 0);
        topControls.addView(shotBtn, shotLp);

        TextView closeBtn = createSidebarTopBtn("✕", this::finish);
        topControls.addView(closeBtn, new LinearLayout.LayoutParams(dp(36), dp(36)));

        sidebar.addView(topControls, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Status Badge
        statusBadge = new TextView(this);
        statusBadge.setText("● MENGHUBUNGKAN...");
        statusBadge.setTextColor(COLOR_ACCENT);
        statusBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        statusBadge.setTypeface(Typeface.DEFAULT_BOLD);
        statusBadge.setGravity(Gravity.CENTER);
        statusBadge.setPadding(dp(8), dp(4), dp(8), dp(4));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(COLOR_ACCENT_BG);
        badgeBg.setCornerRadius(dp(99));
        badgeBg.setStroke(dp(1), 0xFF1A382B);
        statusBadge.setBackground(badgeBg);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.bottomMargin = dp(10);
        sidebar.addView(statusBadge, sbLp);

        // 2. Middle Section: Sleek D-PAD matching Aura TV Tools
        FrameLayout dpadContainer = new FrameLayout(this);
        int dpadSize = dp(176);
        LinearLayout.LayoutParams dpadLp = new LinearLayout.LayoutParams(dpadSize, dpadSize);
        dpadLp.gravity = Gravity.CENTER_HORIZONTAL;
        dpadLp.bottomMargin = dp(12);
        dpadContainer.setLayoutParams(dpadLp);

        GradientDrawable dpadBg = new GradientDrawable();
        dpadBg.setShape(GradientDrawable.OVAL);
        dpadBg.setColor(COLOR_CARD);
        dpadBg.setStroke(dp(1), COLOR_BORDER);
        dpadContainer.setBackground(dpadBg);

        // Directional buttons around center
        TextView upBtn = createDpadArrowBtn("▲", KeyEvent.KEYCODE_DPAD_UP);
        FrameLayout.LayoutParams upLp = new FrameLayout.LayoutParams(dp(54), dp(48), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        dpadContainer.addView(upBtn, upLp);

        TextView downBtn = createDpadArrowBtn("▼", KeyEvent.KEYCODE_DPAD_DOWN);
        FrameLayout.LayoutParams downLp = new FrameLayout.LayoutParams(dp(54), dp(48), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        dpadContainer.addView(downBtn, downLp);

        TextView leftBtn = createDpadArrowBtn("◀", KeyEvent.KEYCODE_DPAD_LEFT);
        FrameLayout.LayoutParams leftLp = new FrameLayout.LayoutParams(dp(48), dp(54), Gravity.START | Gravity.CENTER_VERTICAL);
        dpadContainer.addView(leftBtn, leftLp);

        TextView rightBtn = createDpadArrowBtn("▶", KeyEvent.KEYCODE_DPAD_RIGHT);
        FrameLayout.LayoutParams rightLp = new FrameLayout.LayoutParams(dp(48), dp(54), Gravity.END | Gravity.CENTER_VERTICAL);
        dpadContainer.addView(rightBtn, rightLp);

        // Center OK Button
        TextView okBtn = new TextView(this);
        okBtn.setText("OK");
        okBtn.setTextColor(COLOR_ACCENT);
        okBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        okBtn.setTypeface(Typeface.DEFAULT_BOLD);
        okBtn.setGravity(Gravity.CENTER);
        GradientDrawable okBg = new GradientDrawable();
        okBg.setShape(GradientDrawable.OVAL);
        okBg.setColor(COLOR_RAISED);
        okBg.setStroke(dp(1), COLOR_BORDER);
        okBtn.setBackground(okBg);
        applyPressFeedback(okBtn);
        okBtn.setOnClickListener(v -> {
            vibrate(14);
            sendAdbKey(KeyEvent.KEYCODE_DPAD_CENTER);
        });
        FrameLayout.LayoutParams okLp = new FrameLayout.LayoutParams(dp(68), dp(68), Gravity.CENTER);
        dpadContainer.addView(okBtn, okLp);

        sidebar.addView(dpadContainer);

        // 3. Lower Section: Functional Remote Grid
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(createSmallRemoteBtn("⮌ Back", KeyEvent.KEYCODE_BACK), gridSmallLp());
        row1.addView(createSmallRemoteBtn("⌂ Home", KeyEvent.KEYCODE_HOME), gridSmallLp());
        row1.addView(createSmallRemoteBtn("≡ Menu", KeyEvent.KEYCODE_MENU), gridSmallLp());
        sidebar.addView(row1, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(createSmallRemoteBtn("Vol −", KeyEvent.KEYCODE_VOLUME_DOWN), gridSmallLp());
        row2.addView(createSmallRemoteBtn("🔇 Mute", KeyEvent.KEYCODE_VOLUME_MUTE), gridSmallLp());
        row2.addView(createSmallRemoteBtn("Vol +", KeyEvent.KEYCODE_VOLUME_UP), gridSmallLp());
        sidebar.addView(row2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        sidebarScroll.addView(sidebar);
        root.addView(sidebarScroll);

        setContentView(root);
    }

    private void sendAdbKey(int keyCode) {
        Adb adb = TvViewModel.Companion.getActiveAdb();
        if (adb != null) {
            new Thread(() -> {
                try {
                    adb.keyevent(keyCode);
                } catch (Exception ignored) {}
            }).start();
        }
    }

    private TextView createDpadArrowBtn(String arrow, final int keyCode) {
        TextView btn = new TextView(this);
        btn.setText(arrow);
        btn.setTextColor(COLOR_TEXT);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        applyPressFeedback(btn);
        btn.setOnClickListener(v -> {
            vibrate(12);
            sendAdbKey(keyCode);
        });
        return btn;
    }

    private TextView createSidebarTopBtn(String label, final Runnable action) {
        TextView btn = new TextView(this);
        btn.setText(label);
        btn.setTextColor(COLOR_TEXT);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(6), dp(6), dp(6), dp(6));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_CARD);
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(1), COLOR_BORDER);
        btn.setBackground(bg);

        applyPressFeedback(btn);
        btn.setOnClickListener(v -> {
            vibrate(10);
            action.run();
        });
        return btn;
    }

    private TextView createSmallRemoteBtn(String label, final int keyCode) {
        TextView btn = new TextView(this);
        btn.setText(label);
        btn.setTextColor(COLOR_TEXT);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(0, dp(10), 0, dp(10));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_CARD);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), COLOR_BORDER);
        btn.setBackground(bg);

        applyPressFeedback(btn);
        btn.setOnClickListener(v -> {
            vibrate(10);
            sendAdbKey(keyCode);
        });
        return btn;
    }

    private LinearLayout.LayoutParams gridSmallLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        return lp;
    }

    private static void applyPressFeedback(final View view) {
        view.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(60).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(60).start();
                    break;
            }
            return false;
        });
    }

    private void cycleMode() {
        currentMode = (currentMode + 1) % 3;
        if (currentMode == 0) {
            modeBtn.setText("⚡ 720p Live");
            statusBadge.setText("● MENGHUBUNGKAN 720p...");
            frameView.setVisibility(View.GONE);
        } else if (currentMode == 1) {
            modeBtn.setText("⚡ 480p Fast");
            statusBadge.setText("● MENGHUBUNGKAN 480p...");
            frameView.setVisibility(View.GONE);
        } else {
            modeBtn.setText("📷 Snapshot");
            statusBadge.setText("● LIVE SNAPSHOT");
            frameView.setVisibility(View.VISIBLE);
        }
        restartStreaming();
    }

    private void captureAndSaveShot() {
        Toast.makeText(this, "Mengambil tangkapan layar...", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                Bitmap bmp = latestFrameBitmap;
                if (bmp == null) {
                    Adb adb = TvViewModel.Companion.getActiveAdb();
                    if (adb != null) bmp = adb.captureScreenshot(1);
                }
                if (bmp == null) {
                    uiHandler.post(() -> Toast.makeText(this, "Gagal membaca layar STB", Toast.LENGTH_SHORT).show());
                    return;
                }
                final Bitmap toSave = bmp;
                String timeStamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date());
                String fileName = "STB_MirrorShot_" + timeStamp + ".png";

                OutputStream fos = null;
                Uri savedUri = null;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
                    cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                    cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/AuraTV");
                    savedUri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                    if (savedUri != null) {
                        fos = getContentResolver().openOutputStream(savedUri);
                    }
                } else {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "AuraTV");
                    if (!dir.exists()) dir.mkdirs();
                    File savedFile = new File(dir, fileName);
                    fos = new FileOutputStream(savedFile);
                    savedUri = Uri.fromFile(savedFile);
                }

                if (fos != null) {
                    toSave.compress(Bitmap.CompressFormat.PNG, 100, fos);
                    fos.flush();
                    fos.close();
                    final Uri finalUri = savedUri;
                    uiHandler.post(() -> showScreenshotSuccessDialog(toSave, fileName, finalUri));
                }
            } catch (Exception e) {
                uiHandler.post(() -> Toast.makeText(this, "Gagal simpan: " + e.getMessage(), Toast.LENGTH_SHORT).show());
            }
        }).start();
    }

    private void showScreenshotSuccessDialog(Bitmap bmp, String fileName, final Uri uri) {
        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        builder.setTitle("📸 Tangkapan Layar STB");

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(8), dp(16), dp(8));

        ImageView preview = new ImageView(this);
        preview.setImageBitmap(bmp);
        preview.setAdjustViewBounds(true);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams imgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(150));
        imgLp.bottomMargin = dp(8);
        layout.addView(preview, imgLp);

        TextView info = new TextView(this);
        info.setText("Tersimpan ke Pictures/AuraTV:\n" + fileName);
        info.setTextColor(COLOR_TEXT);
        info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        layout.addView(info);

        builder.setView(layout);
        if (uri != null) {
            builder.setPositiveButton("Buka", (d, w) -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.setDataAndType(uri, "image/*");
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(intent);
                } catch (Exception ignored) {}
            });
        }
        builder.setNegativeButton("Tutup", null);
        builder.show();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        startStreaming();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        stopStreaming();
    }

    @Override
    protected void onDestroy() {
        stopStreaming();
        super.onDestroy();
    }

    private synchronized void restartStreaming() {
        stopStreaming();
        if (surfaceReady || currentMode == 2) {
            startStreaming();
        }
    }

    private synchronized void startStreaming() {
        if (running) return;
        running = true;
        streamThread = new Thread(this::runStreamLoop, "stb-stream");
        streamThread.setDaemon(true);
        streamThread.start();
    }

    private synchronized void stopStreaming() {
        running = false;
        final AdbStream vid = activeVideoStream;
        final AdbStream srv = activeServerStream;
        activeVideoStream = null;
        activeServerStream = null;
        if (vid != null || srv != null) {
            new Thread(() -> {
                if (vid != null) {
                    try { vid.close(); } catch (Exception ignored) {}
                }
                if (srv != null) {
                    try { srv.close(); } catch (Exception ignored) {}
                }
            }, "stb-stream-close").start();
        }
        if (streamThread != null) {
            streamThread.interrupt();
            streamThread = null;
        }
    }

    private void updateStatus(final String text) {
        uiHandler.post(() -> {
            if (statusBadge != null) statusBadge.setText(text);
        });
    }

    private void runStreamLoop() {
        while (running) {
            Adb adb = TvViewModel.Companion.getActiveAdb();
            if (adb == null || !adb.isConnected()) break;

            int mode = currentMode;
            if (mode == 2) {
                runSnapshotLoop(adb);
                continue;
            }

            latestFrameBitmap = null;
            int targetW = (mode == 0) ? 1280 : 854;
            int targetH = (mode == 0) ? 720 : 480;
            int bitRate = (mode == 0) ? 2500000 : 1200000;
            String resLabel = (mode == 0) ? "720p" : "480p";

            // Tier 1: scrcpy-server v3.1 (ultra low-latency, packetized, universal Android 5-15)
            boolean scrcpyOk = runScrcpyLoop(adb, targetW, bitRate, resLabel);
            if (!running || currentMode != mode) continue;
            if (scrcpyOk) {
                // Clean exit while still running -> brief pause then reconnect
                try { Thread.sleep(250); } catch (InterruptedException e) { break; }
                continue;
            }

            // Tier 2: fallback to screenrecord H.264 with low-latency NAL flush
            boolean h264Ok = runH264ScreenrecordLoop(adb, targetW, targetH, bitRate, resLabel);
            if (!running || currentMode != mode) continue;
            if (h264Ok) {
                // screenrecord hit 180s time limit -> restart seamlessly
                continue;
            }

            // Tier 3: last-resort fallback to Snapshot
            if (running && currentMode == mode) {
                currentMode = 2;
                uiHandler.post(() -> {
                    Toast.makeText(this, "Video H.264 tidak didukung STB, beralih ke Snapshot", Toast.LENGTH_SHORT).show();
                    modeBtn.setText("📷 Snapshot");
                    statusBadge.setText("● LIVE SNAPSHOT");
                    frameView.setVisibility(View.VISIBLE);
                });
            }
        }
    }

    private void runSnapshotLoop(Adb adb) {
        uiHandler.post(() -> {
            frameView.setVisibility(View.VISIBLE);
            statusBadge.setText("● LIVE SNAPSHOT");
        });
        while (running && currentMode == 2 && adb.isConnected()) {
            try {
                final Bitmap bmp = adb.captureScreenshot(2);
                if (bmp != null) {
                    latestFrameBitmap = bmp;
                    uiHandler.post(() -> {
                        if (running && currentMode == 2) {
                            frameView.setImageBitmap(bmp);
                        }
                    });
                }
                Thread.sleep(40);
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                try { Thread.sleep(200); } catch (InterruptedException ignored) { break; }
            }
        }
    }

    private boolean ensureScrcpyServerPushed(Adb adb) {
        if (scrcpyPushedThisSession) return true;
        try {
            byte[] serverBytes;
            try (InputStream assetIn = getAssets().open(SCRCPY_ASSET);
                 ByteArrayOutputStream baos = new ByteArrayOutputStream(98304)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = assetIn.read(buf)) >= 0) {
                    if (n > 0) baos.write(buf, 0, n);
                }
                serverBytes = baos.toByteArray();
            }
            if (serverBytes.length == 0) return false;

            String remoteSizeStr = adb.sh("wc -c < " + SCRCPY_REMOTE_PATH + " 2>/dev/null || echo 0").trim();
            long remoteSize = 0;
            try { remoteSize = Long.parseLong(remoteSizeStr.split("\\s+")[0]); } catch (Exception ignored) {}

            if (remoteSize != serverBytes.length) {
                updateStatus("● MENYIAPKAN ENGINE...");
                adb.pushBytes(serverBytes, SCRCPY_REMOTE_PATH);
            }
            scrcpyPushedThisSession = true;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean runScrcpyLoop(Adb adb, int maxSize, int bitRate, String resLabel) {
        if (!surfaceReady || surfaceView.getHolder().getSurface() == null
                || !surfaceView.getHolder().getSurface().isValid()) {
            return false;
        }
        uiHandler.post(() -> frameView.setVisibility(View.GONE));
        updateStatus("● MENGHUBUNGKAN " + resLabel + "...");

        if (!ensureScrcpyServerPushed(adb)) {
            return false;
        }

        String scid = String.format(Locale.US, "%08x", new Random().nextInt(0x7FFFFFFF) + 1);
        String cmd = "CLASSPATH=" + SCRCPY_REMOTE_PATH
                + " app_process / com.genymobile.scrcpy.Server " + SCRCPY_VERSION
                + " scid=" + scid
                + " log_level=error"
                + " tunnel_forward=true"
                + " audio=false"
                + " control=false"
                + " send_device_meta=false"
                + " send_codec_meta=true"
                + " send_frame_meta=true"
                + " send_dummy_byte=true"
                + " video_codec=h264"
                + " max_size=" + maxSize
                + " video_bit_rate=" + bitRate
                + " max_fps=30";

        MediaCodec codec = null;
        AdbStream serverStream = null;
        AdbStream videoStream = null;
        boolean decodedAnyFrame = false;

        try {
            serverStream = adb.openStream("shell:" + cmd);
            activeServerStream = serverStream;

            // Connect to localabstract:scrcpy_<scid> with retry while server boots
            for (int attempt = 0; attempt < 40 && running && currentMode != 2; attempt++) {
                try {
                    AdbStream candidate = adb.openStream("localabstract:scrcpy_" + scid);
                    InputStream candIn = candidate.openInputStream();
                    int dummy = candIn.read();
                    if (dummy >= 0) {
                        videoStream = candidate;
                        activeVideoStream = videoStream;
                        break;
                    }
                    try { candidate.close(); } catch (Exception ignored) {}
                } catch (Exception ignored) {}
                try { Thread.sleep(80); } catch (InterruptedException e) { return false; }
            }

            if (videoStream == null) {
                return false;
            }

            InputStream in = videoStream.openInputStream();

            // Read 12-byte codec meta: [4B codec_id][4B width][4B height]
            byte[] meta = new byte[12];
            readFully(in, meta, 12);
            int videoW = readIntBE(meta, 4);
            int videoH = readIntBE(meta, 8);
            if (videoW <= 0 || videoH <= 0 || videoW > 4096 || videoH > 4096) {
                return false;
            }

            codec = createLowLatencyDecoder(videoW, videoH);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            updateStatus("● LIVE " + resLabel + " · SCRCPY");

            byte[] header = new byte[12];
            byte[] packetBuf = new byte[131072];

            while (running && currentMode != 2 && adb.isConnected()) {
                readFully(in, header, 12);
                long ptsAndFlags = readLongBE(header, 0);
                int packetSize = readIntBE(header, 8);
                if (packetSize <= 0 || packetSize > 8 * 1024 * 1024) {
                    break;
                }
                if (packetSize > packetBuf.length) {
                    packetBuf = new byte[Math.max(packetBuf.length * 2, packetSize)];
                }
                readFully(in, packetBuf, packetSize);

                boolean isConfig = (ptsAndFlags & PACKET_FLAG_CONFIG) != 0;
                boolean isKeyFrame = (ptsAndFlags & PACKET_FLAG_KEY_FRAME) != 0;
                int flags = isConfig
                        ? MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                        : (isKeyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                long ptsUs = isConfig ? 0L : (ptsAndFlags & PACKET_PTS_MASK);

                feedCodec(codec, packetBuf, 0, packetSize, ptsUs, flags);
                drainCodec(codec, info);
                if (!isConfig) {
                    decodedAnyFrame = true;
                }
            }
            return decodedAnyFrame;
        } catch (Exception e) {
            return decodedAnyFrame;
        } finally {
            activeVideoStream = null;
            activeServerStream = null;
            if (videoStream != null) {
                try { videoStream.close(); } catch (Exception ignored) {}
            }
            if (serverStream != null) {
                try { serverStream.close(); } catch (Exception ignored) {}
            }
            if (codec != null) {
                try {
                    codec.stop();
                    codec.release();
                } catch (Exception ignored) {}
            }
        }
    }

    private boolean runH264ScreenrecordLoop(Adb adb, int targetW, int targetH, int bitRate, String resLabel) {
        if (!surfaceReady || surfaceView.getHolder().getSurface() == null
                || !surfaceView.getHolder().getSurface().isValid()) {
            return false;
        }
        uiHandler.post(() -> frameView.setVisibility(View.GONE));
        updateStatus("● LIVE " + resLabel + " · H.264");

        // Align dimensions to 16px for broad STB encoder compatibility
        int alignedW = (targetW / 16) * 16;
        int alignedH = (targetH / 16) * 16;
        String cmd = "screenrecord --output-format=h264 --size " + alignedW + "x" + alignedH
                + " --bit-rate " + bitRate + " --time-limit 180 -";

        MediaCodec codec = null;
        AdbStream stream = null;
        boolean decodedAnyFrame = false;

        try {
            codec = createLowLatencyDecoder(alignedW, alignedH);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] streamBuf = new byte[262144];
            int streamLen = 0;

            stream = adb.openStream("exec:" + cmd);
            activeVideoStream = stream;
            InputStream in = stream.openInputStream();
            byte[] chunk = new byte[16384];

            while (running && currentMode != 2 && adb.isConnected()) {
                int r = in.read(chunk);
                if (r < 0) break;
                if (r == 0) continue;

                if (streamLen + r > streamBuf.length) {
                    streamBuf = Arrays.copyOf(streamBuf, Math.max(streamBuf.length * 2, streamLen + r));
                }
                System.arraycopy(chunk, 0, streamBuf, streamLen, r);
                streamLen += r;

                int offset = 0;
                while (true) {
                    int nalStart = findNalStart(streamBuf, offset, streamLen);
                    if (nalStart < 0) {
                        streamLen = 0;
                        break;
                    }

                    int nextNal = findNalStart(streamBuf, nalStart + 3, streamLen);
                    if (nextNal < 0) {
                        int rem = streamLen - nalStart;
                        if (nalStart > 0) {
                            System.arraycopy(streamBuf, nalStart, streamBuf, 0, rem);
                            streamLen = rem;
                        }
                        // Flush trailing slice NAL immediately if no more bytes are buffered in the pipe
                        // so the latest frame is NEVER stuck waiting for the next screen update.
                        if (in.available() == 0 && streamLen > 4) {
                            int nalType = getNalType(streamBuf, 0, streamLen);
                            if (nalType == 1 || nalType == 5) {
                                int flags = (nalType == 5) ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                                feedCodec(codec, streamBuf, 0, streamLen, System.nanoTime() / 1000L, flags);
                                drainCodec(codec, info);
                                decodedAnyFrame = true;
                                streamLen = 0;
                            }
                        }
                        break;
                    }

                    int frameSize = nextNal - nalStart;
                    int nalType = getNalType(streamBuf, nalStart, nextNal);
                    int flags = (nalType == 7 || nalType == 8)
                            ? MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                            : (nalType == 5 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                    long ptsUs = (nalType == 7 || nalType == 8) ? 0L : (System.nanoTime() / 1000L);
                    feedCodec(codec, streamBuf, nalStart, frameSize, ptsUs, flags);
                    drainCodec(codec, info);
                    if (nalType == 1 || nalType == 5) {
                        decodedAnyFrame = true;
                    }
                    offset = nextNal;
                }
            }
            return decodedAnyFrame;
        } catch (Exception e) {
            return decodedAnyFrame;
        } finally {
            activeVideoStream = null;
            if (stream != null) {
                try { stream.close(); } catch (Exception ignored) {}
            }
            if (codec != null) {
                try {
                    codec.stop();
                    codec.release();
                } catch (Exception ignored) {}
            }
        }
    }

    private MediaCodec createLowLatencyDecoder(int width, int height) throws IOException {
        MediaCodec codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        try {
            codec.configure(format, surfaceView.getHolder().getSurface(), null, 0);
        } catch (Exception e) {
            // Fallback without optional low-latency keys on quirky decoders
            codec.reset();
            MediaFormat plain = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            codec.configure(plain, surfaceView.getHolder().getSurface(), null, 0);
        }
        codec.start();
        return codec;
    }

    private static void readFully(InputStream in, byte[] buf, int length) throws IOException {
        int offset = 0;
        while (offset < length) {
            int n = in.read(buf, offset, length - offset);
            if (n < 0) throw new EOFException("Stream closed");
            offset += n;
        }
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static long readLongBE(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 56)
                | ((b[off + 1] & 0xFFL) << 48)
                | ((b[off + 2] & 0xFFL) << 40)
                | ((b[off + 3] & 0xFFL) << 32)
                | ((b[off + 4] & 0xFFL) << 24)
                | ((b[off + 5] & 0xFFL) << 16)
                | ((b[off + 6] & 0xFFL) << 8)
                | (b[off + 7] & 0xFFL);
    }

    private static int findNalStart(byte[] data, int offset, int length) {
        for (int i = offset; i < length - 3; i++) {
            if (data[i] == 0 && data[i + 1] == 0) {
                if (data[i + 2] == 1) return i;
                if (data[i + 2] == 0 && i < length - 4 && data[i + 3] == 1) return i;
            }
        }
        return -1;
    }

    private static int getNalType(byte[] data, int nalStart, int limit) {
        int idx = nalStart;
        if (idx + 3 < limit && data[idx] == 0 && data[idx + 1] == 0 && data[idx + 2] == 1) {
            return data[idx + 3] & 0x1F;
        }
        if (idx + 4 < limit && data[idx] == 0 && data[idx + 1] == 0 && data[idx + 2] == 0 && data[idx + 3] == 1) {
            return data[idx + 4] & 0x1F;
        }
        return 0;
    }

    private static void feedCodec(MediaCodec codec, byte[] data, int offset, int size, long ptsUs, int flags) {
        int inIndex = codec.dequeueInputBuffer(10000);
        if (inIndex >= 0) {
            ByteBuffer buf = codec.getInputBuffer(inIndex);
            if (buf != null) {
                buf.clear();
                if (size <= buf.capacity()) {
                    buf.put(data, offset, size);
                    codec.queueInputBuffer(inIndex, 0, size, ptsUs, flags);
                } else {
                    codec.queueInputBuffer(inIndex, 0, 0, ptsUs, 0);
                }
            }
        }
    }

    private static void drainCodec(MediaCodec codec, MediaCodec.BufferInfo info) {
        int outIndex;
        while ((outIndex = codec.dequeueOutputBuffer(info, 0)) >= 0) {
            codec.releaseOutputBuffer(outIndex, true);
        }
    }

    private void vibrate(long ms) {
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v != null) v.vibrate(ms);
        } catch (Exception ignored) {}
    }

    private int dp(float dpVal) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dpVal, getResources().getDisplayMetrics());
    }
}
