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
 * 认证：Basic，服务器要求时自动切 Digest（NAS / SabreDAV 常见）。
 * 重试：429 / 502 / 503 / 504 按 Retry-After 退避，最多 3 次；
 * PUT 用可重开的 Body，因此重试（含 Digest 换 nonce）都不需要重读整份文件。
 */
public final class WebDavClient {

    private static final int RETRY_MAX = 3;
    private static final int RETRY_CAP_MS = 30000;

    private final String baseUrl;      // 不带末尾斜杠
    private final String user;
    private final String pass;
    private final boolean insecure;
    private final android.content.Context cacheCtx;
    private final Set<String> ensuredDirs = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 认证状态：null 表示尚未探测，首次请求前会发一次 OPTIONS 判断 Basic / Digest。 */
    private volatile Auth auth;

    /** 可重开的请求体（PUT 用），失败重试时重新打开一次流。 */
    public interface Body {
        InputStream open() throws IOException;

        long length();

        String mime();
    }

    public WebDavClient(String url, String user, String pass) {
        this(null, url, user, pass, DavHttp.isInsecureTls());
    }

    public WebDavClient(String url, String user, String pass, boolean insecure) {
        this(null, url, user, pass, insecure);
    }

    /** cacheCtx 非空时，已创建的远端目录会持久化到相册私有配置，重启后不再重复 MKCOL。 */
    public WebDavClient(android.content.Context cacheCtx, String url, String user, String pass,
                        boolean insecure) {
        String u = url == null ? "" : url.trim();
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        this.baseUrl = u;
        this.user = user == null ? "" : user;
        this.pass = pass == null ? "" : pass;
        this.insecure = insecure;
        this.cacheCtx = cacheCtx;
        DavHttp.setInsecureTls(insecure);
        if (cacheCtx != null) {
            try {
                ensuredDirs.addAll(com.muort.gallerydav.Prefs.dirCache(cacheCtx));
            } catch (Throwable ignored) {
            }
        }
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

    // ======================= 认证（Basic / Digest） =======================

    private static final class Auth {
        final String basic;
        final Digest digest;

        Auth(String basic, Digest digest) {
            this.basic = basic;
            this.digest = digest;
        }

        String header(String method, String uri) {
            return digest != null ? digest.header(method, uri) : basic;
        }
    }

    /** RFC 7616 Digest 认证（qop=auth，MD5 / MD5-sess）。 */
    private static final class Digest {
        final String user;
        final String pass;
        final String realm;
        final String nonce;
        final String opaque;
        final String algorithm;
        final String qop;
        private long nc;

        Digest(String user, String pass, String realm, String nonce, String opaque,
               String algorithm, String qop) {
            this.user = user;
            this.pass = pass;
            this.realm = realm;
            this.nonce = nonce;
            this.opaque = opaque;
            this.algorithm = algorithm == null || algorithm.isEmpty() ? "MD5" : algorithm;
            this.qop = qop == null ? "" : qop;
        }

        static Digest parse(String challenge, String user, String pass) {
            Map<String, String> kv = new HashMap<>();
            int i = challenge.indexOf(' ');
            String rest = i >= 0 ? challenge.substring(i + 1) : "";
            for (String part : splitParams(rest)) {
                int eq = part.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String k = part.substring(0, eq).trim().toLowerCase(Locale.US);
                String v = part.substring(eq + 1).trim();
                if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                    v = v.substring(1, v.length() - 1);
                }
                kv.put(k, v);
            }
            String qopRaw = kv.get("qop");
            String qop = "";
            if (qopRaw != null) {
                // 可能是 "auth,auth-int"，只取 auth
                for (String q : qopRaw.split(",")) {
                    if ("auth".equalsIgnoreCase(q.trim())) {
                        qop = "auth";
                        break;
                    }
                }
            }
            return new Digest(user, pass,
                    kv.get("realm") == null ? "" : kv.get("realm"),
                    kv.get("nonce") == null ? "" : kv.get("nonce"),
                    kv.get("opaque"),
                    kv.get("algorithm"),
                    qop);
        }

        private static java.util.List<String> splitParams(String s) {
            java.util.List<String> out = new java.util.ArrayList<>();
            StringBuilder cur = new StringBuilder();
            boolean quoted = false;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '"') {
                    quoted = !quoted;
                }
                if (c == ',' && !quoted) {
                    out.add(cur.toString());
                    cur.setLength(0);
                } else {
                    cur.append(c);
                }
            }
            if (cur.length() > 0) {
                out.add(cur.toString());
            }
            return out;
        }

        synchronized String header(String method, String uri) {
            nc++;
            String ncHex = String.format(Locale.US, "%08x", nc);
            String cnonce = cnonce();
            String ha1 = md5(user + ":" + realm + ":" + pass);
            if (algorithm != null && algorithm.toUpperCase(Locale.US).contains("MD5-SESS")) {
                ha1 = md5(ha1 + ":" + nonce + ":" + cnonce);
            }
            String ha2 = md5(method + ":" + uri);
            String response = "auth".equals(qop)
                    ? md5(ha1 + ":" + nonce + ":" + ncHex + ":" + cnonce + ":auth:" + ha2)
                    : md5(ha1 + ":" + nonce + ":" + ha2);

            StringBuilder sb = new StringBuilder(160);
            sb.append("Digest username=\"").append(user).append("\"")
                    .append(", realm=\"").append(realm).append("\"")
                    .append(", nonce=\"").append(nonce).append("\"")
                    .append(", uri=\"").append(uri).append("\"")
                    .append(", response=\"").append(response).append("\"");
            if (algorithm != null && !algorithm.isEmpty()) {
                sb.append(", algorithm=").append(algorithm);
            }
            if ("auth".equals(qop)) {
                sb.append(", qop=auth, nc=").append(ncHex)
                        .append(", cnonce=\"").append(cnonce).append("\"");
            }
            if (opaque != null && !opaque.isEmpty()) {
                sb.append(", opaque=\"").append(opaque).append("\"");
            }
            return sb.toString();
        }

        private static String cnonce() {
            byte[] b = new byte[8];
            new java.util.Random().nextBytes(b);
            StringBuilder sb = new StringBuilder(16);
            for (byte x : b) {
                sb.append(String.format(Locale.US, "%02x", x));
            }
            return sb.toString();
        }

        private static String md5(String s) {
            try {
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
                byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder(32);
                for (byte b : d) {
                    sb.append(String.format(Locale.US, "%02x", b));
                }
                return sb.toString();
            } catch (Throwable t) {
                return "";
            }
        }
    }

    private Auth basicAuth() {
        String token = user + ":" + pass;
        return new Auth("Basic " + Base64.encodeToString(
                token.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP), null);
    }

    /** 首次请求前探一次：服务器要求 Digest 就换成 Digest，否则用 Basic。 */
    private void ensureAuth() {
        if (auth != null) {
            return;
        }
        synchronized (this) {
            if (auth != null) {
                return;
            }
            String probeUrl = baseUrl.isEmpty() ? url("/") : baseUrl;
            DavHttp.Resp r;
            try {
                r = DavHttp.request("OPTIONS", probeUrl, null, null, null, 0, null, 0, 15000);
            } catch (IOException io) {
                // 网络层问题不在这里下结论，交给真实请求去报
                auth = basicAuth();
                return;
            }
            if (r.code == 401) {
                String ch = r.header("WWW-Authenticate");
                if (ch != null && ch.toLowerCase(Locale.US).contains("digest")) {
                    auth = new Auth(null, Digest.parse(ch, user, pass));
                    return;
                }
            }
            auth = basicAuth();
        }
    }

    /**
     * 所有请求的统一入口：自动补认证头、429/503 退避重试、Digest nonce 过期重试。
     * body 可重开，所以重试不需要重新读文件。
     */
    private DavHttp.Resp send(String method, String pathOrUrl, Map<String, String> headers,
                              Body body, int maxBody) throws IOException {
        String target = pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://")
                ? pathOrUrl : url(pathOrUrl);
        ensureAuth();
        IOException lastIo = null;
        for (int attempt = 0; attempt < RETRY_MAX; attempt++) {
            InputStream in = null;
            try {
                in = body == null ? null : body.open();
                Auth a = auth;
                String authHeader = a == null ? null : a.header(method, target);
                DavHttp.Resp r = DavHttp.request(method, target, headers, authHeader, in,
                        body == null ? 0 : body.length(),
                        body == null ? null : body.mime(),
                        maxBody,
                        DavHttp.readTimeoutFor(body == null ? 0 : body.length()));

                if (r.code == 401 && a != null && a.digest != null) {
                    String ch = r.header("WWW-Authenticate");
                    if (ch != null && ch.toLowerCase(Locale.US).contains("digest")) {
                        // nonce 过期 / stale，重解析后重发
                        auth = new Auth(null, Digest.parse(ch, user, pass));
                        continue;
                    }
                }
                if (DavHttp.isRetryable(r.code) && attempt + 1 < RETRY_MAX) {
                    long wait = DavHttp.retryAfterMs(r.headers);
                    if (wait < 0) {
                        wait = attempt == 0 ? 2000 : 5000;
                    }
                    sleep(Math.min(wait, RETRY_CAP_MS));
                    continue;
                }
                return r;
            } catch (IOException io) {
                lastIo = io;
                if (attempt + 1 >= RETRY_MAX) {
                    throw io;
                }
                sleep(attempt == 0 ? 2000 : 5000);
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        throw lastIo != null ? lastIo : new IOException("请求失败");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(Math.max(0, Math.min(ms, RETRY_CAP_MS)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 逐级创建远端目录（已创建过的会跳过，且会记住上次的成功结果）。 */
    public boolean ensureDirs(String remoteDirPath) throws IOException {
        if (ensuredDirs.contains(remoteDirPath)) {
            return true;
        }
        java.util.List<String> added = new ArrayList<>();
        try {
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
                DavHttp.Resp r = send("MKCOL", p, null, null, 0);
                // 201 新建 / 200 已存在 / 405 已存在（部分服务器）/ 301·302 已存在
                if (r.code == 201 || r.code == 200 || r.code == 405
                        || r.code == 301 || r.code == 302) {
                    ensuredDirs.add(p);
                    added.add(p);
                } else {
                    throw new IOException("创建目录失败：" + DavHttp.describe(r.code, r.reason)
                            + " " + p + (r.snippet.isEmpty() ? "" : " · " + r.snippet));
                }
            }
            return true;
        } finally {
            // 中途失败也把已经建好的目录记下来，下一轮不用重试一遍
            if (!added.isEmpty() && cacheCtx != null) {
                try {
                    com.muort.gallerydav.Prefs.appendDirCache(cacheCtx, added);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 上传一个文件（流不可重开，供兼容调用；需要重试的路径请用 {@link Body} 版本）。 */
    public int put(String remotePath, InputStream in, long size, String mime) throws IOException {
        final InputStream once = in;
        return put(remotePath, new Body() {
            private boolean used;

            @Override
            public InputStream open() throws IOException {
                if (used) {
                    throw new IOException("请求体已消费，无法重试");
                }
                used = true;
                return once;
            }

            @Override
            public long length() {
                return size;
            }

            @Override
            public String mime() {
                return mime;
            }
        });
    }

    /** 上传一个文件，body 可以在 429/503 或 Digest 换 nonce 后重新打开。 */
    public int put(String remotePath, Body body) throws IOException {
        DavHttp.Resp r = send("PUT", remotePath, null, body, 0);
        // 404 / 409 多半是远端目录被删了（缓存里还记着"已建过"），补建一次再传
        if ((r.code == 404 || r.code == 409) && ensureDirsAgain(parentOf(remotePath))) {
            r = send("PUT", remotePath, null, body, 0);
        }
        if (!DavHttp.isSuccess(r.code)) {
            throw new IOException("上传失败：" + DavHttp.describe(r.code, r.reason)
                    + (r.snippet.isEmpty() ? "" : " · " + r.snippet));
        }
        return r.code;
    }

    /** 父目录（remotePath 以 / 开头）。 */
    private static String parentOf(String remotePath) {
        String p = remotePath == null ? "" : remotePath;
        int i = p.lastIndexOf('/');
        return i <= 0 ? "/" : p.substring(0, i);
    }

    /** 清掉这段目录的缓存并重建；建成功返回 true，否则 false（避免无意义的重试）。 */
    private boolean ensureDirsAgain(String dir) {
        StringBuilder acc = new StringBuilder();
        boolean any = false;
        for (String seg : dir.split("/")) {
            if (seg.isEmpty()) {
                continue;
            }
            acc.append('/').append(seg);
            if (ensuredDirs.remove(acc.toString())) {
                any = true;
            }
        }
        if (!any) {
            // 缓存里本来就没有，说明不是缓存问题，不重试
            return false;
        }
        try {
            return ensureDirs(dir);
        } catch (IOException io) {
            return false;
        }
    }

    public int delete(String remotePath) throws IOException {
        DavHttp.Resp r = send("DELETE", remotePath, null, null, 0);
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
        DavHttp.Resp r = send("MOVE", fromRemotePath, h, null, 0);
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
        DavHttp.Resp r = send("OPTIONS", target, null, null, 0);
        if (r.code == 405 || r.code == 501) {
            Map<String, String> h = new HashMap<>();
            h.put("Depth", "0");
            r = send("PROPFIND", target, h, xmlBody(PROPFIND_BODY), MAX_BODY);
        }
        if (!DavHttp.isSuccess(r.code) && r.code != 207) {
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

    /** 把一段 XML 包成可重开的请求体（PROPFIND 用）。 */
    private static Body xmlBody(final String xml) {
        final byte[] b = xml.getBytes(StandardCharsets.UTF_8);
        return new Body() {
            @Override
            public InputStream open() {
                return new ByteArrayInputStream(b);
            }

            @Override
            public long length() {
                return b.length;
            }

            @Override
            public String mime() {
                return "application/xml; charset=utf-8";
            }
        };
    }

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
            DavHttp.Resp r = send("PROPFIND", dir, h, xmlBody(PROPFIND_BODY), MAX_BODY);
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
        ensureAuth();
        Auth a = auth;
        String target = url(remotePath);
        return DavHttp.download(target, null, a == null ? null : a.header("GET", target), out);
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
