package io.primelogiclab.mailroom.smtp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSocket;

/**
 * An SMTP server on loopback for tests: plain, STARTTLS or SMTPS with {@link TestTls}'s certificate, optional
 * {@code AUTH PLAIN} and {@code AUTH LOGIN}, and every accepted message recorded with its envelope and raw bytes. It
 * can stall (accept the connection and never greet), take a fixed reply for any command (and for the greeting and
 * the end of data), refuse chosen recipients, drop a connection after a number of messages, and drop or stall in
 * the middle of DATA or after its end.
 */
final class FakeSmtpServer implements AutoCloseable {

    /** How clients reach it. */
    enum Mode {
        /** Plain SMTP; {@code STARTTLS} isn't offered. */
        PLAIN,
        /** Plain SMTP offering {@code STARTTLS}. */
        STARTTLS,
        /** TLS from the first byte. */
        SMTPS
    }

    /** A message the server accepted. */
    static final class Received {

        final String envelopeFrom;
        final List<String> recipients;
        final byte[] data;
        final boolean tls;
        final String user;
        final List<String> commands;
        /** Which connection carried it: 1 for the server's first, and so on. */
        final int connection;

        Received(String envelopeFrom, List<String> recipients, byte[] data, boolean tls, String user,
                List<String> commands, int connection) {
            this.connection = connection;
            this.envelopeFrom = envelopeFrom;
            this.recipients = Collections.unmodifiableList(new ArrayList<String>(recipients));
            this.data = data;
            this.tls = tls;
            this.user = user;
            this.commands = Collections.unmodifiableList(new ArrayList<String>(commands));
        }

        String text() {
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    private final Mode mode;
    private final TestTls tls;
    private final ServerSocket listener;
    private final List<Socket> sockets = new CopyOnWriteArrayList<Socket>();
    private final List<Received> received = new CopyOnWriteArrayList<Received>();
    private final Map<String, String> replies = new ConcurrentHashMap<String, String>();
    private final Set<String> rejected = ConcurrentHashMap.<String>newKeySet();
    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicInteger queued = new AtomicInteger();
    private volatile String user;
    private volatile String password;
    private volatile boolean stall;
    private volatile int closeAfter;
    private volatile DataFault dataFault = DataFault.NONE;

    /** What goes wrong with DATA. */
    private enum DataFault {
        NONE, DROP_DURING, DROP_AFTER, STALL_AFTER
    }

    private FakeSmtpServer(Mode mode, TestTls tls) throws IOException {
        this.mode = mode;
        this.tls = tls;
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        this.listener = mode == Mode.SMTPS
                ? tls.server().getServerSocketFactory().createServerSocket(0, 50, loopback)
                : new ServerSocket(0, 50, loopback);
        Thread acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                accept();
            }
        }, "fake-smtp-accept-" + listener.getLocalPort());
        acceptor.setDaemon(true);
        acceptor.start();
    }

    static FakeSmtpServer start(Mode mode) {
        return start(mode, TestTls.get());
    }

    /** Starts with another certificate than the one for {@code localhost} and {@code 127.0.0.1}. */
    static FakeSmtpServer start(Mode mode, TestTls tls) {
        try {
            return new FakeSmtpServer(mode, tls);
        } catch (IOException e) {
            throw new IllegalStateException("can't start the fake SMTP server", e);
        }
    }

    int port() {
        return listener.getLocalPort();
    }

    /** Requires this login before {@code MAIL}; {@code AUTH} is offered only over TLS, or always in plain mode. */
    FakeSmtpServer requireLogin(String user, String password) {
        this.user = user;
        this.password = password;
        return this;
    }

    /** Accepts connections but never greets, so a client's read times out. */
    FakeSmtpServer stall(boolean stall) {
        this.stall = stall;
        return this;
    }

    /**
     * Answers every {@code verb} command (such as {@code RCPT}) with {@code reply} instead of the usual one; the verb
     * {@code GREETING} replaces the greeting (a failing one is followed by a close), and {@code .} the reply to the end
     * of data (a failing one means the message wasn't taken).
     */
    FakeSmtpServer reply(String verb, String reply) {
        replies.put(verb.toUpperCase(Locale.ROOT), reply);
        return this;
    }

    /** Answers {@code RCPT} to this address with {@code 550 5.1.1}. */
    FakeSmtpServer rejectRecipient(String address) {
        rejected.add(address.toLowerCase(Locale.ROOT));
        return this;
    }

    /**
     * After this many messages on one connection, answers the next {@code MAIL} with {@code 421 4.7.0} and closes
     * the connection; 0 for never.
     */
    FakeSmtpServer closeAfter(int messages) {
        this.closeAfter = messages;
        return this;
    }

    /** Closes the connection after the first line of the message body. */
    FakeSmtpServer dropDuringData() {
        this.dataFault = DataFault.DROP_DURING;
        return this;
    }

    /** Takes the end-of-data dot, records the message, then closes without a reply. */
    FakeSmtpServer dropAfterData() {
        this.dataFault = DataFault.DROP_AFTER;
        return this;
    }

    /** Takes the end-of-data dot, records the message, and never replies. */
    FakeSmtpServer stallAfterData() {
        this.dataFault = DataFault.STALL_AFTER;
        return this;
    }

    /** Back to normal: no fixed replies, refused recipients, limits, stalls or DATA faults; the login stays. */
    FakeSmtpServer clearFaults() {
        replies.clear();
        rejected.clear();
        closeAfter = 0;
        stall = false;
        dataFault = DataFault.NONE;
        return this;
    }

    List<Received> received() {
        return received;
    }

    Received last() {
        if (received.isEmpty()) {
            throw new AssertionError("the fake SMTP server received no message");
        }
        return received.get(received.size() - 1);
    }

    int connections() {
        return connections.get();
    }

    @Override
    public void close() {
        try {
            listener.close();
        } catch (IOException e) {
            // closing anyway
        }
        for (Socket socket : sockets) {
            closeQuietly(socket);
        }
    }

    private void accept() {
        while (!listener.isClosed()) {
            final Socket socket;
            try {
                socket = listener.accept();
            } catch (IOException e) {
                return;
            }
            final int number = connections.incrementAndGet();
            sockets.add(socket);
            Thread handler = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        serve(socket, number);
                    } catch (IOException e) {
                        // the client went away or the handshake failed
                    } finally {
                        closeQuietly(socket);
                        sockets.remove(socket);
                    }
                }
            }, "fake-smtp-" + listener.getLocalPort() + "-" + connections.get());
            handler.setDaemon(true);
            handler.start();
        }
    }

    private void serve(Socket socket, int number) throws IOException {
        if (stall) {
            InputStream in = socket.getInputStream();
            while (in.read() >= 0) {
                // wait for the client to give up
            }
            return;
        }
        Session session = new Session(socket, mode == Mode.SMTPS, number);
        String greeting = replies.get("GREETING");
        session.send(greeting != null ? greeting : "220 fake.test ESMTP ready");
        if (greeting != null && !greeting.startsWith("2")) {
            return;
        }
        for (String line; (line = session.readLine()) != null; ) {
            String verb = verb(line);
            session.commands.add(verb);
            String fixed = replies.get(verb);
            if (fixed != null) {
                session.send(fixed);
                if (verb.equals("QUIT")) {
                    return;
                }
                continue;
            }
            if (verb.equals("EHLO")) {
                session.ehlo();
            } else if (verb.equals("HELO")) {
                session.send("250 fake.test");
            } else if (verb.equals("STARTTLS")) {
                session.startTls();
            } else if (verb.equals("AUTH")) {
                session.auth(line);
            } else if (verb.equals("MAIL")) {
                if (closeAfter > 0 && session.messages >= closeAfter) {
                    session.send("421 4.7.0 too many messages on this connection, closing");
                    return;
                }
                session.mail(line);
            } else if (verb.equals("RCPT")) {
                session.rcpt(line);
            } else if (verb.equals("DATA")) {
                session.data();
            } else if (verb.equals("RSET")) {
                session.reset();
                session.send("250 2.0.0 OK");
            } else if (verb.equals("NOOP")) {
                session.send("250 2.0.0 OK");
            } else if (verb.equals("QUIT")) {
                session.send("221 2.0.0 bye");
                return;
            } else {
                session.send("502 5.5.2 command not recognized");
            }
        }
    }

    private static String verb(String line) {
        int space = line.indexOf(' ');
        return (space < 0 ? line : line.substring(0, space)).toUpperCase(Locale.ROOT);
    }

    /** The text inside the first {@code <...>} of a MAIL or RCPT line. */
    private static String path(String line) {
        int open = line.indexOf('<');
        int close = line.indexOf('>', open + 1);
        return open < 0 || close < 0 ? "" : line.substring(open + 1, close);
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            // closing anyway
        }
    }

    /** One connection's state. */
    private final class Session {

        private Socket socket;
        private InputStream in;
        private OutputStream out;
        private boolean tls;
        private final int number;
        int messages;
        private String loggedIn;
        private String from;
        private final List<String> recipients = new ArrayList<String>();
        final List<String> commands = new ArrayList<String>();

        Session(Socket socket, boolean tls, int number) throws IOException {
            use(socket);
            this.tls = tls;
            this.number = number;
        }

        private void use(Socket socket) throws IOException {
            this.socket = socket;
            this.in = socket.getInputStream();
            this.out = socket.getOutputStream();
        }

        void send(String reply) throws IOException {
            out.write((reply + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        /** A line without its line end, or {@code null} at the end of the stream. */
        String readLine() throws IOException {
            byte[] line = readLineBytes();
            return line == null ? null : new String(line, StandardCharsets.UTF_8);
        }

        /** Reads byte by byte, so nothing past the line is taken from the stream before a TLS handshake. */
        private byte[] readLineBytes() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            for (int b; (b = in.read()) >= 0; ) {
                if (b == '\n') {
                    byte[] bytes = line.toByteArray();
                    int length = bytes.length > 0 && bytes[bytes.length - 1] == '\r' ? bytes.length - 1
                            : bytes.length;
                    byte[] trimmed = new byte[length];
                    System.arraycopy(bytes, 0, trimmed, 0, length);
                    return trimmed;
                }
                line.write(b);
            }
            return line.size() == 0 ? null : line.toByteArray();
        }

        void ehlo() throws IOException {
            reset();
            List<String> lines = new ArrayList<String>();
            lines.add("fake.test");
            if (mode == Mode.STARTTLS && !tls) {
                lines.add("STARTTLS");
            }
            if (user != null && (tls || mode == Mode.PLAIN)) {
                lines.add("AUTH PLAIN LOGIN");
            }
            lines.add("8BITMIME");
            for (int i = 0; i < lines.size(); i++) {
                send("250" + (i < lines.size() - 1 ? "-" : " ") + lines.get(i));
            }
        }

        void startTls() throws IOException {
            if (mode != Mode.STARTTLS || tls) {
                send("502 5.5.1 STARTTLS not available");
                return;
            }
            send("220 2.0.0 ready to start TLS");
            SSLSocket secure = (SSLSocket) FakeSmtpServer.this.tls.server().getSocketFactory()
                    .createSocket(socket, "127.0.0.1", socket.getPort(), true);
            secure.setUseClientMode(false);
            secure.startHandshake();
            sockets.add(secure);
            use(secure);
            tls = true;
            loggedIn = null;
            reset();
        }

        void auth(String line) throws IOException {
            String[] words = line.split(" ");
            String mechanism = words.length > 1 ? words[1].toUpperCase(Locale.ROOT) : "";
            if (user == null || !tls && mode != Mode.PLAIN) {
                send("503 5.5.1 AUTH not available");
                return;
            }
            String name;
            String secret;
            if (mechanism.equals("PLAIN")) {
                String initial = words.length > 2 ? words[2] : null;
                if (initial == null) {
                    send("334 ");
                    initial = readLine();
                }
                String[] parts = decode(initial).split("\u0000", -1);
                if (parts.length != 3) {
                    send("501 5.5.2 malformed PLAIN response");
                    return;
                }
                name = parts[1];
                secret = parts[2];
            } else if (mechanism.equals("LOGIN")) {
                send("334 VXNlcm5hbWU6");
                name = decode(readLine());
                send("334 UGFzc3dvcmQ6");
                secret = decode(readLine());
            } else {
                send("504 5.5.4 mechanism not supported");
                return;
            }
            if (user.equals(name) && password.equals(secret)) {
                loggedIn = name;
                send("235 2.7.0 authentication succeeded");
            } else {
                send("535 5.7.8 authentication credentials invalid");
            }
        }

        void mail(String line) throws IOException {
            if (user != null && loggedIn == null) {
                send("530 5.7.0 authentication required");
                return;
            }
            reset();
            from = path(line);
            send("250 2.1.0 OK");
        }

        void rcpt(String line) throws IOException {
            if (from == null) {
                send("503 5.5.1 MAIL first");
                return;
            }
            String recipient = path(line);
            if (rejected.contains(recipient.toLowerCase(Locale.ROOT))) {
                send("550 5.1.1 no such user here");
                return;
            }
            recipients.add(recipient);
            send("250 2.1.5 OK");
        }

        void data() throws IOException {
            if (recipients.isEmpty()) {
                send("554 5.5.1 no valid recipients");
                return;
            }
            send("354 end data with <CR><LF>.<CR><LF>");
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            for (byte[] line; (line = readLineBytes()) != null; ) {
                if (line.length == 1 && line[0] == '.') {
                    String fixed = replies.get(".");
                    if (fixed != null) {
                        send(fixed);
                        reset();
                        return;
                    }
                    received.add(new Received(from, recipients, data.toByteArray(), tls, loggedIn, commands,
                            number));
                    messages++;
                    if (dataFault == DataFault.DROP_AFTER) {
                        socket.close();
                        throw new SocketException("dropped after the end of data");
                    }
                    if (dataFault == DataFault.STALL_AFTER) {
                        while (in.read() >= 0) {
                            // wait for the client to give up
                        }
                        throw new SocketException("the client gave up after the end of data");
                    }
                    send("250 2.0.0 OK queued as FAKE" + queued.incrementAndGet());
                    reset();
                    return;
                }
                if (dataFault == DataFault.DROP_DURING) {
                    socket.close();
                    throw new SocketException("dropped during the message body");
                }
                int skip = line.length > 0 && line[0] == '.' ? 1 : 0;
                data.write(line, skip, line.length - skip);
                data.write('\r');
                data.write('\n');
            }
            throw new SocketException("the client closed the connection during DATA");
        }

        void reset() {
            from = null;
            recipients.clear();
        }

        private String decode(String base64) {
            return new String(Base64.getDecoder().decode(base64.trim()), StandardCharsets.UTF_8);
        }
    }
}
