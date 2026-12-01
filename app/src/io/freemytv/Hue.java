package io.freemytv;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * Movie night's lights: the person's Philips Hue Bridge on their own network (hue_bridge, through build.sh's lan_server:
 * plain http only to a private address) and one room or zone of it (hue_zone). Linked once by pressing the bridge's
 * button (its user name stays in the app's private files, never in the APK or the log). Dimming first saves each lamp's
 * state, so restoring puts every lamp back as it was. Only off the main thread.
 */
final class Hue {
    private Hue() {}

    static boolean on() {
        return !Config.HUE_BRIDGE.trim().isEmpty() && !Config.HUE_ZONE.trim().isEmpty();
    }

    private static File userFile(Context c) { return new File(c.getFilesDir(), "hue-user"); }
    private static File savedFile(Context c) { return new File(c.getFilesDir(), "hue-before.json"); }

    static boolean linked(Context c) {
        return !readFile(userFile(c)).isEmpty();
    }

    /** A movie night is on: the lamps' states from before it are saved. */
    static boolean active(Context c) {
        return savedFile(c).exists();
    }

    /** Links with the bridge; false: its button wasn't pressed in the last 30 seconds. */
    static boolean link(Context c) throws Exception {
        JSONArray answer = new JSONArray(call("POST", "/api", "{\"devicetype\":\"freemytv#tv\"}"));
        JSONObject first = answer.getJSONObject(0);
        JSONObject ok = first.optJSONObject("success");
        if (ok != null && !ok.optString("username").isEmpty()) {
            writeFile(userFile(c), ok.getString("username"));
            return true;
        }
        return false;
    }

    /** Movie night: saves the lamps' states (once per night), then dims the ones that are on to a warm glow. */
    static void dim(Context c) throws Exception {
        String user = readFile(userFile(c));
        if (user.isEmpty()) return;
        JSONObject saved = new JSONObject();
        File savedFile = savedFile(c);
        boolean have = savedFile.exists();
        if (have) saved = new JSONObject(readFile(savedFile));
        for (String id : zoneLights(user)) {
            JSONObject state = new JSONObject(call("GET", "/api/" + user + "/lights/" + id, null)).optJSONObject("state");
            if (state == null) continue;
            if (!have) saved.put(id, state);
            if (!state.optBoolean("on")) continue;   // a lamp that was off stays off
            JSONObject to = new JSONObject().put("bri", 30).put("transitiontime", 20);
            if (state.has("ct")) to.put("ct", 447);
            call("PUT", "/api/" + user + "/lights/" + id + "/state", to.toString());
        }
        if (!have) writeFile(savedFile, saved.toString());
    }

    /** Every lamp back as it was before the movie night; `end` also forgets the saved states (the night is over). */
    static void restore(Context c, boolean end) throws Exception {
        String user = readFile(userFile(c));
        File savedFile = savedFile(c);
        if (user.isEmpty() || !savedFile.exists()) return;
        JSONObject saved = new JSONObject(readFile(savedFile));
        for (Iterator<String> i = saved.keys(); i.hasNext(); ) {
            String id = i.next();
            JSONObject s = saved.getJSONObject(id);
            JSONObject to = new JSONObject().put("transitiontime", 15);
            if (!s.optBoolean("on")) {
                to.put("on", false);
            } else {
                to.put("on", true).put("bri", s.optInt("bri", 254));
                String mode = s.optString("colormode");
                if (mode.equals("xy") && s.has("xy")) to.put("xy", s.getJSONArray("xy"));
                else if (mode.equals("hs") && s.has("hue")) to.put("hue", s.optInt("hue")).put("sat", s.optInt("sat"));
                else if (s.has("ct")) to.put("ct", s.optInt("ct"));
            }
            call("PUT", "/api/" + user + "/lights/" + id + "/state", to.toString());
        }
        //noinspection ResultOfMethodCallIgnored
        if (end) savedFile.delete();
    }

    /** The lamps of hue_zone (a room or a zone, by its name in the Hue app). */
    private static List<String> zoneLights(String user) throws Exception {
        JSONObject groups = new JSONObject(call("GET", "/api/" + user + "/groups", null));
        List<String> out = new ArrayList<>();
        String want = Config.HUE_ZONE.trim().toLowerCase(Locale.ROOT);
        for (Iterator<String> i = groups.keys(); i.hasNext(); ) {
            JSONObject g = groups.optJSONObject(i.next());
            if (g == null || !g.optString("name").trim().toLowerCase(Locale.ROOT).equals(want)) continue;
            JSONArray lights = g.optJSONArray("lights");
            for (int j = 0; lights != null && j < lights.length(); j++) out.add(lights.getString(j));
            break;
        }
        if (out.isEmpty()) AppLog.w("hue: no lamps in \"" + Config.HUE_ZONE + "\"");
        return out;
    }

    private static String call(String method, String path, String body) throws IOException {
        String base = Config.HUE_BRIDGE.trim().replaceAll("/+$", "");
        HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
        c.setConnectTimeout(4000);
        c.setReadTimeout(6000);
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod(method);
        try {
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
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

    private static String readFile(File f) {
        if (!f.exists()) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            return new String(readAll(in), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    private static void writeFile(File f, String text) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(f)) throw new IOException("couldn't save " + f.getName());
    }
}
