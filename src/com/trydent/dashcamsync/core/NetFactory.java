package com.trydent.dashcamsync.core;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;

/** Creates sockets / HTTP connections. Android supplies Network.getSocketFactory()/openConnection. */
public interface NetFactory {
    Socket openSocket(String host, int port, int timeoutMs) throws IOException;

    HttpURLConnection openHttp(URL url) throws IOException;
}
