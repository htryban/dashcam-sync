package com.trydent.dashcamsync.core;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Appends timestamped lines to a file (rotated once at maxBytes). Subclasses can mirror elsewhere. */
public class FileLogger implements Logger {
    private final File file;
    private final long maxBytes;

    public FileLogger(File file, long maxBytes) {
        this.file = file;
        this.maxBytes = maxBytes;
    }

    protected void mirror(String line) {}

    @Override
    public synchronized void log(String msg) {
        String line = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()) + "  " + msg;
        mirror(msg);
        try {
            if (file.length() > maxBytes) {
                File old = new File(file.getPath() + ".1");
                //noinspection ResultOfMethodCallIgnored
                old.delete();
                //noinspection ResultOfMethodCallIgnored
                file.renameTo(old);
            }
            Files.write(file.toPath(), (line + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
        }
    }

    public synchronized List<String> tail(int n) {
        try {
            List<String> all = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
            return new ArrayList<>(all.subList(Math.max(0, all.size() - n), all.size()));
        } catch (IOException e) {
            return new ArrayList<>();
        }
    }
}
