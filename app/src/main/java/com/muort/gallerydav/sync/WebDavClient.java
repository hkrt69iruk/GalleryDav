package com.muort.gallerydav.sync;

import android.util.Base64;

import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * WebDAV 客户端：MKCOL / PUT / DELETE / MOVE / OPTIONS。
 *
 * 底层用 {@link DavHttp}（自建 Socket 客户端），因为 Android 的
 * HttpURLConnection 不允许 PROPFIND / MKCOL / MOVE 这类非标准方法。
 *
 * 认证：Basic。
 */
public final class WebDavClient {

    private final String baseUrl;      // 不带末尾斜杠
    private final String authHeader;
    private final Set<String> ensuredDirs = new HashSet<>();

    public WebDavClient(String url, String user, String pass) {
        String u = url == null ? "" : url.trim();
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        this.baseUrl = u;
        String token = (user == null ? "" : user) + ":" + (pass == null ? "" : pass);
        this.authHeader = "Basic " + Base64.encodeToString(
                token.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    public String baseUrl() {
        return baseUrl;
    }

    /** 拼出完整 URL：remotePath 以 / 开头，相对 WebDAV 根。 */
    public String url(String remotePath) {
        return baseUrl + encodePath(remotePath);
    }

    private static String encodePath(String path) {
        StringBuilder sb = new StringBuilder(path.length() + 16);
        for (String seg : path.split("/", -1)) {
            if (seg.isEmpty()) {
                continue;
            }
            sb.append('/');
            try {
                sb.append(URLEncoder.encode(seg, "UTF-8").replace("+", "%20"));
            } catch (Exception e) {
                sb.append(seg);
            }
        }
        return sb.length() == 0 ? "/" : sb.toString();
    }

    /** 逐级创建远端目录（已创建过的会跳过）。 */
    public boolean ensureDirs(String remoteDirPath) throws IOException {
        if (ensuredDirs.contains(remoteDirPath)) {
            return true;
        }
        StringBuilder acc = new StringBuilder();
        for (String seg : remoteDirPath.split("/")) {
            if (seg.isEmpty()) {
                continue;
            }
            acc.append('/').append(seg);
            String p = acc.toString();
            if (ensuredDirs.contains(p)) {
                continue;
            }
            DavHttp.Resp r = DavHttp.request("MKCOL", url(p), null, authHeader, null, 0, null);
            // 201 新建 / 200 已存在 / 405 已存在（部分服务器）/ 301·302 已存在
            if (r.code == 201 || r.code == 200 || r.code == 405 || r.code == 301 || r.code == 302) {
                ensuredDirs.add(p);
            } else {
                throw new IOException("创建目录失败：" + DavHttp.describe(r.code, r.reason)
                        + " " + p + (r.snippet.isEmpty() ? "" : " · " + r.snippet));
            }
        }
        return true;
    }

    /** 上传一个文件。 */
    public int put(String remotePath, InputStream in, long size, String mime) throws IOException {
        DavHttp.Resp r = DavHttp.request("PUT", url(remotePath), null, authHeader, in, size, mime);
        if (!DavHttp.isSuccess(r.code)) {
            throw new IOException("上传失败：" + DavHttp.describe(r.code, r.reason)
                    + (r.snippet.isEmpty() ? "" : " · " + r.snippet));
        }
        return r.code;
    }

    public int delete(String remotePath) throws IOException {
        DavHttp.Resp r = DavHttp.request("DELETE", url(remotePath), null, authHeader, null, 0, null);
        if (!DavHttp.isSuccess(r.code) && r.code != 404) {
            throw new IOException("删除失败：" + DavHttp.describe(r.code, r.reason));
        }
        return r.code;
    }

    /** 重命名/移动（保留给后续的回收站镜像用）。 */
    public int move(String fromRemotePath, String toRemotePath) throws IOException {
        Map<String, String> h = new HashMap<>();
        h.put("Destination", url(toRemotePath));
        h.put("Overwrite", "T");
        DavHttp.Resp r = DavHttp.request("MOVE", url(fromRemotePath), h, authHeader, null, 0, null);
        if (!DavHttp.isSuccess(r.code)) {
            throw new IOException("移动失败：" + DavHttp.describe(r.code, r.reason));
        }
        return r.code;
    }

    /**
     * 连通性 + 认证检查：先 OPTIONS（标准方法，服务器不会拒），
     * 再退回 PROPFIND Depth:0。
     */
    public int probe() throws IOException {
        String target = baseUrl.isEmpty() ? url("/") : baseUrl;
        DavHttp.Resp r = DavHttp.request("OPTIONS", target, null, authHeader, null, 0, null);
        if (r.code == 405 || r.code == 501) {
            Map<String, String> h = new HashMap<>();
            h.put("Depth", "0");
            r = DavHttp.request("PROPFIND", target, h, authHeader, null, 0, null);
        }
        if (!DavHttp.isSuccess(r.code) && r.code != 207) {
            String dav = r.header("WWW-Authenticate");
            if (dav != null && dav.toLowerCase().contains("digest")) {
                throw new IOException("服务器要求 Digest 认证，当前只支持 Basic");
            }
            throw new IOException(DavHttp.describe(r.code, r.reason)
                    + (r.snippet.isEmpty() ? "" : " · " + r.snippet));
        }
        return r.code;
    }

    // ======================= 列目录 / 下载（1.6.0：云端 → 本地） =======================

    /** 远端的一项。path 与 PUT 使用同一套写法：相对 WebDAV 根、以 / 开头、已解码。 */
    public static final class Entry {
        public final String path;
        public final long size;
        /** 秒，未知为 0 */
        public final long mtime;
        public final boolean dir;

        Entry(String path, long size, long mtime, boolean dir) {
            this.path = path;
            this.size = size;
            this.mtime = mtime;
            this.dir = dir;
        }
    }

    private static final int MAX_BODY = 8 * 1024 * 1024;
    private static final int MAX_DIRS = 2000;
    private static final int MAX_FILES = 100000;

    private static final String PROPFIND_BODY =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<d:propfind xmlns:d=\"DAV:\"><d:prop>"
                    + "<d:resourcetype/><d:getcontentlength/><d:getlastmodified/>"
                    + "</d:prop></d:propfind>";

    /**
     * 递归列出 dirPath 下的所有文件（Depth:1 逐层 BFS，不依赖 Depth:infinity，
     * 因为不少 WebDAV 服务器禁用了 infinity）。
     */
    public java.util.List<Entry> listTree(String dirPath) throws IOException {
        java.util.List<Entry> files = new java.util.ArrayList<>();
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
        String start = dirPath == null || dirPath.isEmpty() ? "/" : dirPath;
        queue.add(trimSlash(start));
        int dirs = 0;
        while (!queue.isEmpty()) {
            String dir = queue.poll();
            if (++dirs > MAX_DIRS) {
                throw new IOException("远端目录过多（>" + MAX_DIRS + "），本轮跳过下载");
            }
            Map<String, String> h = new HashMap<>();
            h.put("Depth", "1");
            byte[] body = PROPFIND_BODY.getBytes(StandardCharsets.UTF_8);
            DavHttp.Resp r = DavHttp.request("PROPFIND", url(dir), h, authHeader,
                    new java.io.ByteArrayInputStream(body), body.length,
                    "application/xml; charset=utf-8", MAX_BODY);
            if (r.code != 207 && !DavHttp.isSuccess(r.code)) {
                throw new IOException("列目录失败：" + DavHttp.describe(r.code, r.reason)
                        + " " + dir + (r.snippet.isEmpty() ? "" : " · " + r.snippet));
            }
            if (r.body == null || r.body.isEmpty()) {
                continue;
            }
            for (Entry e : parseMultiStatus(r.body)) {
                if (samePath(e.path, dir)) {
                    continue;
                }
                if (e.dir) {
                    queue.add(e.path);
                } else {
                    files.add(e);
                    if (files.size() > MAX_FILES) {
                        throw new IOException("远端文件过多（>" + MAX_FILES + "），本轮跳过下载");
                    }
                }
            }
        }
        return files;
    }

    /** 下载一个远端文件，正文直接写进 out。返回写入字节数。 */
    public long download(String remotePath, java.io.OutputStream out) throws IOException {
        return DavHttp.download(url(remotePath), null, authHeader, out);
    }

    private static boolean samePath(String a, String b) {
        return trimSlash(a).equalsIgnoreCase(trimSlash(b));
    }

    private static String trimSlash(String p) {
        String s = p == null ? "/" : p;
        while (s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** 解析 PROPFIND 的 multistatus（用 XmlPullParser，避免各家的命名空间前缀差异）。 */
    private java.util.List<Entry> parseMultiStatus(String xml) {
        java.util.List<Entry> out = new java.util.ArrayList<>();
        String path = null;
        long size = -1;
        long mtime = 0;
        boolean dir = false;
        boolean inResponse = false;
        try {
            org.xmlpull.v1.XmlPullParser p = android.util.Xml.newPullParser();
            p.setInput(new java.io.StringReader(xml));
            int ev = p.getEventType();
            while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                String name = p.getName();
                if (ev == org.xmlpull.v1.XmlPullParser.START_TAG) {
                    String tag = local(name);
                    if ("response".equals(tag)) {
                        inResponse = true;
                        path = null;
                        size = -1;
                        mtime = 0;
                        dir = false;
                    } else if (inResponse) {
                        if ("href".equals(tag)) {
                            path = relativeOf(p.nextText());
                        } else if ("getcontentlength".equals(tag)) {
                            size = parseLong(p.nextText(), -1);
                        } else if ("getlastmodified".equals(tag)) {
                            mtime = parseHttpDate(p.nextText());
                        } else if ("collection".equals(tag)) {
                            dir = true;
                        }
                    }
                } else if (ev == org.xmlpull.v1.XmlPullParser.END_TAG
                        && "response".equals(local(name))) {
                    if (inResponse && path != null && !path.isEmpty()) {
                        out.add(new Entry(path, size, mtime, dir));
                    }
                    inResponse = false;
                }
                ev = p.next();
            }
        } catch (Throwable t) {
            throw new IllegalStateException("解析目录响应失败：" + t, t);
        }
        return out;
    }

    private static String local(String tag) {
        if (tag == null) {
            return "";
        }
        int i = tag.indexOf(':');
        return (i >= 0 ? tag.substring(i + 1) : tag).toLowerCase(java.util.Locale.US);
    }

    /** href → 相对 WebDAV 根的路径（去协议/主机、去根前缀、百分号解码）。 */
    private String relativeOf(String href) {
        String p = href == null ? "" : href.trim();
        int scheme = p.indexOf("://");
        if (scheme >= 0) {
            int slash = p.indexOf('/', scheme + 3);
            p = slash >= 0 ? p.substring(slash) : "/";
        }
        p = decode(p);
        String base = basePath();
        if (!base.isEmpty() && p.startsWith(base)) {
            p = p.substring(base.length());
        }
        if (p.isEmpty()) {
            p = "/";
        }
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        return trimSlash(p);
    }

    private String basePath() {
        try {
            String f = new java.net.URL(baseUrl).getFile();
            if (f == null) {
                return "";
            }
            return trimSlash(f);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String decode(String s) {
        try {
            return java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    private static long parseLong(String s, long def) {
        try {
            return Long.parseLong(s == null ? "" : s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    /** 解析 HTTP 日期（RFC1123），失败返回 0。 */
    private static long parseHttpDate(String s) {
        if (s == null || s.trim().isEmpty()) {
            return 0;
        }
        try {
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(
                    "EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US);
            f.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));
            java.util.Date d = f.parse(s.trim());
            return d == null ? 0 : d.getTime() / 1000L;
        } catch (Throwable t) {
            return 0;
        }
    }
}
