package com.richasingh.apigateway.gateway.routing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A raw-socket HTTP/1.1 backend that loses connections on purpose, so the gateway's handling of each transport
 * failure can be tested deterministically instead of by racing a process kill. Bound to {@code 127.0.0.1} on a free
 * port. Connections are kept alive between requests; the request's path decides what happens:
 *
 * <ul>
 *   <li>ending in {@code /ok}: {@code 200} with a small body; the connection stays open for the next request.</li>
 *   <li>ending in {@code /reset-before-response}: the request is read, then the connection is reset (TCP RST, via
 *       {@code SO_LINGER 0}) without a byte of response.</li>
 *   <li>ending in {@code /close-before-response}: the request is read, then the connection is closed normally (FIN)
 *       without a response.</li>
 *   <li>ending in {@code /reset-mid-body}: status, headers announcing {@link #ANNOUNCED_LENGTH} bytes and the first
 *       {@link #PARTIAL_BODY} are sent, then after {@link #MID_BODY_PAUSE_MS} the connection is reset.</li>
 * </ul>
 */
public final class DroppingBackend implements AutoCloseable {

    public static final String PARTIAL_BODY = "partial-body-from-backend;";
    public static final int ANNOUNCED_LENGTH = 100_000;
    public static final long MID_BODY_PAUSE_MS = 500;

    private final ServerSocket server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger connections = new AtomicInteger();

    DroppingBackend() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        executor.execute(this::acceptLoop);
    }

    public int port() {
        return server.getLocalPort();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port();
    }

    /** Requests received (fully read) since start. */
    public int requests() {
        return requests.get();
    }

    /** Connections accepted since start. */
    public int connections() {
        return connections.get();
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                connections.incrementAndGet();
                executor.execute(() -> serve(socket));
            } catch (IOException ex) {
                return; // closed
            }
        }
    }

    private void serve(Socket socket) {
        try (socket) {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            while (true) {
                String head = readHead(in);
                if (head == null) {
                    return; // the gateway closed the connection
                }
                requests.incrementAndGet();
                String path = head.substring(0, head.indexOf("\r\n")).split(" ")[1];
                if (path.endsWith("/reset-before-response")) {
                    reset(socket);
                    return;
                }
                if (path.endsWith("/close-before-response")) {
                    return; // normal close by try-with-resources
                }
                if (path.endsWith("/reset-mid-body")) {
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: "
                            + ANNOUNCED_LENGTH + "\r\n\r\n" + PARTIAL_BODY).getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    Thread.sleep(MID_BODY_PAUSE_MS);
                    reset(socket);
                    return;
                }
                byte[] body = "ok".getBytes(StandardCharsets.US_ASCII);
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: " + body.length
                        + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(body);
                out.flush();
            }
        } catch (IOException ex) {
            // The gateway went away; nothing to do.
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** Closes with {@code SO_LINGER 0}, which makes the operating system send a TCP RST instead of a FIN. */
    private static void reset(Socket socket) throws IOException {
        socket.setSoLinger(true, 0);
        socket.close();
    }

    /** Reads one request head (request line and headers; the tests send no bodies), or {@code null} at EOF. */
    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        while (matched < end.length) {
            int next = in.read();
            if (next < 0) {
                return null;
            }
            head.write(next);
            matched = next == end[matched] ? matched + 1 : (next == '\r' ? 1 : 0);
        }
        return head.toString(StandardCharsets.US_ASCII);
    }

    @Override
    public void close() throws IOException {
        server.close();
        executor.shutdownNow();
    }
}
