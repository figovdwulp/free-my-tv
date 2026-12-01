package io.freemytv;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;

/**
 * Tonight live: your teams' match today (football_teams, by football-data.org's team ids), as one line at the right of
 * the tab row: "Today 20:00: Feyenoord – PSV", or "Live: Feyenoord 1–0 PSV" while it's on. From football-data.org's
 * free API with the person's own key (football_data_key); every 30 minutes, every 2 while a match is live. Nothing
 * without a key, and nothing on a day without a match.
 */
final class Football {
    private Football() {}

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile String line;
    private static volatile long fetchedAt;
    private static volatile boolean live, busy;

    static boolean on() {
        return !Config.FOOTBALL_KEY.trim().isEmpty() && !Config.FOOTBALL_TEAMS.trim().isEmpty();
    }

    /** The line to show, or null. */
    static String line() {
        return on() ? line : null;
    }

    /** Fetches again when it's time (from the home screen's minute tick); `changed` runs on the main thread. */
    static void refresh(Context c, Runnable changed) {
        if (!on() || busy) return;
        long now = System.currentTimeMillis();
        long every = live ? 2 * 60_000L : 30 * 60_000L;
        if (fetchedAt != 0 && now - fetchedAt < every && now >= fetchedAt) return;
        busy = true;
        fetchedAt = now;
        new Thread(() -> {
            try {
                String next = fetch();
                boolean differs = next == null ? line != null : !next.equals(line);
                line = next;
                if (differs) MAIN.post(changed);
            } catch (Exception e) {   // nothing may escape: :home's watchdog counts it as a crash
                AppLog.w("football: " + e.getMessage());
            } finally {
                busy = false;
            }
        }, "football").start();
    }

    private static String fetch() throws Exception {
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        SimpleDateFormat utc = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        utc.setTimeZone(TimeZone.getTimeZone("UTC"));
        long now = System.currentTimeMillis();
        String today = day.format(new Date(now)), tomorrow = day.format(new Date(now + 24 * 3600_000L));
        Set<Integer> seen = new HashSet<>();   // Barcelona against Liverpool comes up for both
        String liveLine = null, nextLine = null;
        long nextAt = Long.MAX_VALUE;
        boolean anyLive = false;
        for (String team : Config.FOOTBALL_TEAMS.split(",")) {
            team = team.trim();
            if (!team.matches("\\d+")) continue;
            JSONArray matches = get("/v4/teams/" + team + "/matches?dateFrom=" + today + "&dateTo=" + tomorrow)
                    .optJSONArray("matches");
            for (int i = 0; matches != null && i < matches.length(); i++) {
                JSONObject m = matches.getJSONObject(i);
                if (!seen.add(m.optInt("id"))) continue;
                String status = m.optString("status");
                long at = utc.parse(m.optString("utcDate")).getTime();
                String home = name(m.optJSONObject("homeTeam")), away = name(m.optJSONObject("awayTeam"));
                if (status.equals("IN_PLAY") || status.equals("PAUSED")) {
                    JSONObject score = m.optJSONObject("score");
                    JSONObject full = score == null ? null : score.optJSONObject("fullTime");
                    String h = full == null || full.isNull("home") ? "0" : String.valueOf(full.optInt("home"));
                    String a = full == null || full.isNull("away") ? "0" : String.valueOf(full.optInt("away"));
                    liveLine = Ui.trf("Live: {match}", "match", home + " " + h + "–" + a + " " + away);
                    anyLive = true;
                } else if ((status.equals("SCHEDULED") || status.equals("TIMED")) && at > now - 3 * 3600_000L
                        && day.format(new Date(at)).equals(today) && at < nextAt) {
                    nextAt = at;
                    nextLine = Ui.trf("Today {time}: {match}", "time", Ui.clock(at), "match", home + " – " + away);
                }
            }
        }
        live = anyLive;
        return liveLine != null ? liveLine : nextLine;
    }

    private static String name(JSONObject team) {
        if (team == null) return "?";
        String s = team.optString("shortName", "");
        return s.isEmpty() || "null".equals(s) ? team.optString("name", "?") : s;
    }

    private static JSONObject get(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("https://api.football-data.org" + path).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(15000);
        c.setInstanceFollowRedirects(false);   // the key must not go along to another host
        c.setRequestProperty("X-Auth-Token", Config.FOOTBALL_KEY.trim());
        try (InputStream in = c.getInputStream()) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            c.disconnect();
        }
    }
}
