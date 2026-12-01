package com.muort.gallerydav.sync;

import android.util.Base64;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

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
}
