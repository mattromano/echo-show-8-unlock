package com.livingroomtv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Small HTTP helper. Errors never carry the URL or token (the Hue key is part of Hue URLs). */
final class Net {
    static String request(String method, String url, String body, int timeoutMs) throws IOException {
        return request(method, url, body, timeoutMs, null);
    }

    /** GET with a bearer token (Home Assistant). */
    static String get(String url, String token) throws IOException { return request("GET", url, null, 4000, token); }

    static String request(String method, String url, String body, int timeoutMs, String token) throws IOException {
        HttpURLConnection c;
        try { c = (HttpURLConnection) new URL(url).openConnection(); }
        catch (Exception e) { throw new IOException("bad url"); }
        try {
            c.setConnectTimeout(Math.min(timeoutMs, 4000));
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod(method);
            if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
            if (body != null) {
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(b.length);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = c.getOutputStream()) { o.write(b); }
            }
            int code = c.getResponseCode();
            if (code / 100 != 2) throw new IOException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return out.toString("UTF-8");
            }
        } catch (IOException e) {
            throw new IOException(e.getClass().getSimpleName() + (e.getMessage() != null && e.getMessage().startsWith("HTTP") ? " " + e.getMessage() : ""));
        } finally {
            c.disconnect();
        }
    }
}
