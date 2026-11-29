package io.primelogiclab.mailroom.smtp;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/**
 * Self-signed certificates, each made once per JVM by the running JDK's {@code keytool} in a temporary folder, so no
 * key is ever committed and none expires: {@link #get()} names {@code localhost} and {@code 127.0.0.1},
 * {@link #otherHost()} only {@code mail.other.test}. The server side gets an {@link SSLContext} with the key; the
 * client side a socket factory that trusts that certificate and nothing else.
 */
final class TestTls {

    private static final char[] PASSWORD = "changeit".toCharArray();
    private static TestTls localhost;
    private static TestTls otherHost;

    private final SSLContext server;
    private final SSLSocketFactory client;

    private TestTls(SSLContext server, SSLSocketFactory client) {
        this.server = server;
        this.client = client;
    }

    /** The certificate for {@code localhost} and {@code 127.0.0.1}. */
    static synchronized TestTls get() {
        if (localhost == null) {
            localhost = create("SAN=dns:localhost,ip:127.0.0.1");
        }
        return localhost;
    }

    /** A certificate for {@code mail.other.test} only, to see the host name checked. */
    static synchronized TestTls otherHost() {
        if (otherHost == null) {
            otherHost = create("SAN=dns:mail.other.test");
        }
        return otherHost;
    }

    /** The server's context, holding the key. */
    SSLContext server() {
        return server;
    }

    /** Client sockets that trust the test certificate only. */
    SSLSocketFactory client() {
        return client;
    }

    private static TestTls create(String san) {
        try {
            File dir = File.createTempFile("mailroom-smtp-tls", "");
            if (!dir.delete() || !dir.mkdir()) {
                throw new IOException("can't make " + dir);
            }
            dir.deleteOnExit();
            File store = new File(dir, "server.p12");
            store.deleteOnExit();
            keytool(store, san);

            KeyStore keys = KeyStore.getInstance("PKCS12");
            InputStream in = new FileInputStream(store);
            try {
                keys.load(in, PASSWORD);
            } finally {
                in.close();
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keys, PASSWORD);
            SSLContext server = SSLContext.getInstance("TLS");
            server.init(kmf.getKeyManagers(), null, null);

            Certificate certificate = keys.getCertificate("smtp");
            KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
            trusted.load(null, null);
            trusted.setCertificateEntry("smtp", certificate);
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trusted);
            SSLContext client = SSLContext.getInstance("TLS");
            client.init(null, tmf.getTrustManagers(), null);
            return new TestTls(server, client.getSocketFactory());
        } catch (IOException e) {
            throw new IllegalStateException("can't make the test certificate", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("can't make the test certificate", e);
        }
    }

    private static void keytool(File store, String san) throws IOException {
        File bin = new File(System.getProperty("java.home"), "bin");
        File keytool = new File(bin, "keytool.exe");
        if (!keytool.isFile()) {
            keytool = new File(bin, "keytool");
        }
        List<String> command = Arrays.asList(keytool.getPath(), "-genkeypair", "-noprompt", "-alias", "smtp",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "3650", "-dname", "CN=localhost",
                "-ext", san, "-storetype", "PKCS12", "-keystore", store.getPath(),
                "-storepass", new String(PASSWORD), "-keypass", new String(PASSWORD));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        InputStream in = process.getInputStream();
        byte[] buffer = new byte[4096];
        for (int n; (n = in.read(buffer)) > 0; ) {
            output.write(buffer, 0, n);
        }
        try {
            if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("keytool failed: " + output.toString("UTF-8"));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while keytool ran", e);
        }
    }
}
