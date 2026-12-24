package com.zz.reader.pro;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.hardware.Camera;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.zz.reader.pro.core.LiveGuide;
import com.zz.reader.pro.core.OcrEngine;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 取景识别：相机对准书页，一边播报方向提示，一边把认出来的字念出来。
 *
 * 与「打开图片」那条整页精读完全分开：这里只做检测加识别，不做卷曲展平、
 * 错切校正、版面模型、水印过滤与阅读顺序，所以一帧就能出字。
 * 上一帧没认完不取新帧，永远不积压；提示按电脑端手机网页那套同一组阈值算。
 */
public class LiveOcrActivity extends Activity {

    private static final int REQ_PERM = 3011;
    private static final long FRAME_GAP_MS = 320;
    private static final int MAX_SIDE = 1000;

    private TextureView preview;
    private TextView tvHint;
    private TextView tvText;
    private Camera camera;
    private int previewW, previewH, rotDeg;
    private volatile boolean busy = false;
    private volatile boolean stopped = false;
    private long lastTakeAt = 0;
    private long sumMs = 0;
    private int frames = 0;

    private TextToSpeech tts;
    private boolean ttsReady = false;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<String> seen = new ArrayList<>();
    private final StringBuilder all = new StringBuilder();
    private boolean surfaceListenerSet;
    private boolean shooting;
    private String lastHint = "";
    private long lastHintAt = 0;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        buildUi();
        // 先把识别引擎的模型加载起来，免得第一帧卡在加载上
        new Thread(() -> {
            try {
                OcrEngine.get();
            } catch (Throwable ignore) {
            }
        }).start();
        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                try {
                    tts.setLanguage(Locale.CHINA);
                } catch (Throwable ignore) {
                }
                ttsReady = true;
                speak("请将镜头对准书页，缓慢移动，我会提示方向。");
            }
        });
        ensureCamera();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF000000);

        preview = new TextureView(this);
        root.addView(preview, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        tvHint = new TextView(this);
        tvHint.setTextSize(22);
        tvHint.setTextColor(0xFFFFEB3B);
        tvHint.setPadding(dp(16), dp(10), dp(16), dp(4));
        tvHint.setFocusable(true);
        tvHint.setText("相机启动中");
        root.addView(tvHint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        tvText = new TextView(this);
        tvText.setTextSize(20);
        tvText.setTextColor(0xFFFFFFFF);
        tvText.setPadding(dp(16), dp(4), dp(16), dp(10));
        tvText.setFocusable(true);
        root.addView(tvText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.1f));

        Button shot = new Button(this);
        shot.setText("拍照并识别");
        shot.setAllCaps(false);
        shot.setOnClickListener(v -> takeShot());
        root.addView(shot, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        Button again = new Button(this);
        again.setText("重播方向提示");
        again.setAllCaps(false);
        again.setOnClickListener(v -> {
            if (lastHint != null && !lastHint.isEmpty()) speak(lastHint);
            else speak("未检测到文字，请对准书页");
        });
        Button readAll = new Button(this);
        readAll.setText("朗读识别结果");
        readAll.setAllCaps(false);
        readAll.setOnClickListener(v -> {
            String s = all.toString().trim();
            speak(s.isEmpty() ? "尚未识别到文字" : s);
        });
        Button done = new Button(this);
        done.setText("返回书库");
        done.setAllCaps(false);
        done.setOnClickListener(v -> finish());
        bar.addView(again, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(readAll, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(done, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] p, int[] r) {
        if (req == REQ_PERM) {
            if (r != null && r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) {
                ensureCamera();
            } else {
                speak("无相机权限。请在系统设置中为本应用开启相机权限。");
                tvHint.setText("无相机权限");
            }
        }
    }

    /** 对准后按一下：用相机最高分辨率拍一张，存成图片交给阅读界面，识别与导出全部沿用既有链路 */
    private void takeShot() {
        if (shooting) return;
        if (camera == null) {
            speak("相机未就绪");
            return;
        }
        shooting = true;
        try {
            camera.takePicture(null, null, (byte[] data, Camera cam) -> {
                java.io.File jpg = new java.io.File(getCacheDir(), "live_" + System.currentTimeMillis() + ".jpg");
                boolean ok = false;
                java.io.FileOutputStream os = null;
                try {
                    os = new java.io.FileOutputStream(jpg);
                    os.write(data);
                    ok = true;
                } catch (Throwable ignore) {
                } finally {
                    if (os != null) try { os.close(); } catch (Throwable ignore) {
                    }
                }
                final boolean written = ok;
                ui.post(() -> {
                    shooting = false;
                    if (!written) {
                        speak("拍照失败：未能写入文件");
                        return;
                    }
                    speak("已拍照，正在识别");
                    stopped = true;
                    closeCamera();
                    android.content.Intent it = new android.content.Intent(this, ReaderActivity.class);
                    it.putExtra("path", jpg.getAbsolutePath());
                    startActivity(it);
                    finish();
                });
            });
        } catch (Throwable e) {
            shooting = false;
            speak("拍照失败：" + shortMsg(e));
        }
    }

    private void openCamera() {
        try {
            camera = Camera.open(0);
        } catch (Exception e) {
            camera = null;
            if (tvHint != null) tvHint.setText("无法打开摄像头");
            speak("无法打开摄像头：" + shortMsg(e));
            return;
        }
        try {
            Camera.Parameters p = camera.getParameters();
            p.setPreviewFormat(ImageFormat.NV21);
            Camera.Size best = pickSize(p.getSupportedPreviewSizes());
            if (best != null) {
                p.setPreviewSize(best.width, best.height);
                previewW = best.width;
                previewH = best.height;
            }
            List<String> modes = p.getSupportedFocusModes();
            if (modes != null && modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            }
            camera.setParameters(p);
            rotDeg = displayRotation(p);
            setPreviewRotation(rotDeg);
            camera.setPreviewTexture(preview.getSurfaceTexture());
            camera.setPreviewCallback((data, cam) -> onFrame(data, cam));
            camera.startPreview();
            if (tvHint != null) tvHint.setText("取景识别中");
        } catch (Exception e) {
            closeCamera();
            if (tvHint != null) tvHint.setText("相机启动失败");
            speak("相机启动失败：" + shortMsg(e));
        }
    }

    /** 帧数据永远是相机传感器方向，识别前要按预览同样的角度转过来，否则文字是躺着的 */
    private int displayRotation(Camera.Parameters p) {
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(0, info);
            int rot = getWindowManager().getDefaultDisplay().getRotation();
            int deg = 0;
            switch (rot) {
                case Surface.ROTATION_90: deg = 90; break;
                case Surface.ROTATION_180: deg = 180; break;
                case Surface.ROTATION_270: deg = 270; break;
                default: deg = 0; break;
            }
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                int r = (info.orientation + deg) % 360;
                return (360 - r) % 360;
            }
            return (info.orientation - deg + 360) % 360;
        } catch (Throwable t) {
            return 90;
        }
    }

    private void setPreviewRotation(int deg) {
        try {
            camera.setDisplayOrientation(deg);
        } catch (Throwable ignore) {
        }
    }

    private Camera.Size pickSize(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) return null;
        Camera.Size best = sizes.get(0);
        long bestDiff = Long.MAX_VALUE;
        for (Camera.Size s : sizes) {
            long diff = Math.abs((long) s.width * s.height - 1280L * 720L);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    private void onFrame(byte[] data, Camera cam) {
        if (stopped || busy) return;
        long now = System.currentTimeMillis();
        if (now - lastTakeAt < FRAME_GAP_MS) return;
        lastTakeAt = now;
        busy = true;
        final byte[] y = data;
        final int w = cam.getParameters().getPreviewSize().width;
        final int h = cam.getParameters().getPreviewSize().height;
        final int rot = rotDeg;
        new Thread(() -> {
            Bitmap bmp = null;
            try {
                bmp = grayBitmap(y, w, h, rot);
                if (bmp != null && maxSide(bmp) > MAX_SIDE) {
                    float k = MAX_SIDE / (float) maxSide(bmp);
                    Bitmap small = Bitmap.createScaledBitmap(bmp,
                            Math.max(1, Math.round(bmp.getWidth() * k)),
                            Math.max(1, Math.round(bmp.getHeight() * k)), true);
                    if (small != bmp) {
                        bmp.recycle();
                        bmp = small;
                    }
                }
                OcrEngine eng = OcrEngine.get();
                if (eng == null) throw new IllegalException("识别引擎未启动");
                final List<OcrEngine.FrameLine> lines = eng.frameLines(bmp);
                final LiveGuide.Hint hint = LiveGuide.guide(lines, bmp.getWidth(), bmp.getHeight());
                final List<String> added = LiveGuide.newLines(seen, lines, 40);
                final int bw = bmp.getWidth(), bh = bmp.getHeight();
                final float ratio = LiveGuide.medianLineRatio(lines, bh);
                ui.post(() -> applyFrame(hint, added, bw, bh, ratio));
            } catch (Throwable e) {
                final String msg = shortMsg(e);
                ui.post(() -> {
                    tvHint.setText("本帧识别失败：" + msg);
                    busy = false;
                });
            } finally {
                if (bmp != null && !bmp.isRecycled()) bmp.recycle();
                busy = false;
            }
        }).start();
    }

    private void applyFrame(LiveGuide.Hint hint, List<String> added, int bw, int bh, float ratio) {
        if (stopped || isFinishing()) return;
        frames++;
        tvHint.setText(hint.text);
        if (!added.isEmpty()) {
            String add = LiveGuide.join(added);
            if (all.length() > 0) all.append('\n');
            all.append(add);
            tvText.setText(all.toString());
        }
        long now = System.currentTimeMillis();
        boolean newHint = !hint.text.equals(lastHint);
        boolean canSay = now - lastHintAt > 1100;
        // 提示与新增文字合成一句播报，避免后一次播报把前一次冲掉
        String say = "";
        if (newHint && canSay) say = hint.text;
        if (!added.isEmpty()) {
            String t = LiveGuide.join(added);
            if (say.isEmpty()) say = t;
            else if (hint.aligned) say = t;
            else say = say + "。" + t;
            lastHint = hint.text;
            lastHintAt = now;
        } else if (newHint && canSay) {
            lastHint = hint.text;
            lastHintAt = now;
        }
        if (!say.isEmpty()) speak(say);
        if (newHint && hint.aligned && added.isEmpty() && canSay) {
            // 已对准但没有新行：说明这一屏的字都念过了
            speak("本屏文字已读完，请下移");
        }
    }

    /** NV21 的 Y 平面就是灰度图，直接摊成 ARGB，再按预览角度转正 */
    private Bitmap grayBitmap(byte[] nv21, int w, int h, int rot) {
        if (nv21 == null || w <= 0 || h <= 0) return null;
        if (nv21.length < w * h) return null;
        int[] argb = new int[w * h];
        for (int i = 0; i < w * h; i++) {
            int v = nv21[i] & 0xff;
            argb[i] = 0xff000000 | (v << 16) | (v << 8) | v;
        }
        Bitmap raw = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        raw.setPixels(argb, 0, w, 0, 0, w, h);
        if (rot % 360 == 0) return raw;
        try {
            Matrix m = new Matrix();
            m.postRotate(rot);
            Bitmap r = Bitmap.createBitmap(raw, 0, 0, w, h, m, true);
            if (r != raw) raw.recycle();
            return r;
        } catch (Throwable t) {
            return raw;
        }
    }

    private static int maxSide(Bitmap b) {
        return b == null ? 0 : Math.max(b.getWidth(), b.getHeight());
    }

    private void speak(String s) {
        if (s == null || s.isEmpty()) return;
        if (!ttsReady || tts == null) return;
        try {
            if (s.length() > 400) s = s.substring(0, 400);
            tts.speak(s, TextToSpeech.QUEUE_FLUSH, null, "live");
        } catch (Throwable ignore) {
        }
    }

    private static String shortMsg(Throwable e) {
        String m = e.getMessage();
        if (m == null || m.isEmpty()) m = e.getClass().getSimpleName();
        return m.length() > 60 ? m.substring(0, 60) : m;
    }

    @Override
    protected void onResume() {
        super.onResume();
        stopped = false;
        ensureCamera();
    }

    /**
     * 相机只在这里开一次。预览还没就绪时先挂监听并轮询兜底：
     * TextureView 的 onSurfaceTextureAvailable 在某些机型上不会补调，只靠监听会一直开不起来。
     */
    private void ensureCamera() {
        if (stopped || camera != null || preview == null) return;
        if (!hasCamPerm()) {
            if (Build.VERSION.SDK_INT >= 23) {
                requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_PERM);
            }
            return;
        }
        if (preview.isAvailable()) {
            openCamera();
            return;
        }
        if (!surfaceListenerSet) {
            surfaceListenerSet = true;
            preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override public void onSurfaceTextureAvailable(android.graphics.SurfaceTexture st, int w, int h) {
                    ensureCamera();
                }
                @Override public void onSurfaceTextureSizeChanged(android.graphics.SurfaceTexture st, int w, int h) {
                }
                @Override public boolean onSurfaceTextureDestroyed(android.graphics.SurfaceTexture st) {
                    return true;
                }
                @Override public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture st) {
                }
            });
        }
        preview.postDelayed(new Runnable() {
            @Override public void run() {
                if (stopped || camera != null || preview == null) return;
                if (preview.isAvailable()) openCamera();
                else preview.postDelayed(this, 100);
            }
        }, 100);
    }

    private boolean hasCamPerm() {
        return Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    protected void onPause() {
        stopped = true;
        closeCamera();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopped = true;
        closeCamera();
        if (tts != null) {
            try {
                tts.stop();
                tts.shutdown();
            } catch (Throwable ignore) {
            }
            tts = null;
        }
        super.onDestroy();
    }

    private void closeCamera() {
        if (camera != null) {
            try {
                camera.setPreviewCallback(null);
            } catch (Throwable ignore) {
            }
            try {
                camera.stopPreview();
            } catch (Throwable ignore) {
            }
            try {
                camera.release();
            } catch (Throwable ignore) {
            }
            camera = null;
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** 引擎不可用时用它抛个能念出来的错 */
    private static class IllegalException extends Exception {
        IllegalException(String m) {
            super(m);
        }
    }
}
