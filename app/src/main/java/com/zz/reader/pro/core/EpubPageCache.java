package com.zz.reader.pro.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

/**
 * 导出用的单页结果缓存：把一页识别出来的行、区块、插图框，连同裁好的插图，
 * 一起存在书目录下。同一本书再导出时直接读取，不再渲染、不再识别。
 *
 * 缓存带版本、模型指纹、渲染宽度三把钥匙，任何一把对不上就整页作废，
 * 保证用到的永远是跟第一次算出来一模一样的那份数据。
 */
public class EpubPageCache {

    private static final String VERSION = "1";

    public static class Page {
        public PageStruct ps;
        public final List<PageStruct.Rect> pics = new ArrayList<>();
        public final List<byte[]> jpgs = new ArrayList<>();
    }

    private final File dir;
    private final String tag;
    private final int renderW;

    public EpubPageCache(File root, String modelTag, int renderWidth) {
        this.dir = new File(root, "epub");
        this.tag = modelTag == null ? "" : modelTag;
        this.renderW = renderWidth;
    }

    private File txt(int pageNo) {
        return new File(dir, String.format(java.util.Locale.US, "p%03d.txt", pageNo));
    }

    private File img(int pageNo, int k) {
        return new File(dir, String.format(java.util.Locale.US, "p%03d_%d.jpg", pageNo, k));
    }

    /** 读一页缓存；没有、对不上、缺图，一律返回 null，由上层退回完整流程 */
    public Page load(int pageNo) {
        File f = txt(pageNo);
        if (!f.isFile() || f.length() < 8) return null;
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String[] h = r.readLine().split("\t", -1);
            if (h.length < 8) return null;
            if (!VERSION.equals(h[0]) || !tag.equals(h[1]) || renderW != parseInt(h[2], -1)) return null;
            Page p = new Page();
            p.ps = new PageStruct();
            p.ps.width = parseInt(h[3], 0);
            p.ps.height = parseInt(h[4], 0);
            int nb = parseInt(h[5], -1), np = parseInt(h[6], -1), nl = parseInt(h[7], -1);
            if (nb < 0 || np < 0 || nl < 0) return null;
            String line;
            while ((line = r.readLine()) != null) {
                String[] a = line.split("\t", -1);
                if (a.length < 5) continue;
                if ("B".equals(a[0])) {
                    p.ps.blocks.add(new PageStruct.Rect(f(a[1]), f(a[2]), f(a[3]), f(a[4])));
                } else if ("P".equals(a[0]) && a.length >= 6) {
                    p.pics.add(new PageStruct.Rect(f(a[1]), f(a[2]), f(a[3]), f(a[4])));
                    int len = parseInt(a[5], 0);
                    byte[] b = readFile(img(pageNo, p.pics.size() - 1));
                    if (b == null || b.length != len || len <= 0) return null;
                    p.jpgs.add(b);
                } else if ("L".equals(a[0]) && a.length >= 7) {
                    PageStruct.Line ln = new PageStruct.Line();
                    ln.x0 = f(a[1]);
                    ln.y0 = f(a[2]);
                    ln.x1 = f(a[3]);
                    ln.y1 = f(a[4]);
                    ln.block = parseInt(a[5], 0);
                    ln.text = a[6];
                    p.ps.lines.add(ln);
                }
            }
            if (p.ps.blocks.size() != nb || p.pics.size() != np || p.ps.lines.size() != nl) return null;
            return p;
        } catch (Throwable e) {
            return null;
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignore) {}
        }
    }

    /** 存一页：先写图和正文，最后改名为正式文件，写到一半断电也不会留下半份缓存 */
    public void save(int pageNo, PageStruct ps, List<PageStruct.Rect> pics, List<byte[]> jpgs) {
        if (ps == null) return;
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            for (int k = 0; k < jpgs.size(); k++) {
                File out = img(pageNo, k);
                File tmp = new File(out.getAbsolutePath() + ".tmp");
                FileOutputStream fo = new FileOutputStream(tmp);
                fo.write(jpgs.get(k));
                fo.flush();
                fo.close();
                if (out.exists()) out.delete();
                if (!tmp.renameTo(out)) tmp.delete();
            }
            StringBuilder sb = new StringBuilder();
            sb.append(VERSION).append('\t').append(tag).append('\t').append(renderW)
              .append('\t').append(ps.width).append('\t').append(ps.height)
              .append('\t').append(ps.blocks.size())
              .append('\t').append(pics.size())
              .append('\t').append(ps.lines.size()).append('\n');
            for (PageStruct.Rect b : ps.blocks) {
                sb.append("B\t").append(b.x0).append('\t').append(b.y0).append('\t')
                  .append(b.x1).append('\t').append(b.y1).append('\n');
            }
            for (int k = 0; k < pics.size(); k++) {
                PageStruct.Rect b = pics.get(k);
                sb.append("P\t").append(b.x0).append('\t').append(b.y0).append('\t')
                  .append(b.x1).append('\t').append(b.y1).append('\t')
                  .append(jpgs.get(k).length).append('\n');
            }
            for (PageStruct.Line ln : ps.lines) {
                sb.append("L\t").append(ln.x0).append('\t').append(ln.y0).append('\t')
                  .append(ln.x1).append('\t').append(ln.y1).append('\t')
                  .append(ln.block).append('\t')
                  .append(ln.text == null ? "" : ln.text.replace('\t', ' ').replace('\n', ' '))
                  .append('\n');
            }
            File out = txt(pageNo);
            File tmp = new File(out.getAbsolutePath() + ".tmp");
            FileOutputStream fo = new FileOutputStream(tmp);
            fo.write(sb.toString().getBytes("UTF-8"));
            fo.flush();
            fo.close();
            if (out.exists()) out.delete();
            if (!tmp.renameTo(out)) tmp.delete();
        } catch (Throwable ignore) {
        }
    }

    private static float f(String s) {
        try { return Float.parseFloat(s); } catch (Throwable e) { return 0f; }
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Throwable e) { return def; }
    }

    private static byte[] readFile(File f) {
        if (f == null || !f.isFile()) return null;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            return off == b.length ? b : null;
        } catch (Throwable e) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignore) {}
        }
    }
}
