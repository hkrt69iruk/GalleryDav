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
 * 只实现同步需要的最小子集：固定 Content-Length 请求体、读状态行/头部/一小段正文。
 */
final class DavHttp {

    private static final int CONNECT_TIMEOUT = 15000;
    private static final int READ_TIMEOUT = 180000;
    private static final int SNIPPET_MAX = 512;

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
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase(name)) {
                    return e.getValue();
                }
            }
            return null;
        }
    }

    private DavHttp() {
    }

    static Resp request(String method, String urlStr, Map<String, String> extraHeaders,
                        String authHeader, InputStream body, long bodyLen, String contentType)
            throws IOException {
        return request(method, urlStr, extraHeaders, authHeader, body, bodyLen, contentType, 0);
    }

    /** maxBody > 0 时把响应正文完整读出来（上限 maxBody 字节），用于 PROPFIND 的 multistatus。 */
    static Resp request(String method, String urlStr, Map<String, String> extraHeaders,
                        String authHeader, InputStream body, long bodyLen, String contentType,
                        int maxBody) throws IOException {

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
        try {
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT);
            socket.setSoTimeout(READ_TIMEOUT);

            Socket io;
            if (tls) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                ssl = (SSLSocket) factory.createSocket(socket, host, port, true);
                SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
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
            head.append("Authorization: ").append(authHeader).append("\r\n");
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

            String snippet = "";
            String fullBody = null;
            String te = header(headers, "Transfer-Encoding");
            boolean chunked = te != null && te.toLowerCase(Locale.US).contains("chunked");

            if (maxBody > 0) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                try {
                    if (chunked) {
                        readChunked(in, bos, maxBody);
                    } else {
                        byte[] buf = new byte[8192];
                        int total = 0;
                        int n;
                        while (total < maxBody
                                && (n = in.read(buf, 0, Math.min(buf.length, maxBody - total))) > 0) {
                            bos.write(buf, 0, n);
                            total += n;
                        }
                    }
                } catch (Throwable ignored) {
                }
                fullBody = new String(bos.toByteArray(), StandardCharsets.UTF_8);
                if (code >= 400) {
                    snippet = shortSnippet(fullBody);
                }
            } else if (code >= 400 || code == 207) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[256];
                int total = 0;
                int n;
                try {
                    while (total < SNIPPET_MAX && (n = in.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                        total += n;
                    }
                } catch (Throwable ignored) {
                }
                snippet = shortSnippet(new String(bos.toByteArray(), StandardCharsets.UTF_8));
            }

            return new Resp(code, reason, new HashMap<>(headers), snippet, fullBody);
        } finally {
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

    private static String shortSnippet(String raw) {
        String s = raw == null ? "" : raw.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    /** 解 Transfer-Encoding: chunked 的正文。 */
    private static void readChunked(InputStream in, ByteArrayOutputStream out, int max)
            throws IOException {
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) {
                return;
            }
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) {
                sizeLine = sizeLine.substring(0, semi);
            }
            sizeLine = sizeLine.trim();
            if (sizeLine.isEmpty()) {
                continue;
            }
            int size;
            try {
                size = Integer.parseInt(sizeLine, 16);
            } catch (NumberFormatException e) {
                return;
            }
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
