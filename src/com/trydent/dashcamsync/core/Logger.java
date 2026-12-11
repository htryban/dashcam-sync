package com.trydent.dashcamsync.core;

/** Sink for log lines; no Android dependency. */
public interface Logger {
    void log(String msg);
}
