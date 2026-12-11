package com.trydent.dashcamsync.core;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** TCP :3333 keepalive: sends {'msg_id':0, 'type':'connect'} every interval, ignores replies, reconnects on drop. */
public final class KeepAlive implements Closeable {
    static final byte[] MSG = "{'msg_id':0, 'type':'connect'}".getBytes(StandardCharsets.US_ASCII);

    private final NetFactory net;
    private final Logger log;
    private final String host;
    private final int port;
    private final int intervalMs;
    private volatile boolean closed;
    private volatile Socket sock;
    private volatile boolean dead;
    public volatile int connects, sends, replyBytes;

    public KeepAlive(NetFactory net, Logger log, String host, int port, int intervalMs) {
        this.net = net;
        this.log = log;
        this.host = host;
        this.port = port;
        this.intervalMs = intervalMs;
    }

    public void start() {
        Thread t = new Thread(this::loop, "keepalive");
        t.setDaemon(true);
        t.start();
    }

    private void loop() {
        boolean warned = false;
        while (!closed) {
            try {
                if (sock == null || dead) {
                    drop();
                    final Socket s = net.openSocket(host, port, 3000);
                    sock = s;
                    dead = false;
                    connects++;
                    log.log("keepalive connected " + host + ":" + port + " (#" + connects + ")");
                    warned = false;
                    Thread r = new Thread(() -> drain(s), "keepalive-reader");
                    r.setDaemon(true);
                    r.start();
                }
                sock.getOutputStream().write(MSG);
                sock.getOutputStream().flush();
                sends++;
            } catch (IOException e) {
                if (!warned) log.log("keepalive error: " + e.getMessage() + " (will reconnect)");
                warned = true;
                dead = true;
            }
            try {
                Thread.sleep(intervalMs);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void drain(Socket s) {
        try {
            InputStream in = s.getInputStream();
            byte[] b = new byte[256];
            int n;
            while ((n = in.read(b)) > 0) replyBytes += n;
        } catch (IOException ignored) {
        }
        if (s == sock && !closed) {
            dead = true;
            log.log("keepalive connection dropped");
        }
    }

    private void drop() {
        Socket s = sock;
        sock = null;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
    }

    @Override
    public void close() {
        closed = true;
        drop();
    }
}
