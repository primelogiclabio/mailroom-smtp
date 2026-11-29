package io.primelogiclab.mailroom.smtp;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Trust for the certificate Mailpit makes at start ({@code MP_SMTP_TLS_CERT=sans:localhost}): one STARTTLS handshake
 * that accepts whatever Mailpit shows and keeps it, then a socket factory that trusts that certificate and nothing
 * else. The transport's own connections still check it and the host name as usual.
 */
final class MailpitTls {

    private static SSLSocketFactory trusted;

    private MailpitTls() {
    }

    static synchronized SSLSocketFactory trust(String host, int port) {
        if (trusted == null) {
            trusted = trusting(fetch(host, port));
        }
        return trusted;
    }

    private static X509Certificate fetch(String host, int port) {
        final X509Certificate[] seen = new X509Certificate[1];
        try {
            Socket plain = new Socket(host, port);
            try {
                plain.setSoTimeout(10000);
                InputStream in = plain.getInputStream();
                OutputStream out = plain.getOutputStream();
                expect(in, "220");
                out.write("EHLO mailroom-test\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                expect(in, "250");
                out.write("STARTTLS\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                expect(in, "220");
                SSLContext context = SSLContext.getInstance("TLS");
                context.init(null, new TrustManager[] {new X509TrustManager() {
                    @Override
                    public void checkClientTrusted(X509Certificate[] chain, String authType) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public void checkServerTrusted(X509Certificate[] chain, String authType) {
                        seen[0] = chain[0];
                    }

                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[0];
                    }
                }}, null);
                SSLSocket tls = (SSLSocket) context.getSocketFactory().createSocket(plain, host, port, true);
                tls.startHandshake();
                tls.close();
            } finally {
                plain.close();
            }
        } catch (IOException e) {
            throw new IllegalStateException("can't fetch Mailpit's certificate", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("can't fetch Mailpit's certificate", e);
        }
        if (seen[0] == null) {
            throw new IllegalStateException("Mailpit showed no certificate");
        }
        return seen[0];
    }

    private static SSLSocketFactory trusting(X509Certificate certificate) {
        try {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            store.setCertificateEntry("mailpit", certificate);
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, tmf.getTrustManagers(), null);
            return context.getSocketFactory();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Reads a reply, every line of it, and checks its code. */
    private static void expect(InputStream in, String code) throws IOException {
        while (true) {
            StringBuilder line = new StringBuilder();
            for (int b; (b = in.read()) != '\n'; ) {
                if (b < 0) {
                    throw new IOException("Mailpit closed the connection");
                }
                line.append((char) b);
            }
            if (!line.toString().startsWith(code)) {
                throw new IOException("Mailpit answered " + line.toString().trim() + ", not " + code);
            }
            if (line.length() < 4 || line.charAt(3) != '-') {
                return;
            }
        }
    }
}
