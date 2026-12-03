package io.freemytv;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The person's own Pakkie (pakkie_url): the packages still to come, as a drawer card. The TV makes its own secret once
 * (in the app's private files, never in the APK or the log) and shows a code made from it; typed in Pakkie, it links
 * this TV to their account. Pakkie leaves out surprises and private packages: everyone at home sees the TV.
 */
final class Pakkie {
    private Pakkie() {}

    static final class Item {
        final String title, line, kind;   // kind: "today", "pickup", "problem" or "way"
        final boolean today;
        Item(String title, String line, String kind, boolean today) {
            this.title = title;
            this.line = line;
            this.kind = kind;
            this.today = today;
        }
    }

    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    static volatile boolean linked;
    static volatile boolean loaded;
    static volatile int count;
    static volatile List<Item> items = Collections.emptyList();
    /** Changes with every answer that changed something: the drawer's cards are drawn again. */
    static volatile int stamp;
    private static volatile long fetchedAt;
    private static volatile boolean busy;
    private static volatile String code = "";

    static boolean on() {
        return Config.PAKKIE_URL.trim().startsWith("https://");
    }

    /** "K7M2-Q9XP": what they type in Pakkie (Settings → Home → TV). Empty until the secret exists. */
    static String code() {
        return code.isEmpty() ? "" : code.substring(0, 4) + "-" + code.substring(4);
    }

    /** Asks Pakkie again when the last answer is older than a minute (20 s while not linked yet). */
    static void refresh(Context c, Runnable changed) {
        if (!on() || busy) return;
        long age = System.currentTimeMillis() - fetchedAt;
        if (age < (linked ? 60_000 : 20_000)) return;
        busy = true;
        Context app = c.getApplicationContext();
        IO.execute(() -> {
            try {
                String device = device(app);
                int before = (linked ? 1 : 0) * 1_000_003 + count * 31 + titlesHash(items);
                JSONObject o = new JSONObject(get(device));
                boolean nowLinked = o.optBoolean("linked");
                List<Item> list = new ArrayList<>();
                JSONArray a = o.optJSONArray("items");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject x = a.getJSONObject(i);
                    list.add(new Item(x.optString("title"), x.optString("line"), x.optString("kind"), x.optBoolean("today")));
                }
                linked = nowLinked;
                items = Collections.unmodifiableList(list);
                count = o.optInt("count", list.size());
                fetchedAt = System.currentTimeMillis();
                int after = (linked ? 1 : 0) * 1_000_003 + count * 31 + titlesHash(list);
                boolean first = !loaded;
                loaded = true;
                if (first || after != before) {
                    stamp++;
                    MAIN.post(changed);
                }
            } catch (Exception e) {   // nothing may escape: :home's watchdog counts it as a crash
                fetchedAt = System.currentTimeMillis();
                AppLog.w("pakkie: " + e.getClass().getSimpleName());
            } finally {
                busy = false;
            }
        });
    }

    private static int titlesHash(List<Item> list) {
        int h = 1;
        for (Item it : list) h = h * 31 + (it.title + "|" + it.line + "|" + it.kind).hashCode();
        return h;
    }

    /** The TV's secret (64 hex characters), made once; the code is derived from its hash, as Pakkie does. */
    private static synchronized String device(Context c) throws Exception {
        File f = new File(c.getFilesDir(), "pakkie-device");
        String d = "";
        if (f.exists()) {
            try (FileInputStream in = new FileInputStream(f)) {
                d = new String(readAll(in), StandardCharsets.UTF_8).trim();
            }
        }
        if (!d.matches("[0-9a-f]{64}")) {
            byte[] b = new byte[32];
            new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
            d = sb.toString();
            File tmp = new File(f.getPath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(d.getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(f)) throw new IOException("couldn't save the TV's key");
        }
        if (code.isEmpty()) {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(d.getBytes(StandardCharsets.UTF_8));
            long n = 0;
            for (int i = 0; i < 5; i++) n = (n << 8) | (h[i] & 0xFF);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(ALPHABET.charAt((int) ((n >> (35 - 5 * i)) & 31)));
            code = sb.toString();
        }
        return d;
    }

    private static String get(String device) throws IOException {
        String base = Config.PAKKIE_URL.trim().replaceAll("/+$", "");
        HttpURLConnection c = (HttpURLConnection) new URL(base + "/api/tv").openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(10000);
        c.setInstanceFollowRedirects(false);   // the key goes to Pakkie only
        c.setRequestProperty("X-Pakkie-Tv", device);
        c.setRequestProperty("Accept", "application/json");
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) {
                return new String(readAll(in), StandardCharsets.UTF_8);
            }
        } finally {
            c.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
