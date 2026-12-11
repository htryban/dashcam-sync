package com.trydent.dashcamsync;

import android.net.Network;

import com.trydent.dashcamsync.core.NetFactory;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;

/** Routes sockets and HTTP through one Network without binding the whole process to it. */
final class NetworkNetFactory implements NetFactory {
    private final Network network;

    NetworkNetFactory(Network network) {
        this.network = network;
    }

    @Override
    public Socket openSocket(String host, int port, int timeoutMs) throws IOException {
        Socket s = network.getSocketFactory().createSocket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
        } catch (IOException e) {
            s.close();
            throw e;
        }
        return s;
    }

    @Override
    public HttpURLConnection openHttp(URL url) throws IOException {
        return (HttpURLConnection) network.openConnection(url);
    }
}
