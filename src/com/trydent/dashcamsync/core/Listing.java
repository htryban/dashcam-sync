package com.trydent.dashcamsync.core;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parsing of the Novatek msg_id=9 listing and of filename dates. */
public final class Listing {
    public static final String[] CATS = {"Event", "Favorite", "Photo", "Normal"};
    private static final Pattern NAME_DATE = Pattern.compile("(?<!\\d)(20\\d{2})(\\d{2})(\\d{2})(?!\\d)");
    private static final Pattern SALVAGE = Pattern.compile(
            "\\{\"path\":\"([^\"]+)\",\"date\":\"([^\"]*)\",\"time\":\"([^\"]*)\"\\}");
    private static final Pattern TOTAL = Pattern.compile("\"total\":(\\d+)");

    private Listing() {}

    public static final class Result {
        public long total = -1;
        public final List<Entry> entries = new ArrayList<>();
        public boolean salvaged;
    }

    /** Output order: event, favorites, photos, normal. */
    public static int catRank(String c) {
        for (int i = 0; i < CATS.length; i++) if (CATS[i].equals(c)) return i;
        return CATS.length - 1;
    }

    private static long parse(String s) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            f.setLenient(false);
            return f.parse(s).getTime();
        } catch (ParseException e) {
            return -1;
        }
    }

    /** date "yyyy-MM-dd", time "HH:mm:ss" (time optional). Returns -1 if the date is unusable. */
    public static long parseDateTime(String date, String time) {
        if (date == null) return -1;
        String t = time == null || time.isEmpty() ? "00:00:00" : time;
        return parse(date.trim() + " " + t.trim());
    }

    /** yyyyMMdd inside a file name; local midnight. */
    public static long parseNameDate(String name) {
        Matcher m = NAME_DATE.matcher(name);
        if (!m.find()) return -1;
        return parse(m.group(1) + "-" + m.group(2) + "-" + m.group(3) + " 00:00:00");
    }

    private static Entry entry(String path, String date, String time, String category, int index) {
        Entry e = new Entry();
        e.path = path;
        e.name = path.substring(path.lastIndexOf('/') + 1);
        e.category = category;
        e.index = index;
        e.time = parseDateTime(date, time);
        if (e.time < 0) e.time = parseNameDate(e.name);
        return e;
    }

    /** Parses a msg_id=9 reply body. Truncated JSON (seen in the capture) is salvaged with a regex. */
    public static Result parse(String body, String category, Logger log) {
        Result r = new Result();
        try {
            Map<String, Object> m = Json.obj(Json.parse(body.trim()));
            r.total = Json.lng(m.get("total"), -1);
            List<Object> l = Json.arr(m.get("param"));
            if (l != null) {
                for (Object o : l) {
                    Map<String, Object> e = Json.obj(o);
                    String p = e == null ? null : Json.str(e.get("path"));
                    if (p == null) {
                        log.log("listing: skipping odd entry " + o);
                        continue;
                    }
                    r.entries.add(entry(p, Json.str(e.get("date")), Json.str(e.get("time")), category, r.entries.size()));
                }
            }
            return r;
        } catch (RuntimeException ex) {
            log.log("listing JSON did not parse (" + ex.getMessage() + "): salvaging entries with a regex");
        }
        r.salvaged = true;
        r.entries.clear();
        Matcher t = TOTAL.matcher(body);
        if (t.find()) r.total = Long.parseLong(t.group(1));
        Matcher m = SALVAGE.matcher(body);
        while (m.find()) r.entries.add(entry(m.group(1), m.group(2), m.group(3), category, r.entries.size()));
        return r;
    }
}
