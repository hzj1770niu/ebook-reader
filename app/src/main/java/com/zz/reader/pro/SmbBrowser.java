package com.zz.reader.pro;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import jcifs.CIFSContext;
import jcifs.config.PropertyConfiguration;
import jcifs.context.BaseContext;
import jcifs.smb.NtlmPasswordAuthenticator;
import jcifs.smb.SmbFile;

/** 标准 SMB 协议（SMB2 / SMB3 优先，回退 SMB1），基于 jcifs-ng */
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

    /**
     * 候选登录方式：先按填写的方式连；用户名像邮箱时再试微软账户形式；
     * 密码留空时最后再试匿名，兼容开了来宾访问的电脑与 NAS。
     */
    private static List<CIFSContext> contexts(RemoteStore.Server s) throws Exception {
        List<CIFSContext> list = new ArrayList<>();
        String user = s.user == null ? "" : s.user.trim();
        String pass = s.pass == null ? "" : s.pass;
        if (user.isEmpty()) {
            list.add(ctx(s, true));
            return list;
        }
        list.add(ctx(s, false));
        if (user.indexOf('@') > 0 && user.indexOf('\\') < 0) {
            RemoteStore.Server copy = new RemoteStore.Server();
            copy.type = s.type;
            copy.host = s.host;
            copy.user = "MicrosoftAccount\\" + user;
            copy.pass = pass;
            list.add(ctx(copy, false));
        }
        if (pass.isEmpty()) list.add(ctx(s, true));
        return list;
    }

    private static CIFSContext ctx(RemoteStore.Server s) throws Exception {
        return ctx(s, s.user == null || s.user.trim().isEmpty());
    }

    private static CIFSContext ctx(RemoteStore.Server s, boolean anonymous) throws Exception {
        Properties p = new Properties();
        p.setProperty("jcifs.smb.client.minVersion", "SMB202");
        p.setProperty("jcifs.smb.client.maxVersion", "SMB311");
        p.setProperty("jcifs.smb.client.responseTimeout", "30000");
        p.setProperty("jcifs.smb.client.connTimeout", "30000");
        p.setProperty("jcifs.smb.client.soTimeout", "60000");
        p.setProperty("jcifs.netbios.cachePolicy", "120");
        p.setProperty("jcifs.smb.client.ipcSigningEnforced", "false");
        PropertyConfiguration cfg = new PropertyConfiguration(p);
        CIFSContext base = new BaseContext(cfg);
        String user = s.user == null ? "" : s.user.trim();
        if (anonymous || user.isEmpty()) return base.withAnonymousCredentials();
        String domain = null;
        if (user.indexOf('\\') > 0) {
            domain = user.substring(0, user.indexOf('\\'));
            user = user.substring(user.indexOf('\\') + 1);
        }
        return base.withCredentials(new NtlmPasswordAuthenticator(domain, user,
                s.pass == null ? "" : s.pass));
    }

    /** 把用户填的地址规范成 smb://host/share/path/ 形式 */
    public static String norm(String host) {
        String h = host == null ? "" : host.trim();
        if (h.isEmpty()) return "";
        if (!h.startsWith("smb://")) h = "smb://" + h;
        while (h.endsWith("/")) h = h.substring(0, h.length() - 1);
        return h + "/";
    }

    public static List<Item> list(RemoteStore.Server s, String url) throws Exception {
        String target = norm(url);
        if (isRoot(url == null ? s.host : url)) {
            Exception last = null;
            for (CIFSContext c : contexts(s)) {
                try {
                    return shares(s, c);
                } catch (Exception e) {
                    last = e;
                    // 少数服务器不许枚举共享，但根路径直接列目录仍能拿到共享名
                    try {
                        return listWith(target, c);
                    } catch (Exception ignore) {
                    }
                }
            }
            throw last == null ? new Exception("读取共享列表失败") : last;
        }
        Exception last = null;
        for (CIFSContext c : contexts(s)) {
            try {
                return listWith(target, c);
            } catch (Exception e) {
                last = e;
            }
        }
        throw last == null ? new Exception("读取目录失败") : last;
    }

    /** 枚举一台机器上的共享，对应资源管理器里的 D 盘、E 盘、共享文件夹 */
    private static List<Item> shares(RemoteStore.Server s, CIFSContext c) throws Exception {
        String host = hostOf(s.host);
        Exception last = null;
        for (String pipe : new String[]{"[\\pipe\\srvsvc]", "[/pipe/srvsvc]"}) {
            try {
                jcifs.dcerpc.DcerpcHandle handle =
                        jcifs.dcerpc.DcerpcHandle.getHandle("ncacn_np:" + host + pipe, c);
                jcifs.dcerpc.msrpc.MsrpcShareEnum msg =
                        new jcifs.dcerpc.msrpc.MsrpcShareEnum(host);
                handle.sendrecv(msg);
                List<Item> out = new ArrayList<>();
                for (jcifs.smb.FileEntry e : msg.getEntries()) {
                    String name = e.getName();
                    if (name == null || name.isEmpty()) continue;
                    int type = e.getType();
                    // 只为磁盘共享（含打印队列以外的文件夹共享），跳过 IPC$ 等系统共享
                    if ((type & 0x0F) != 1) continue;
                    if (name.endsWith("$")) continue;
                    Item it = new Item();
                    it.dir = true;
                    it.name = name;
                    it.url = "smb://" + host + "/" + name + "/";
                    out.add(it);
                }
                Collections.sort(out, (a, b) -> a.name.compareToIgnoreCase(b.name));
                return out;
            } catch (Exception e) {
                last = e;
            }
        }
        throw last == null ? new Exception("这台机器没有返回共享列表") : last;
    }

    private static List<Item> listWith(String target, CIFSContext c) throws Exception {
        SmbFile dir = new SmbFile(target, c);
        if (!dir.exists()) throw new Exception("路径不存在：" + target);
        if (!dir.isDirectory()) throw new Exception("这不是一个目录：" + target);
        SmbFile[] files = dir.listFiles();
        List<Item> out = new ArrayList<>();
        if (files != null) {
            for (SmbFile f : files) {
                String n = f.getName();
                if (n.equals(".") || n.equals("..")) continue;
                Item it = new Item();
                it.dir = f.isDirectory();
                it.name = it.dir && n.endsWith("/") ? n.substring(0, n.length() - 1) : n;
                it.url = target + n;
                if (!it.url.endsWith("/") && it.dir) it.url = it.url + "/";
                out.add(it);
            }
        }
        Collections.sort(out, (a, b) -> {
            if (a.dir != b.dir) return a.dir ? -1 : 1;
            return a.name.compareToIgnoreCase(b.name);
        });
        return out;
    }

    public static void download(RemoteStore.Server s, String url, File out) throws Exception {
        Exception last = null;
        for (CIFSContext c : contexts(s)) {
            try {
                downloadWith(url, c, out);
                return;
            } catch (Exception e) {
                last = e;
            }
        }
        throw last == null ? new Exception("下载失败") : last;
    }

    private static void downloadWith(String url, CIFSContext c, File out) throws Exception {
        SmbFile f = new SmbFile(url, c);
        if (!f.exists()) throw new Exception("文件不存在：" + url);
        File tmp = new File(out.getAbsolutePath() + ".part");
        try (InputStream in = f.getInputStream(); FileOutputStream fos = new FileOutputStream(tmp)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
        }
        if (out.exists()) out.delete();
        if (!tmp.renameTo(out)) throw new Exception("写入缓存失败");
    }

    /** 把异常翻成人话，但保留原始原因，不笼统说密码错 */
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
        if (low.contains("unknownhost") || low.contains("unresolved") || low.contains("no route")) {
            return "连不上这台机器。检查地址、端口，以及是不是同一个局域网。" + brief(d);
        }
        if (low.contains("connection refused") || low.contains("connect")) {
            return "连接被拒绝。看服务器有没有开 SMB 服务，防火墙有没有放行 445 端口。" + brief(d);
        }
        if (low.contains("not exist") || low.contains("status_object_name_not_found")
                || low.contains("bad_network_name") || low.contains("network name")) {
            return "路径不存在。若只填了机器地址，可能是这台机器不允许列出共享，请改成 地址/共享名。" + brief(d);
        }
        if (low.contains("smb1") || low.contains("dialect")) {
            return "协议协商失败。服务器可能只开了 SMB1 或者禁了 SMB2/3。" + brief(d);
        }
        return d.isEmpty() ? e.toString() : d;
    }

    private static String brief(String d) {
        return d.isEmpty() ? "" : "（" + (d.length() > 120 ? d.substring(0, 120) + "…" : d) + "）";
    }
}
