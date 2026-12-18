package com.ljk.wbmobile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One request per socket. Callers authenticate after readHead and before reading a body. */
final class GatewayRequest {
    static final int BODY_LIMIT = 4 * 1024 * 1024;
    private static final int HEAD_LIMIT = 32768;
    private static final int LINE_LIMIT = 8192;
    private static final int HEADER_COUNT = 64;
    private static final java.util.regex.Pattern DECIMAL = java.util.regex.Pattern.compile("[0-9]+");
    private static final java.util.regex.Pattern HEX = java.util.regex.Pattern.compile("[0-9a-fA-F]+");
    final String method, path, query;
    final Map<String, String> headers = new HashMap<>();

    static final class Invalid extends IOException {
        final int status;
        Invalid(int status) { super("Invalid HTTP request"); this.status = status; }
    }

    static ThreadPoolExecutor workers(int max, String name) {
        return new ThreadPoolExecutor(0, max, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
    }

    private GatewayRequest(String method, String target) {
        this.method = method;
        int q = target.indexOf('?');
        path = q < 0 ? target : target.substring(0, q);
        query = q < 0 ? "" : target.substring(q);
    }

    static GatewayRequest readHead(InputStream in) throws IOException {
        String first = line(in);
        String[] parts = first.split(" ", -1);
        if (parts.length != 3 || !parts[0].matches("[A-Z]{1,16}")
                || !parts[1].startsWith("/") || parts[1].contains("#") || parts[1].contains("\\")
                || !("HTTP/1.1".equals(parts[2]) || "HTTP/1.0".equals(parts[2]))) throw new Invalid(400);
        GatewayRequest r = new GatewayRequest(parts[0], parts[1]);
        int total = first.length() + 2;
        for (int count = 0; ; count++) {
            String h = line(in);
            total += h.length() + 2;
            if (total > HEAD_LIMIT) throw new Invalid(431);
            if (h.isEmpty()) break;
            if (count >= HEADER_COUNT) throw new Invalid(431);
            int colon = h.indexOf(':');
            if (colon < 1) throw new Invalid(400);
            String name = h.substring(0, colon).toLowerCase(Locale.ROOT);
            if (!name.matches("[a-z0-9!#$%&'*+.^_|~-]+")
                    || r.headers.put(name, h.substring(colon + 1).trim()) != null) throw new Invalid(400);
        }
        return r;
    }

    boolean localHost(int port) {
        String host = headers.get("host");
        return ("127.0.0.1:" + port).equals(host) || ("localhost:" + port).equalsIgnoreCase(host);
    }

    byte[] readBody(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        copyBody(in, bytes, BODY_LIMIT);
        return bytes.toByteArray();
    }

    int copyBody(InputStream in, OutputStream out, int max) throws IOException {
        String encoding = headers.get("transfer-encoding");
        String length = headers.get("content-length");
        if (encoding != null && (length != null || !"chunked".equalsIgnoreCase(encoding)))
            throw new Invalid(400);
        byte[] buffer = new byte[16384];
        int total = 0, chunks = 0, overhead = 0;
        while (true) {
            String size = length == null ? "0" : length;
            if (encoding != null) {
                size = line(in);
                overhead += size.length() + 4;
                if (++chunks > 65536 || overhead > 1024 * 1024) throw new Invalid(413);
                int ext = size.indexOf(';');
                if (ext >= 0) size = size.substring(0, ext);
            }
            if (!(encoding == null ? DECIMAL : HEX).matcher(size).matches()) throw new Invalid(400);
            long count;
            try {
                count = Long.parseLong(size, encoding == null ? 10 : 16);
            } catch (NumberFormatException overflow) {
                throw new Invalid(413);
            }
            if (count > max - total) throw new Invalid(413);
            if (count == 0) {
                if (encoding != null && !line(in).isEmpty()) throw new Invalid(400);
                return total;
            }
            while (count > 0) {
                int n = in.read(buffer, 0, (int) Math.min(count, buffer.length));
                if (n < 1) throw new Invalid(400);
                out.write(buffer, 0, n);
                count -= n;
                total += n;
            }
            if (encoding == null) return total;
            if (!line(in).isEmpty()) throw new Invalid(400);
        }
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(80);
        for (;;) {
            int b = in.read();
            if (b == '\r') {
                if (in.read() != '\n') throw new Invalid(400);
                return new String(bytes.toByteArray(), StandardCharsets.ISO_8859_1);
            }
            if (b < 32 || b == 127) throw new Invalid(400);
            if (bytes.size() >= LINE_LIMIT) throw new Invalid(431);
            bytes.write(b);
        }
    }
}
