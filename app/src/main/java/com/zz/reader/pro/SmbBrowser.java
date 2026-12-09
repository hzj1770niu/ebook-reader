package com.zz.reader.pro;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;

import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * SMB 访问层，基于 smbj（SMB2 / SMB3）。
 * 相比旧的 jcifs-ng，这套实现支持 SMB3 加密会话、强制签名、微软账户 NTLMv2，
 * 与资源管理器、CX 文件管理器、iOS 文件 App 的行为保持一致。
 */
public class SmbBrowser {

    public static class Item {
        public String name;
        public String url;
        public boolean dir;
    }

    /** 从用户填的地址里取主机部分：192.168.1.10/共享 => 192.168.1.10 */
    public static String hostOf(String host) {
        String h = host == null ? "" : host.trim();
        if (h.startsWith("smb://")) h = h.substring(6);
        while (h.endsWith("/")) h = h.substring(0, h.length() - 1);
        int slash = h.indexOf('/');
        return slash >= 0 ? h.substring(0, slash) : h;
    }

    /** 地址里是否只写了主机、没有共享名 */
    public static boolean isRoot(String url) {
        String h = url == null ? "" : url.trim();
        if (h.startsWith("smb://")) h = h.substring(6);
        while (h.endsWith("/")) h = h.substring(0, h.length() - 1);
        return h.indexOf('/') < 0;
    }

    /** 把用户填的地址规范成 smb://host/share/path/ 形式 */
    public static String norm(String host) {
        String h = host == null ? "" : host.trim();
        if (h.isEmpty()) return "";
        if (!h.startsWith("smb://")) h = "smb://" + h;
        while (h.endsWith("/")) h = h.substring(0, h.length() - 1);
        return h + "/";
    }

    /** 拆成 主机 / 共享名 / 共享内路径 三段，路径不带首尾斜杠 */
    private static String[] split(String url) {
        String h = url == null ? "" : url.trim();
        if (h.startsWith("smb://")) h = h.substring(6);
        while (h.endsWith("/")) h = h.substring(0, h.length() - 1);
        String[] seg = h.split("/");
        String host = seg.length > 0 ? seg[0] : "";
        String share = seg.length > 1 ? seg[1] : "";
        StringBuilder path = new StringBuilder();
        for (int i = 2; i < seg.length; i++) {
            if (seg[i].isEmpty()) continue;
            if (path.length() > 0) path.append('/');
            path.append(seg[i]);
        }
        return new String[]{host, share, path.toString()};
    }

    private static SmbConfig config() {
        return SmbConfig.builder()
                .withTimeout(10, TimeUnit.SECONDS)
                .withSoTimeout(15, TimeUnit.SECONDS)
                .withDfsEnabled(true)
                .build();
    }

    /** 一次登录的候选：微软账户形式优先，再按原样，最后匿名 */
    private static List<AuthenticationContext> candidates(RemoteStore.Server s) {
        List<AuthenticationContext> list = new ArrayList<>();
        String user = s.user == null ? "" : s.user.trim();
        String pass = s.pass == null ? "" : s.pass;
        if (user.isEmpty()) {
            list.add(AuthenticationContext.guest());
            list.add(AuthenticationContext.anonymous());
            return list;
        }
        if (user.indexOf('\\') > 0) {
            // 已写成 域\用户
            String domain = user.substring(0, user.indexOf('\\'));
            String name = user.substring(user.indexOf('\\') + 1);
            list.add(new AuthenticationContext(name, pass.toCharArray(), domain));
        } else if (user.indexOf('@') > 0) {
            // 微软账户：Windows 认的是 MicrosoftAccount\邮箱
            list.add(new AuthenticationContext(user, pass.toCharArray(), "MicrosoftAccount"));
        } else {
            list.add(new AuthenticationContext(user, pass.toCharArray(), null));
        }
        if (list.get(0).getDomain() != null) {
            // 再兜一次不带域的形式，兼容 NAS 与本地账户
            String name = list.get(0).getUsername();
            list.add(new AuthenticationContext(name, pass.toCharArray(), null));
        }
        if (pass.isEmpty()) list.add(AuthenticationContext.anonymous());
        return list;
    }

    /** 打开连接与共享，成功返回持有的会话对象 */
    private static Holder open(RemoteStore.Server s) throws Exception {
        String[] parts = split(norm(s.host));
        String host = parts[0];
        String shareName = parts[1];
        if (host.isEmpty()) throw new Exception("地址为空，请填写服务器地址");
        if (shareName.isEmpty()) {
            throw new Exception("请把地址写成 服务器地址/共享名 的形式，例如 "
                    + host + "/共享名 。SMB 协议必须先取到共享名才能列目录。");
        }

        SMBClient client = new SMBClient(config());
        Connection conn = null;
        Exception last = null;
        try {
            conn = client.connect(host, 445);
        } catch (Exception e) {
            client.close();
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new Exception("连不上 " + host + " 的 445 端口：" + msg
                    + "。请确认手机与电脑在同一网络、电脑已开启文件共享、防火墙放行 445。");
        }

        for (AuthenticationContext ac : candidates(s)) {
            Session session = null;
            try {
                session = conn.authenticate(ac);
                DiskShare share = (DiskShare) session.connectShare(shareName);
                return new Holder(client, conn, session, share);
            } catch (Exception e) {
                last = e;
                if (session != null) {
                    try { session.close(); } catch (Exception ignore) {}
                }
            }
        }

        try { conn.close(); } catch (Exception ignore) {}
        client.close();
        String detail = last == null ? "" : (last.getMessage() == null ? last.getClass().getSimpleName() : last.getMessage());
        throw new Exception("登录或打开共享失败：" + detail
                + "。请确认用户名密码、共享名拼写，以及账号对该共享有权限。");
    }

    private static class Holder {
        final SMBClient client;
        final Connection conn;
        final Session session;
        final DiskShare share;

        Holder(SMBClient c, Connection co, Session se, DiskShare sh) {
            client = c;
            conn = co;
            session = se;
            share = sh;
        }

        void close() {
            try { share.close(); } catch (Exception ignore) {}
            try { session.close(); } catch (Exception ignore) {}
            try { conn.close(); } catch (Exception ignore) {}
            try { client.close(); } catch (Exception ignore) {}
        }
    }

    public static List<Item> list(final RemoteStore.Server s, final String url) throws Exception {
        // 网络调用统一加硬超时，协议栈自己的超时不一定生效
        java.util.concurrent.ExecutorService ex =
                java.util.concurrent.Executors.newSingleThreadExecutor();
        java.util.concurrent.Future<List<Item>> f = ex.submit(() -> listInner(s, url));
        try {
            return f.get(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            f.cancel(true);
            throw new Exception("连接超时：30 秒内没有完成握手。"
                    + "请确认服务器允许 SMB2/SMB3、账号有权限；"
                    + "若其他文件管理器同样的地址能连上，请核对共享名是否写全。");
        } catch (java.util.concurrent.ExecutionException ee) {
            Throwable c = ee.getCause();
            if (c instanceof Exception) throw (Exception) c;
            throw new Exception(c == null ? "读取共享列表失败" : c.toString());
        } catch (InterruptedException ie) {
            f.cancel(true);
            throw new Exception("读取已中断");
        } finally {
            ex.shutdownNow();
        }
    }

    private static List<Item> listInner(RemoteStore.Server s, String url) throws Exception {
        String[] parts = split(norm(url));
        String host = parts[0];
        String shareName = parts[1];
        String path = parts[2];

        Holder h = open(s);
        try {
            List<Item> out = new ArrayList<>();
            List<FileIdBothDirectoryInformation> entries = h.share.list(path);
            if (entries != null) {
                for (FileIdBothDirectoryInformation e : entries) {
                    String n = e.getFileName();
                    if (n == null || n.isEmpty() || n.equals(".") || n.equals("..")) continue;
                    boolean dir = (e.getFileAttributes()
                            & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0;
                    Item it = new Item();
                    it.dir = dir;
                    it.name = n;
                    it.url = "smb://" + host + "/" + shareName + "/"
                            + (path.isEmpty() ? "" : path + "/") + n;
                    if (dir) it.url = it.url + "/";
                    out.add(it);
                }
            }
            Collections.sort(out, (a, b) -> {
                if (a.dir != b.dir) return a.dir ? -1 : 1;
                return a.name.compareToIgnoreCase(b.name);
            });
            return out;
        } finally {
            h.close();
        }
    }

    public static void download(RemoteStore.Server s, String url, java.io.File out) throws Exception {
        String[] parts = split(norm(url));
        String path = parts[2];
        if (path.isEmpty()) throw new Exception("这不是一个文件：" + url);

        Holder h = open(s);
        try {
            if (!h.share.fileExists(path)) throw new Exception("文件不存在：" + path);
            com.hierynomus.smbj.share.File f = h.share.openFile(path,
                    EnumSet.of(AccessMask.GENERIC_READ), null,
                    SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null);
            java.io.File tmp = new java.io.File(out.getAbsolutePath() + ".part");
            try (InputStream in = f.getInputStream();
                 FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            } finally {
                try { f.close(); } catch (Exception ignore) {}
            }
            if (out.exists()) out.delete();
            if (!tmp.renameTo(out)) throw new Exception("写入缓存失败");
        } finally {
            h.close();
        }
    }

    /** 把异常翻成人话，保留原始原因，不笼统说密码错 */
    public static String reason(Throwable e) {
        Throwable t = e;
        StringBuilder detail = new StringBuilder();
        while (t != null) {
            String m = t.getMessage();
            String cn = t.getClass().getSimpleName();
            if (m != null && m.length() > 0) {
                if (detail.length() > 0) detail.append(" / ");
                detail.append(cn).append(": ").append(m);
            }
            t = t.getCause();
            if (t == null || detail.length() > 200) break;
        }
        String d = detail.toString();
        String low = d.toLowerCase();
        if (low.contains("logon failure") || low.contains("status_logon_failure")
                || low.contains("access denied") || low.contains("status_access_denied")) {
            return "服务器拒绝了登录。用户名或密码不对，也可能账号没有这个共享的权限。" + brief(d);
        }
        if (low.contains("bad_network_name") || low.contains("status_bad_network_name")) {
            return "找不到这个共享名。核对共享名拼写，或到电脑上右键共享文件夹查看实际共享名。" + brief(d);
        }
        if (low.contains("unknownhost") || low.contains("unresolved") || low.contains("no route")) {
            return "连不上这台机器。检查地址、端口，以及是不是同一个局域网。" + brief(d);
        }
        if (low.contains("refused") || low.contains("connect")) {
            return "连接被拒绝。看电脑有没有开文件共享，防火墙有没有放行 445 端口。" + brief(d);
        }
        if (low.contains("not_supported") || low.contains("encryption")) {
            return "服务器要求的加密方式不被支持，请把共享的“要求加密”暂时关掉再试。" + brief(d);
        }
        if (low.contains("not exist") || low.contains("status_object_name_not_found")) {
            return "路径不存在。核对共享名和子目录。" + brief(d);
        }
        return d.isEmpty() ? e.toString() : d;
    }

    private static String brief(String d) {
        return d.isEmpty() ? "" : "（" + (d.length() > 120 ? d.substring(0, 120) + "…" : d) + "）";
    }
}
