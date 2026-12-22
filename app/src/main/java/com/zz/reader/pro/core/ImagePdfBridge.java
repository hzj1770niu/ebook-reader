package com.zz.reader.pro.core;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 图片当书看：把一张或多张图片合成一本 PDF，交给 PDF 那条链路，
 * 于是扫描页识别、页图显示、按页缓存、导出这些能力全部复用，不必另写一套。
 * 生成的 PDF 存在应用私有目录（不在缓存里），清缓存不会把书弄丢。
 */
public final class ImagePdfBridge {

    /** 图片扩展名（不含点），与 android 能解出的常见格式一致 */
    private static final String[] EXTS = {
            "jpg", "jpeg", "jpe", "jfif", "png", "webp", "bmp", "gif",
            "tif", "tiff", "heic", "heif", "avif", "ico", "cur"
    };

    private ImagePdfBridge() {
    }

    public static boolean isImage(String name) {
        if (name == null) return false;
        int dot = name.lastIndexOf('.');
        if (dot < 0) return false;
        String ext = name.substring(dot + 1).toLowerCase(java.util.Locale.US);
        for (String e : EXTS) if (e.equals(ext)) return true;
        return false;
    }

    /** 把若干张图片合成一本书用的 PDF；读不出任何一张时抛 IOException */
    public static File toPdf(Context ctx, List<Uri> uris, String title) throws IOException {
        File dir = new File(ctx.getFilesDir(), "imagebooks");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建图片书目录");

        PdfDocument doc = new PdfDocument();
        int pages = 0;
        List<String> failed = new ArrayList<>();
        try {
            for (Uri u : uris) {
                Bitmap bmp = null;
                try {
                    bmp = load(ctx, u, 2400);
                } catch (Throwable e) {
                    bmp = null;
                }
                if (bmp == null || bmp.isRecycled()) {
                    failed.add(String.valueOf(u));
                    continue;
                }
                // A4 竖版（595×842 点），图片按比例居中铺满，四周留白
                final int pw = 595, ph = 842;
                PdfDocument.PageInfo info =
                        new PdfDocument.PageInfo.Builder(pw, ph, pages + 1).create();
                PdfDocument.Page page = doc.startPage(info);
                try {
                    Canvas c = page.getCanvas();
                    c.drawColor(Color.WHITE);
                    float s = Math.min(pw / (float) bmp.getWidth(), ph / (float) bmp.getHeight());
                    float w = bmp.getWidth() * s, h = bmp.getHeight() * s;
                    RectF dst = new RectF((pw - w) / 2f, (ph - h) / 2f,
                            (pw + w) / 2f, (ph + h) / 2f);
                    c.drawBitmap(bmp, null, dst, new Paint(Paint.FILTER_BITMAP_FLAG));
                } finally {
                    doc.finishPage(page);
                    if (!bmp.isRecycled()) bmp.recycle();
                }
                pages++;
            }
            if (pages == 0) throw new IOException("这些图片都读不出来，换一张试试");
            String safe = title == null ? "" : title.replaceAll("[\\\\/:*?\"<>|]", "_");
            if (safe.length() > 40) safe = safe.substring(0, 40);
            File out = new File(dir, "img_" + System.currentTimeMillis()
                    + (safe.isEmpty() ? "" : "_" + safe) + ".pdf");
            try (OutputStream os = new FileOutputStream(out)) {
                doc.writeTo(os);
            }
            return out;
        } finally {
            doc.close();
        }
    }

    /** 单张图片合成一本（打开外部图片时用），保留原名做书名后缀 */
    public static File toPdf(Context ctx, Uri uri, String title) throws IOException {
        List<Uri> one = new ArrayList<>();
        one.add(uri);
        return toPdf(ctx, one, title);
    }

    static Bitmap load(Context ctx, Uri uri, int maxSide) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (java.io.InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            BitmapFactory.decodeStream(in, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        int big = Math.max(bounds.outWidth, bounds.outHeight);
        while (big / sample > maxSide * 2) sample *= 2;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp;
        try (java.io.InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            bmp = BitmapFactory.decodeStream(in, null, opts);
        }
        if (bmp == null) return null;
        // 长边还超过 2400 再精确缩一次，避免 PDF 里塞进几千万像素
        int bw = bmp.getWidth(), bh = bmp.getHeight();
        if (Math.max(bw, bh) > maxSide) {
            float sc = maxSide / (float) Math.max(bw, bh);
            Bitmap small = Bitmap.createScaledBitmap(bmp,
                    Math.max(8, Math.round(bw * sc)), Math.max(8, Math.round(bh * sc)), true);
            if (small != null && small != bmp) {
                bmp.recycle();
                bmp = small;
            }
        }
        return bmp;
    }
}
