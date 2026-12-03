package com.muort.gallerydav.sync;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 极简 HTTP/1.1 客户端（支持任意方法）。
 *
 * 为什么不用 HttpURLConnection：Android 的实现只放行
 * OPTIONS/GET/HEAD/POST/PUT/DELETE/TRACE/PATCH，WebDAV 的
 * PROPFIND / MKCOL / MOVE 会直接抛
 * ProtocolException: Expected one of [...] but was PROPFIND。
 *
 * 这里自己起 Socket（TLS 走 SSLSocket + SNI + 主机名校验），
 * 只实现同步需要的最小子集：固定 Content-Length 请求体、读状态行/头部，
 * 正文要么读一小段（诊断）、要么读到有上限的缓冲（PROPFIND）、
 * 要么直接流式写进 OutputStream（GET 下载，1.6.0）。
 */
final class DavHttp {

    private static final int CONNECT_TIMEOUT = 15000;
    private static final int READ_TIMEOUT = 180000;
    private static final int SNIPPET_MAX = 512;

    /** 用户勾了「忽略证书校验」时才放开：自签证书的 NAS / 内网 WebDAV 用。 */
    private static volatile boolean insecureTls = false;
    private static volatile javax.net.ssl.SSLSocketFactory insecureFactoryc;

    static void setInsecureTls(boolean on) {
        insecureTls = on;
    }

    static boolean isInsecureTls() {
        return insecureTls;
    }

    /** 全信任的 SSLSocketFactory（只在 insecureTls 为真时使用）。 */
    private static javax.net.ssl.SSLSocketFactory insecureFactory() {
        javax.net.ssl.SSLSocketFactory f = insecureFactoryc;
        if (f != null) {
            return f;
        }
        synchronized (DavHttp.class) {
            if (insecureFactoryc == null) {
                try {
                    javax.net.ssl.TrustManager[] tm = new javax.net.ssl.TrustManager[]{
                            new javax.net.ssl.X509TrustManager() {
                                @Override
                                public void checkClientTrusted(java.security.cert.X509Certificate[] chain,
                                                               String authType) {
                                }

                                @Override
                                public void checkServerTrusted(java.security.cert.X509Certificate[] chain,
                                                               String authType) {
                                }

                                @Override
                                public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                                    return new java.security.cert.X509Certificate[0];
                                }
                            }
                    };
                    javax.net.ssl.SSLContext sc = javax.net.ssl.SSLContext.getInstance("TLS");
                    sc.init(null, tm, new java.security.SecureRandom());
                    insecureFactoryc = sc.getSocketFactory();
                } catch (Throwable t) {
                    insecureFactoryc = (javax.net.ssl.SSLSocketFactory)
                            javax.net.ssl.SSLSocketFactory.getDefault();
                }
            }
            f = insecureFactoryc;
        }
        return f;
    }

    /** Retry-After 头：秒数或 HTTP 日期；没有返回 -1。 */
    static long retryAfterMs(Map<String, String> headers) {
        String v = header(headers, "Retry-After");
        if (v == null || v.trim().isEmpty()) {
            return -1;
        }
        String s = v.trim();
        try {
            long sec = Long.parseLong(s);
            if (sec >= 0) {
                return Math.min(sec * 1000L, 60000L);
            }
        } catch (NumberFormatException ignored) {
        }
        try {
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(
                    "EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
            f.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));
            java.util.Date d = f.parse(s);
            if (d != null) {
                long ms = d.getTime() - System.currentTimeMillis();
                return Math.max(0, Math.min(ms, 60000L));
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    /** 可以安全重试的状态：限流 / 网关抖动。 */
    static boolean isRetryable(int code) {
        return code == 429 || code == 502 || code == 503 || code == 504;
    }

    static final class Resp {
        final int code;
        final String reason;
        final Map<String, String> headers;
        final String snippet;
        /** 需要完整正文时（PROPFIND 的 multistatus）才非空。 */
        final String body;

        Resp(int code, String reason, Map<String, String> headers, String snippet, String body) {
            this.code = code;
            this.reason = reason;
            this.headers = headers;
            this.snippet = snippet;
            this.body = body;
        }

        String header(String name) {
            return DavHttp.header(headers, name);
        }
    }

    /** 已发完请求、读好状态行与头部的连接；正文由调用方决定怎么读。 */
    private static final class Conn implements AutoCloseable {
        final int code;
        final String reason;
        final Map<String, String> headers;
        final InputStream in;
        final Socket socket;
        final SSLSocket ssl;

        Conn(int code, String reason, Map<String, String> headers, InputStream in,
             Socket socket, SSLSocket ssl) {
            this.code = code;
            this.reason = reason;
            this.headers = headers;
            this.in = in;
            this.socket = socket;
            this.ssl = ssl;
        }

        @Override
        public void close() {
            try {
                if (ssl != null) {
                    ssl.close();
                }
            } catch (Throwable ignored) {
            }
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private DavHttp() {
    }

    static Resp request(String method, String urlStr, Map<String, String> extraHeaders,
                        String authHeader, InputStream body, long bodyLen, String contentType)
            throws IOException {
        return request(method, urlStr, extraHeaders, authHeader, body, bodyLen, contentType, 0,
                READ_TIMEOUT);
    }

    /** maxBody > 0 时把响应正文完整读出来（上限 maxBody 字节），用于 PROPFIND 的 multistatus。 */
    static Resp request(String method, String urlStr, Map<String, String> extraHeaders,
                        String authHeader, InputStream body, long bodyLen, String contentType,
                        int maxBody) throws IOException {
        return request(method, urlStr, extraHeaders, authHeader, body, bodyLen, contentType,
                maxBody, READ_TIMEOUT);
    }

    /** 大文件上传时按体积放宽读超时，避免长传输在中途被判超时。 */
    static int readTimeoutFor(long size) {
        if (size <= 16L * 1024 * 1024) {
            return READ_TIMEOUT;
        }
        if (size <= 64L * 1024 * 1024) {
            return 300000;
        }
        if (size <= 256L * 1024 * 1024) {
            return 600000;
        }
        return 900000;
    }

    static Resp request(String method, String urlStr, Map<String, String> extraHeaders,
                        String authHeader, InputStream body, long bodyLen, String contentType,
                        int maxBody, int readTimeoutMs) throws IOException {
        try (Conn c = open(method, urlStr, extraHeaders, authHeader, body, bodyLen, contentType,
                readTimeoutMs)) {
            String snippet = "";
            String fullBody = null;
            String te = header(c.headers, "Transfer-Encoding");
            boolean chunked = te != null && te.toLowerCase(Locale.US).contains("chunked");

            if (maxBody > 0) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                try {
                    if (chunked) {
                        readChunked(c.in, bos, maxBody);
                    } else {
                        byte[] buf = new byte[8192];
                        int total = 0;
                        int n;
                        long cl = parseLong(header(c.headers, "Content-Length"), -1);
                        while (total < maxBody
                                && (cl <= 0 || total < cl)
                                && (n = c.in.read(buf, 0, Math.min(buf.length, maxBody - total))) > 0) {
                            bos.write(buf, 0, n);
                            total += n;
                        }
                    }
                } catch (Throwable ignored) {
                }
                fullBody = new String(bos.toByteArray(), StandardCharsets.UTF_8);
                if (c.code >= 400) {
                    snippet = shortSnippet(fullBody);
                }
            } else if (c.code >= 400 || c.code == 207) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[256];
                int total = 0;
                int n;
                try {
                    while (total < SNIPPET_MAX && (n = c.in.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                        total += n;
                    }
                } catch (Throwable ignored) {
                }
                snippet = shortSnippet(new String(bos.toByteArray(), StandardCharsets.UTF_8));
            }

            return new Resp(c.code, c.reason, new HashMap<>(c.headers), snippet, fullBody);
        }
    }

    /**
     * GET 并把正文流式写进 sink（不缓存整份文件）。返回写入的字节数。
     * 1.6.0 起用于「云端新增 → 本地相册」。
     *
     * 1.6.3：跟随 301/302/303/307/308（123pan 这类网盘的下载地址会 302 到 CDN）。
     * 跳到别的主机时不再带 Authorization，避免把账号密码发给 CDN。
     */
    static long download(String urlStr, Map<String, String> extraHeaders, String authHeader,
                         OutputStream sink) throws IOException {
        String target = urlStr;
        String auth = authHeader;
        for (int hop = 0; hop < 6; hop++) {
            try (Conn c = open("GET", target, extraHeaders, auth, null, 0, null)) {
                if (isRedirect(c.code)) {
                    String loc = header(c.headers, "Location");
                    if (loc == null || loc.isEmpty()) {
                        throw new IOException("下载失败：" + describe(c.code, c.reason) + "（没有 Location）");
                    }
                    String next = resolve(target, loc.trim());
                    if (!sameHost(target, next)) {
                        auth = null;
                    }
                    target = next;
                    continue;
                }
                if (!isSuccess(c.code)) {
                    String snippet = "";
                    try {
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        byte[] buf = new byte[256];
                        int total = 0;
                        int n;
                        while (total < SNIPPET_MAX && (n = c.in.read(buf)) > 0) {
                            bos.write(buf, 0, n);
                            total += n;
                        }
                        snippet = shortSnippet(new String(bos.toByteArray(), StandardCharsets.UTF_8));
                    } catch (Throwable ignored) {
                    }
                    throw new IOException("下载失败：" + describe(c.code, c.reason)
                            + (snippet.isEmpty() ? "" : " · " + snippet));
                }

                String te = header(c.headers, "Transfer-Encoding");
                boolean chunked = te != null && te.toLowerCase(Locale.US).contains("chunked");
                long written;
                if (chunked) {
                    written = copyChunked(c.in, sink);
                } else {
                    long cl = parseLong(header(c.headers, "Content-Length"), -1);
                    byte[] buf = new byte[64 * 1024];
                    long total = 0;
                    int n;
                    while ((n = c.in.read(buf)) > 0) {
                        sink.write(buf, 0, n);
                        total += n;
                        if (cl > 0 && total >= cl) {
                            break;
                        }
                    }
                    written = total;
                }
                sink.flush();
                return written;
            }
        }
        throw new IOException("下载失败：重定向次数过多（>6）");
    }

    private static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    private static String resolve(String base, String location) {
        try {
            return new URL(new URL(base), location).toString();
        } catch (Throwable t) {
            return location;
        }
    }

    private static boolean sameHost(String a, String b) {
        try {
            URL ua = new URL(a);
            URL ub = new URL(b);
            int pa = ua.getPort() > 0 ? ua.getPort() : ("https".equalsIgnoreCase(ua.getProtocol()) ? 443 : 80);
            int pb = ub.getPort() > 0 ? ub.getPort() : ("https".equalsIgnoreCase(ub.getProtocol()) ? 443 : 80);
            return ua.getHost().equalsIgnoreCase(ub.getHost()) && pa == pb;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Conn open(String method, String urlStr, Map<String, String> extraHeaders,
                             String authHeader, InputStream body, long bodyLen, String contentType)
            throws IOException {
        return open(method, urlStr, extraHeaders, authHeader, body, bodyLen, contentType,
                READ_TIMEOUT);
    }

    private static Conn open(String method, String urlStr, Map<String, String> extraHeaders,
                             String authHeader, InputStream body, long bodyLen, String contentType,
                             int readTimeoutMs)
            throws IOException {

        URL url = new URL(urlStr);
        boolean tls = "https".equalsIgnoreCase(url.getProtocol());
        String host = url.getHost();
        int port = url.getPort() > 0 ? url.getPort() : (tls ? 443 : 80);
        String path = url.getFile();
        if (path == null || path.isEmpty()) {
            path = "/";
        }

        Socket socket = new Socket();
        SSLSocket ssl = null;
        boolean ok = false;
        try {
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT);
            socket.setSoTimeout(readTimeoutMs > 0 ? readTimeoutMs : READ_TIMEOUT);
            try {
                // 长时间上传时让内核帮我们探测死连接
                socket.setKeepAlive(true);
            } catch (Throwable ignored) {
            }

            Socket io;
            if (tls) {
                boolean insecure = insecureTls;
                SSLSocketFactory factory = insecure
                        ? insecureFactory() : (SSLSocketFactory) SSLSocketFactory.getDefault();
                ssl = (SSLSocket) factory.createSocket(socket, host, port, true);
                SSLParameters params = ssl.getSSLParameters();
                if (insecure) {
                    // 自签证书通常连主机名也对不上，两个校验都要关
                    params.setEndpointIdentificationAlgorithm(null);
                } else {
                    params.setEndpointIdentificationAlgorithm("HTTPS");
                }
                try {
                    params.setServerNames(java.util.Collections.singletonList(new SNIHostName(host)));
                } catch (Throwable ignored) {
                    // 老实现不支持 SNI 时跳过
                }
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                io = ssl;
            } else {
                io = socket;
            }

            StringBuilder head = new StringBuilder(256);
            head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            head.append("Host: ").append(host);
            if (port != (tls ? 443 : 80)) {
                head.append(':').append(port);
            }
            head.append("\r\n");
            if (authHeader != null && !authHeader.isEmpty()) {
                head.append("Authorization: ").append(authHeader).append("\r\n");
            }
            head.append("User-Agent: GalleryDav/1.0 (Android)\r\n");
            head.append("Accept: */*\r\n");
            head.append("Connection: close\r\n");
            if (body != null) {
                head.append("Content-Type: ")
                        .append(contentType == null ? "application/octet-stream" : contentType)
                        .append("\r\n");
                head.append("Content-Length: ").append(Math.max(bodyLen, 0)).append("\r\n");
            }
            if (extraHeaders != null) {
                for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                    head.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
            }
            head.append("\r\n");

            OutputStream out = io.getOutputStream();
            out.write(head.toString().getBytes(StandardCharsets.UTF_8));
            if (body != null) {
                byte[] buf = new byte[64 * 1024];
                long left = bodyLen;
                int n;
                while (left > 0 && (n = body.read(buf, 0, (int) Math.min(buf.length, left))) > 0) {
                    out.write(buf, 0, n);
                    left -= n;
                }
            }
            out.flush();

            InputStream in = new BufferedInputStream(io.getInputStream(), 8192);
            String statusLine = readLine(in);
            if (statusLine == null || statusLine.isEmpty()) {
                throw new IOException("服务器没有返回状态行");
            }
            int code = 0;
            String reason = "";
            String[] parts = statusLine.split(" ", 3);
            if (parts.length >= 2) {
                try {
                    code = Integer.parseInt(parts[1].trim());
                } catch (NumberFormatException ignored) {
                }
                if (parts.length >= 3) {
                    reason = parts[2];
                }
            }

            Map<String, String> headers = new LinkedHashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(line.substring(0, idx).trim(), line.substring(idx + 1).trim());
                }
            }

            Conn conn = new Conn(code, reason, headers, in, socket, ssl);
            ok = true;
            return conn;
        } finally {
            if (!ok) {
                try {
                    if (ssl != null) {
                        ssl.close();
                    }
                } catch (Throwable ignored) {
                }
                try {
                    socket.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String shortSnippet(String raw) {
        String s = raw == null ? "" : raw.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    private static long parseLong(String s, long def) {
        if (s == null) {
            return def;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    /** 解 Transfer-Encoding: chunked 的正文（有上限，用于 PROPFIND）。 */
    private static void readChunked(InputStream in, ByteArrayOutputStream out, int max)
            throws IOException {
        while (true) {
            int size = readChunkSize(in);
            if (size <= 0) {
                return;
            }
            int left = size;
            byte[] buf = new byte[4096];
            while (left > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, left));
                if (n < 0) {
                    return;
                }
                int keep = Math.min(n, max - out.size());
                if (keep > 0) {
                    out.write(buf, 0, keep);
                }
                left -= n;
            }
            readLine(in);
            if (out.size() >= max) {
                return;
            }
        }
    }

    /** 解 chunked 并直接写进 sink（无上限，用于 GET 下载）。 */
    private static long copyChunked(InputStream in, OutputStream sink) throws IOException {
        long total = 0;
        byte[] buf = new byte[64 * 1024];
        while (true) {
            int size = readChunkSize(in);
            if (size <= 0) {
                return total;
            }
            int left = size;
            while (left > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, left));
                if (n < 0) {
                    return total;
                }
                sink.write(buf, 0, n);
                total += n;
                left -= n;
            }
            readLine(in);
        }
    }

    private static int readChunkSize(InputStream in) throws IOException {
        String sizeLine = readLine(in);
        if (sizeLine == null) {
            return -1;
        }
        int semi = sizeLine.indexOf(';');
        if (semi >= 0) {
            sizeLine = sizeLine.substring(0, semi);
        }
        sizeLine = sizeLine.trim();
        if (sizeLine.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(sizeLine, 16);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(96);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                int len = sb.length();
                if (len > 0 && sb.charAt(len - 1) == '\r') {
                    sb.setLength(len - 1);
                }
                return sb.toString();
            }
            sb.append((char) c);
            if (sb.length() > 8192) {
                break;
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    static String header(Map<String, String> headers, String name) {
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name)) {
                return e.getValue();
            }
        }
        return null;
    }

    static boolean isSuccess(int code) {
        return code >= 200 && code < 300;
    }

    static String describe(int code, String reason) {
        return "HTTP " + code + (reason == null || reason.isEmpty()
                ? ""
                : " " + reason.toUpperCase(Locale.US));
    }
}
