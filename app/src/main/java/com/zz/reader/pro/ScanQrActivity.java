package com.zz.reader.pro;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.hardware.Camera;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Surface;
import android.view.TextureView;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 扫码连接电脑：打开就是取景框，扫到网关二维码后保存地址并直接打开手机入口。
 *
 * 设计要点：
 *  * 用系统 Camera + 随包 ZXing 本机解码，不依赖任何扫码 App、不联网、不收集内容。
 *  * 取景框下面同时给「从相册选二维码图片」：全盲用户看不见取景框，让别人拍一张
 *    二维码截图，再从这里选图识别，是他实际能独立走通的通道。
 *  * 识别到地址后先校验协议，只接受 http/https，避免把别的内容当地址存下来。
 */
public class ScanQrActivity extends Activity {

    private static final int REQ_PERM = 3001;
    private static final int REQ_ALBUM = 3002;
    /** 两帧间隔至少这么久才解一次，避免整帧解码把预览拖慢 */
    private static final long DECODE_GAP_MS = 260;

    private TextureView preview;
    private TextView tip;
    private Camera camera;
    private int previewW, previewH;
    private long lastTry;
    private boolean decoding;
    private boolean done;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_scan_qr);
        preview = findViewById(R.id.preview);
        tip = findViewById(R.id.tvScanTip);

        findViewById(R.id.btnCancel).setOnClickListener(v -> finish());
        findViewById(R.id.btnFromAlbum).setOnClickListener(v -> pickFromAlbum());

        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(android.graphics.SurfaceTexture s, int w, int h) {
                startIfAllowed();
            }
            @Override public void onSurfaceTextureSizeChanged(android.graphics.SurfaceTexture s, int w, int h) { }
            @Override public boolean onSurfaceTextureDestroyed(android.graphics.SurfaceTexture s) {
                closeCamera();
                return true;
            }
            @Override public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture s) { }
        });
        say("正在扫描。把电脑上「连接手机」窗口里的二维码，对准摄像头。");
    }

    private void say(String t) {
        if (tip != null && t != null) tip.setText(t);
        try {
            getWindow().getDecorView().announceForAccessibility(t);
        } catch (Exception ignored) {
        }
    }

    private void startIfAllowed() {
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_PERM);
            return;
        }
        openCamera();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req == REQ_PERM) {
            if (res != null && res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
                openCamera();
            } else {
                say("没有相机权限，扫不了码。可以改用「从相册选二维码图片」，或在电脑列表里手动填写地址。");
            }
        }
    }

    private void openCamera() {
        closeCamera();
        try {
            camera = Camera.open(0);
        } catch (Exception e) {
            camera = null;
            say("打不开摄像头：" + shortMsg(e) + "。可以改用「从相册选二维码图片」，或手动填写地址。");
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
            setDisplayOrientation(p);
            camera.setPreviewTexture(preview.getSurfaceTexture());
            camera.setPreviewCallback(new Camera.PreviewCallback() {
                @Override public void onPreviewFrame(byte[] data, Camera cam) {
                    tryDecode(data, cam);
                }
            });
            camera.startPreview();
        } catch (Exception e) {
            closeCamera();
            say("相机启动失败：" + shortMsg(e) + "。可以改用「从相册选二维码图片」。");
        }
    }

    /** 取接近 1280×720 的预览尺寸：够解二维码，又不至于整帧解码太慢。 */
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

    private void setDisplayOrientation(Camera.Parameters p) {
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
            int result;
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                result = (info.orientation + deg) % 360;
                result = (360 - result) % 360;
            } else {
                result = (info.orientation - deg + 360) % 360;
            }
            camera.setDisplayOrientation(result);
        } catch (Exception ignored) {
        }
    }

    private void tryDecode(byte[] data, Camera cam) {
        if (done || decoding || camera == null) return;
        long now = System.currentTimeMillis();
        if (now - lastTry < DECODE_GAP_MS) return;
        lastTry = now;
        decoding = true;
        String text = null;
        try {
            Camera.Parameters p = cam.getParameters();
            int w = p.getPreviewSize().width;
            int h = p.getPreviewSize().height;
            PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false);
            text = decodeBitmap(new BinaryBitmap(new HybridBinarizer(src)));
        } catch (Exception ignored) {
        } finally {
            decoding = false;
        }
        if (text != null && !text.trim().isEmpty()) {
            final String t = text.trim();
            ui.post(() -> onScanned(t));
        }
    }

    private String decodeBitmap(BinaryBitmap bmp) {
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        List<BarcodeFormat> fmts = new ArrayList<>();
        fmts.add(BarcodeFormat.QR_CODE);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, fmts);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        try {
            Result r = new MultiFormatReader().decode(bmp, hints);
            return r == null ? null : r.getText();
        } catch (Exception e) {
            return null;
        }
    }

    private void pickFromAlbum() {
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            startActivityForResult(i, REQ_ALBUM);
        } catch (Exception e) {
            say("打不开相册：" + shortMsg(e));
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_ALBUM || res != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        String text = null;
        try {
            Bitmap bmp = MediaStore.Images.Media.getBitmap(getContentResolver(), uri);
            text = decodeImage(bmp);
        } catch (Exception e) {
            say("读取这张图片失败：" + shortMsg(e));
            return;
        }
        if (text == null || text.trim().isEmpty()) {
            say("这张图里没有识别到二维码，换一张更清晰、完整的再试。");
            return;
        }
        onScanned(text.trim());
    }

    private String decodeImage(Bitmap bmp) {
        if (bmp == null) return null;
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        String text = decodeBitmap(new BinaryBitmap(
                new HybridBinarizer(new RGBLuminanceSource(w, h, px))));
        if (text != null) return text;
        // 截图里二维码常常只占一角：缩到长边 1200 再试一次，命中率明显更高
        int max = Math.max(w, h);
        if (max > 1200) {
            float s = 1200f / max;
            Bitmap small = Bitmap.createScaledBitmap(bmp, (int) (w * s), (int) (h * s), true);
            int w2 = small.getWidth(), h2 = small.getHeight();
            int[] px2 = new int[w2 * h2];
            small.getPixels(px2, 0, w2, 0, 0, w2, h2);
            text = decodeBitmap(new BinaryBitmap(
                    new HybridBinarizer(new RGBLuminanceSource(w2, h2, px2))));
        }
        return text;
    }

    private void onScanned(String text) {
        if (done) return;
        String low = text.toLowerCase();
        if (!(low.startsWith("http://") || low.startsWith("https://"))) {
            say("扫到的内容不是电脑地址：" + text);
            done = false;
            return;
        }
        done = true;
        closeCamera();
        String host = PcStore.hostOf(text);
        new PcStore(this).add("", text);
        say("已连接 " + host);
        Toast.makeText(this, "已连接 " + host, Toast.LENGTH_SHORT).show();
        Intent i = new Intent(this, PcWebActivity.class);
        i.putExtra("url", text);
        startActivity(i);
        finish();
    }

    private void closeCamera() {
        if (camera != null) {
            try {
                camera.setPreviewCallback(null);
            } catch (Exception ignored) {
            }
            try {
                camera.stopPreview();
            } catch (Exception ignored) {
            }
            try {
                camera.release();
            } catch (Exception ignored) {
            }
            camera = null;
        }
    }

    private static String shortMsg(Exception e) {
        String m = e.getMessage();
        if (m == null) return e.getClass().getSimpleName();
        return m.length() > 40 ? m.substring(0, 40) : m;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (preview != null && preview.isAvailable() && camera == null) startIfAllowed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        closeCamera();
    }
}
