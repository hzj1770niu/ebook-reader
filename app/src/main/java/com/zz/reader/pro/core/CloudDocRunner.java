package com.zz.reader.pro.core;

import android.content.Context;
import android.util.Log;

import com.tom_roush.pdfbox.pdmodel.PDDocument;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 整本 PDF 走百度文档解析（Unlimited-OCR）。
 * 按 300 页 / 20M 切块，逐块提交、轮询、下载结果，按原页号写进 ocr 缓存。
 * 关键：每块一提交就把 task_id 写进 ocrDir/cloud_task.json，退出 App 再进来能接着查，
 * 已经提交过的块绝不重复提交（重复提交会再扣一遍页数额度）。
 */
public class CloudDocRunner {

    public interface Cb {
        void msg(String s);
        void done(int pages, int files);
        void fail(String s);
    }

    private static final int MAX_PAGES = 300;
    private static final long MAX_BYTES = 20L * 1024 * 1024;
    private static final long POLL_GAP_MS = 6000L;
    private static final int POLL_MAX = 240;   // 单块最多等 24 分钟

    private static volatile boolean running;

    public static boolean isRunning() {
        return running;
    }

    /** 已经落盘的页数：云端结果按 p数字.txt 写进识别缓存，数这个最准 */
    public static int pagesDone(File ocrDir, int pageCount) {
        if (ocrDir == null || !ocrDir.isDirectory()) return 0;
        int n = 0;
        for (int i = 1; i <= pageCount; i++) {
            File f = new File(ocrDir, "p" + i + ".txt");
            if (f.isFile() && f.length() > 0) n++;
        }
        return n;
    }

    /** 台账里还有没跑完的块（含上次中断后未继续的） */
    public static boolean ledgerPending(File ocrDir) {
        if (ocrDir == null) return false;
        File f = new File(ocrDir, "cloud_task.json");
        if (!f.isFile()) return false;
        Ledger l = Ledger.load(f);
        if (l.chunks.isEmpty()) return false;
        for (Chunk c : l.chunks) {
            if (!"done".equals(c.state)) return true;
        }
        return false;
    }

    /** 台账是否已经全部完成 */
    public static boolean ledgerAllDone(File ocrDir) {
        if (ocrDir == null) return false;
        File f = new File(ocrDir, "cloud_task.json");
        if (!f.isFile()) return false;
        Ledger l = Ledger.load(f);
        if (l.chunks.isEmpty()) return false;
        for (Chunk c : l.chunks) {
            if (!"done".equals(c.state)) return false;
        }
        return true;
    }

    public static void run(final Context ctx, final File pdf, final File ocrDir, final int pageCount,
                           final String ak, final String sk, final Cb cb) {
        if (running) {
            cb.msg("云端解析已经在跑了，等这一遍结束");
            return;
        }
        running = true;
        new Thread(() -> {
            int pages = 0, files = 0;
            try {
                int[] r = work(ctx, pdf, ocrDir, pageCount, ak, sk, cb);
                pages = r[0];
                files = r[1];
                cb.done(pages, files);
            } catch (Throwable e) {
                cb.fail(say(e));
            } finally {
                running = false;
            }
        }, "cloud-doc").start();
    }

    // ---------------- 主流程 ----------------

    private static int[] work(Context ctx, File pdf, File ocrDir, int pageCount,
                              String ak, String sk, Cb cb) throws Exception {
        if (!ocrDir.exists()) ocrDir.mkdirs();
        File work = new File(ocrDir, "cloud");
        if (!work.exists()) work.mkdirs();

        Ledger lg = Ledger.load(new File(ocrDir, "cloud_task.json"));
        if (!pdf.getAbsolutePath().equals(lg.pdf) || lg.pageCount != pageCount) {
            lg.reset(pdf.getAbsolutePath(), pageCount);
        }

        long avg = Math.max(1, pdf.length() / Math.max(1, pageCount));
        int chunkPages = (int) Math.min(MAX_PAGES, Math.max(1, MAX_BYTES / avg));
        int totalChunks = (int) Math.ceil(pageCount / (double) chunkPages);
        if (lg.chunks.isEmpty()) {
            for (int i = 0; i < totalChunks; i++) {
                Chunk c = new Chunk();
                c.from = i * chunkPages;
                c.to = Math.min(pageCount - 1, c.from + chunkPages - 1);
                lg.chunks.add(c);
            }
            lg.save(new File(ocrDir, "cloud_task.json"));
        }

        String tok = CloudDoc.token(ak, sk);
        int pagesDone = 0, chunksDone = 0;
        for (int k = 0; k < lg.chunks.size(); k++) {
            Chunk c = lg.chunks.get(k);
            cb.msg("第 " + (k + 1) + "/" + lg.chunks.size() + " 块（第 "
                    + (c.from + 1) + "～" + (c.to + 1) + " 页）");
            if ("done".equals(c.state)) {
                chunksDone++;
                pagesDone += c.to - c.from + 1;
                continue;
            }
            if ("failed".equals(c.state)) {
                // 上次失败（百度那边没解析成，失败不收费）：清掉旧任务重提，不能卡死在 failed
                c.taskId = "";
                c.state = "new";
                lg.save(new File(ocrDir, "cloud_task.json"));
            }
            if (c.taskId == null || c.taskId.isEmpty()) {
                File chunkFile = new File(work, "chunk_" + k + ".pdf");
                split(ctx, pdf, c.from, c.to, chunkFile);
                // 平均页大小估不准，切完看实际体积：超 20M 就把这块对半再切，后一半插回队列
                while (chunkFile.length() > MAX_BYTES && c.to > c.from) {
                    int mid = (c.from + c.to) / 2;
                    Chunk tail = new Chunk();
                    tail.from = mid + 1;
                    tail.to = c.to;
                    c.to = mid;
                    lg.chunks.add(k + 1, tail);
                    lg.save(new File(ocrDir, "cloud_task.json"));
                    split(ctx, pdf, c.from, c.to, chunkFile);
                    cb.msg("第 " + (k + 1) + " 块过大，已对半切分为 " + (c.to - c.from + 1) + " 页");
                }
                cb.msg("第 " + (k + 1) + " 块已切分完成（" + kb(chunkFile.length()) + "），正在提交");
                try {
                    c.taskId = CloudDoc.submit(chunkFile, ak, sk, tok);
                } finally {
                    chunkFile.delete();
                }
                c.state = "running";
                lg.save(new File(ocrDir, "cloud_task.json"));   // 先记账，再等结果
                cb.msg("第 " + (k + 1) + " 块已提交，等待云端解析");
            }

            CloudDoc.TaskStatus st = waitTask(tok, c.taskId, ak, sk, pdf, c, lg, ocrDir, cb);
            if (!"success".equals(st.status)) {
                c.state = "failed";
                lg.save(new File(ocrDir, "cloud_task.json"));
                throw new Exception("第 " + (k + 1) + " 块解析失败：" + (st.message.isEmpty() ? st.status : st.message));
            }
            String json = CloudDoc.download(st.resultUrl);
            Map<Integer, String> map = CloudDoc.toPages(json);
            File ledgerFile = new File(ocrDir, "cloud_task.json");
            for (Map.Entry<Integer, String> e : map.entrySet()) {
                int local = e.getKey() + c.from + 1;
                if (local < 1 || local > pageCount) continue;
                CacheIO.write(new File(ocrDir, "p" + local + ".txt"), e.getValue());
                pagesDone++;
            }
            c.state = "done";
            c.pages = map.size();
            lg.save(ledgerFile);
            chunksDone++;
            cb.msg("第 " + (k + 1) + " 块解析完成，已保存 " + map.size() + " 页");
        }
        return new int[]{pagesDone, chunksDone};
    }

    /** 轮询到 success 为止；网络抖动不算失败，继续等 */
    private static CloudDoc.TaskStatus waitTask(String tok, String taskId, String ak, String sk,
                                                File pdf, Chunk c, Ledger lg, File ocrDir, Cb cb) throws Exception {
        File ledgerFile = new File(ocrDir, "cloud_task.json");
        for (int i = 0; i < POLL_MAX; i++) {
            CloudDoc.TaskStatus st = CloudDoc.query(taskId, tok);
            if ("success".equals(st.status)) return st;
            if ("failed".equals(st.status)) return st;
            if ("error".equals(st.status)) {
                // Key 过期之类：换一次 token 再试，其他错误直接返回
                if (st.message != null && st.message.contains("Key")) {
                    tok = CloudDoc.token(ak, sk);
                } else {
                    return st;
                }
            }
            if (i > 0 && i % 10 == 0) cb.msg("还在解析，已等 " + (i * POLL_GAP_MS / 1000) + " 秒");
            Thread.sleep(POLL_GAP_MS);
        }
        CloudDoc.TaskStatus st = new CloudDoc.TaskStatus();
        st.status = "failed";
        st.message = "等太久没结果，下次进来会接着查";
        return st;
    }

    /** 用 PDFBox 把 [from,to] 页切出来，另存一个小 PDF */
    private static void split(Context ctx, File pdf, int from, int to, File out) throws Exception {
        PDDocument src = PDDocument.load(pdf);
        PDDocument dst = new PDDocument();
        try {
            for (int i = from; i <= to && i < src.getNumberOfPages(); i++) {
                dst.importPage(src.getPage(i));
            }
            dst.save(out);
        } finally {
            try { dst.close(); } catch (Exception ignore) {}
            try { src.close(); } catch (Exception ignore) {}
        }
        if (!out.isFile() || out.length() == 0) throw new Exception("切出来的块是空的");
    }

    // ---------------- 任务台账 ----------------

    static class Chunk {
        int from, to;
        String taskId = "";
        String state = "new";   // new / running / done / failed
        int pages;
    }

    static class Ledger {
        String pdf = "";
        int pageCount;
        List<Chunk> chunks = new ArrayList<>();

        void reset(String p, int n) {
            pdf = p;
            pageCount = n;
            chunks.clear();
        }

        static Ledger load(File f) {
            Ledger l = new Ledger();
            if (!f.isFile()) return l;
            try {
                JSONObject o = new JSONObject(CacheIO.read(f));
                l.pdf = o.optString("pdf", "");
                l.pageCount = o.optInt("pageCount", 0);
                JSONArray a = o.optJSONArray("chunks");
                if (a != null) {
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject c = a.getJSONObject(i);
                        Chunk k = new Chunk();
                        k.from = c.optInt("from");
                        k.to = c.optInt("to");
                        k.taskId = c.optString("taskId", "");
                        k.state = c.optString("state", "new");
                        k.pages = c.optInt("pages");
                        l.chunks.add(k);
                    }
                }
            } catch (Throwable e) {
                Log.w("clouddoc", "台账读不出来，当新的跑：" + e.getMessage());
            }
            return l;
        }

        void save(File f) {
            try {
                JSONObject o = new JSONObject();
                o.put("pdf", pdf);
                o.put("pageCount", pageCount);
                JSONArray a = new JSONArray();
                for (Chunk c : chunks) {
                    JSONObject j = new JSONObject();
                    j.put("from", c.from);
                    j.put("to", c.to);
                    j.put("taskId", c.taskId == null ? "" : c.taskId);
                    j.put("state", c.state);
                    j.put("pages", c.pages);
                    a.put(j);
                }
                o.put("chunks", a);
                CacheIO.write(f, o.toString());
            } catch (Throwable e) {
                Log.w("clouddoc", "台账写不进去：" + e.getMessage());
            }
        }
    }

    private static String kb(long b) {
        return (b / 1024) + "K";
    }

    private static String say(Throwable e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }
}
