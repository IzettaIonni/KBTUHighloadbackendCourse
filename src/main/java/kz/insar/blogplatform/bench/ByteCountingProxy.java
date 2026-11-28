package kz.insar.blogplatform.bench;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Plain TCP relay between client and server that counts bytes in both directions.
 * HTTP/2 headers are HPACK-compressed inside binary frames, so the only honest size is what goes over the socket.
 * Used only for the byte pass of the benchmark; latency is measured without it.
 */
class ByteCountingProxy implements AutoCloseable {

    private final ServerSocket serverSocket;

    private final int targetPort;

    private final AtomicLong bytes = new AtomicLong();

    private final ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
        var thread = new Thread(runnable, "byte-counting-proxy");
        thread.setDaemon(true);
        return thread;
    });

    ByteCountingProxy(int targetPort) throws IOException {
        this.targetPort = targetPort;
        this.serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        executor.execute(this::accept);
    }

    int getPort() {
        return serverSocket.getLocalPort();
    }

    long getBytes() {
        return bytes.get();
    }

    private void accept() {
        while (!serverSocket.isClosed()) {
            try {
                var client = serverSocket.accept();
                var server = new Socket(InetAddress.getLoopbackAddress(), targetPort);
                client.setTcpNoDelay(true);
                server.setTcpNoDelay(true);
                executor.execute(() -> pipe(client, server));
                executor.execute(() -> pipe(server, client));
            } catch (IOException e) {
                return;
            }
        }
    }

    private void pipe(Socket from, Socket to) {
        byte[] buffer = new byte[16 * 1024];
        try {
            var in = from.getInputStream();
            var out = to.getOutputStream();
            int read;
            while ((read = in.read(buffer)) != -1) {
                bytes.addAndGet(read);
                out.write(buffer, 0, read);
                out.flush();
            }
        } catch (IOException ignored) {
            // the other side closed the connection
        } finally {
            closeQuietly(from);
            closeQuietly(to);
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    @Override
    public void close() throws IOException {
        serverSocket.close();
        executor.shutdownNow();
    }
}
