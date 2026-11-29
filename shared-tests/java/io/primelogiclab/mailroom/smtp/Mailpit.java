package io.primelogiclab.mailroom.smtp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A running Mailpit, reached through its API: {@code MAILPIT_API} (such as {@code http://localhost:8025}) and
 * {@code MAILPIT_SMTP_PORT} (1025 by default). Plain {@link HttpURLConnection} and a small reader for the two JSON
 * fields needed, so the Java 8 set's tests need nothing more.
 */
final class Mailpit {

    private static final Pattern TOTAL = Pattern.compile("\"total\"\\s*:\\s*(\\d+)");
    private static final Pattern BCC = Pattern.compile("\"Bcc\"\\s*:\\s*\\[(.*?)\\]");
    private static final Pattern ADDRESS = Pattern.compile("\"Address\"\\s*:\\s*\"([^\"]*)\"");

    private Mailpit() {
    }

    static String api() {
        String api = System.getenv("MAILPIT_API");
        if (api == null || api.trim().isEmpty()) {
            throw new IllegalStateException("MAILPIT_API is not set");
        }
        return api.endsWith("/") ? api.substring(0, api.length() - 1) : api;
    }

    /** The SMTP host: the API's host. */
    static String host() {
        return URI.create(api()).getHost();
    }

    static int smtpPort() {
        String port = System.getenv("MAILPIT_SMTP_PORT");
        return port == null || port.trim().isEmpty() ? 1025 : Integer.parseInt(port.trim());
    }

    /** Deletes every message. */
    static void clear() {
        request("DELETE", "/api/v1/messages");
    }

    /** The latest message's source, as Mailpit stored it. */
    static byte[] latestRaw() {
        return request("GET", "/api/v1/message/latest/raw");
    }

    /** The latest message's Bcc addresses: the envelope recipients that aren't in its headers. */
    static List<String> latestBcc() {
        String json = new String(request("GET", "/api/v1/message/latest"), StandardCharsets.UTF_8);
        List<String> addresses = new ArrayList<String>();
        Matcher bcc = BCC.matcher(json);
        if (bcc.find()) {
            Matcher address = ADDRESS.matcher(bcc.group(1));
            while (address.find()) {
                addresses.add(address.group(1));
            }
        }
        return addresses;
    }

    /** Waits up to 5 seconds until Mailpit holds {@code count} messages. */
    static void awaitCount(int count) {
        long deadline = System.nanoTime() + 5000000000L;
        int total = -1;
        while (System.nanoTime() < deadline) {
            Matcher matcher = TOTAL.matcher(new String(request("GET", "/api/v1/messages?limit=1"),
                    StandardCharsets.UTF_8));
            total = matcher.find() ? Integer.parseInt(matcher.group(1)) : -1;
            if (total >= count) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("Mailpit holds " + total + " messages, not " + count);
    }

    private static byte[] request(String method, String path) {
        try {
            HttpURLConnection connection = (HttpURLConnection) new URL(api() + path).openConnection();
            connection.setRequestMethod(method);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(10000);
            int status = connection.getResponseCode();
            if (status / 100 != 2) {
                throw new AssertionError("Mailpit answered " + status + " to " + method + " " + path);
            }
            InputStream in = connection.getInputStream();
            try {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                for (int n; (n = in.read(buffer)) > 0; ) {
                    body.write(buffer, 0, n);
                }
                return body.toByteArray();
            } finally {
                in.close();
            }
        } catch (IOException e) {
            throw new IllegalStateException("can't reach Mailpit at " + api(), e);
        }
    }
}
