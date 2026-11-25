package io.github.fifty280.cluster.pilot.cluster;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A dumb TCP byte-pipe used to simulate API-server connectivity loss:
 * {@link #kill()} severs every proxied connection and the listener (RST, not a
 * graceful close); {@link #restore()} rebinds the same port so the client can
 * reach the still-running backend again. More faithful than mock expectations
 * for exercising reconnect logic.
 */
public final class TcpProxy implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(TcpProxy.class);

  private final int port;
  private final String targetHost;
  private final int targetPort;
  private volatile ServerSocket listener;
  private final List<Socket> sockets = new CopyOnWriteArrayList<>();
  private volatile boolean running;

  public TcpProxy(String targetHost, int targetPort) throws IOException {
    this.targetHost = targetHost;
    this.targetPort = targetPort;
    int reserved;
    try (ServerSocket probe = new ServerSocket(0)) {
      reserved = probe.getLocalPort();
    }
    this.port = reserved;
    restore();
  }

  public int port() {
    return port;
  }

  public String url() {
    return "http://127.0.0.1:" + port;
  }

  /** Sever the listener and every in-flight connection. */
  public synchronized void kill() {
    running = false;
    ServerSocket l = listener;
    listener = null;
    if (l != null) {
      try {
        l.close();
      } catch (IOException ignored) {
      }
    }
    for (Socket s : sockets) {
      closeHard(s);
    }
    sockets.clear();
  }

  /** Rebind the same port and resume proxying. */
  public synchronized void restore() throws IOException {
    if (running) {
      return;
    }
    running = true;
    ServerSocket server = new ServerSocket();
    server.setReuseAddress(true);
    server.bind(new InetSocketAddress("127.0.0.1", port));
    listener = server;
    Thread accept = new Thread(this::acceptLoop, "tcp-proxy-accept-" + port);
    accept.setDaemon(true);
    accept.start();
  }

  private void acceptLoop() {
    while (running) {
      try {
        Socket downstream = listener.accept();
        Socket upstream = new Socket(targetHost, targetPort);
        sockets.add(downstream);
        sockets.add(upstream);
        pump(downstream, upstream);
        pump(upstream, downstream);
      } catch (IOException e) {
        if (running) {
          log.debug("proxy accept failed", e);
        }
        return;
      }
    }
  }

  private void pump(Socket in, Socket out) {
    Thread t = new Thread(() -> {
      try {
        in.getInputStream().transferTo(out.getOutputStream());
      } catch (IOException ignored) {
      } finally {
        closeHard(in);
        closeHard(out);
      }
    });
    t.setDaemon(true);
    t.start();
  }

  private static void closeHard(Socket socket) {
    try {
      socket.setSoLinger(true, 0); // RST, not FIN — a real network cut
      socket.close();
    } catch (IOException ignored) {
    }
  }

  @Override
  public void close() {
    kill();
  }
}
