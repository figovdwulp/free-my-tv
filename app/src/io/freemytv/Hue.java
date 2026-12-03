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
 * button (its user name stays in the app's private files, never in the APK or the log). Dimming (hue_scene at
 * hue_brightness) first saves each lamp's state, so restoring puts every lamp back as it was, on or off. Only off the
 * main thread.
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

    /** hue_brightness (a percentage) as the API's 1-254. */
    private static int brightness() {
        int pct = 12;
        try {
            pct = Integer.parseInt(Config.HUE_BRIGHTNESS.trim().replace("%", ""));
        } catch (NumberFormatException ignored) {
        }
        return Math.max(1, Math.min(254, Math.round(Math.max(1, Math.min(100, pct)) * 254 / 100f)));
    }

    /**
     * Movie night: saves the lamps' states (once per night), then recalls hue_scene on the zone at hue_brightness. With
     * no scene (or none of that name), the lamps that are on dim to a warm glow and the ones that were off stay off.
     */
    static void dim(Context c) throws Exception {
        String user = readFile(userFile(c));
        if (user.isEmpty()) return;
        String[] zone = zone(user);   // {group id, lamp ids...}
        if (zone == null) return;
        JSONObject saved = new JSONObject();
        File savedFile = savedFile(c);
        boolean have = savedFile.exists();
        if (have) saved = new JSONObject(readFile(savedFile));
        List<JSONObject> states = new ArrayList<>();
        for (int i = 1; i < zone.length; i++) {
            JSONObject state = new JSONObject(call("GET", "/api/" + user + "/lights/" + zone[i], null)).optJSONObject("state");
            states.add(state);
            if (state != null && !have) saved.put(zone[i], state);
        }
        if (!have) writeFile(savedFile, saved.toString());   // before anything changes: restore always has it
        int bri = brightness();
        String scene = scene(user, zone[0]);
        if (scene != null) {
            call("PUT", "/api/" + user + "/groups/" + zone[0] + "/action",
                    new JSONObject().put("scene", scene).put("transitiontime", 20).toString());
            Thread.sleep(400);
            call("PUT", "/api/" + user + "/groups/" + zone[0] + "/action",
                    new JSONObject().put("bri", bri).put("transitiontime", 20).toString());
            return;
        }
        for (int i = 1; i < zone.length; i++) {
            JSONObject state = states.get(i - 1);
            if (state == null || !state.optBoolean("on")) continue;   // a lamp that was off stays off
            JSONObject to = new JSONObject().put("bri", bri).put("transitiontime", 20);
            if (state.has("ct")) to.put("ct", 447);
            call("PUT", "/api/" + user + "/lights/" + zone[i] + "/state", to.toString());
        }
    }

    /** The id of hue_scene: one made for this zone first, else any scene of that name; null without one. */
    private static String scene(String user, String group) throws Exception {
        String want = Config.HUE_SCENE.trim().toLowerCase(Locale.ROOT);
        if (want.isEmpty()) return null;
        JSONObject scenes = new JSONObject(call("GET", "/api/" + user + "/scenes", null));
        String any = null;
        for (Iterator<String> i = scenes.keys(); i.hasNext(); ) {
            String id = i.next();
            JSONObject s = scenes.optJSONObject(id);
            if (s == null || !s.optString("name").trim().toLowerCase(Locale.ROOT).equals(want)) continue;
            if (group.equals(s.optString("group"))) return id;
            if (any == null && s.optString("group").isEmpty()) any = id;
        }
        if (any == null) AppLog.w("hue: no scene \"" + Config.HUE_SCENE + "\" in \"" + Config.HUE_ZONE + "\"");
        return any;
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

    /** hue_zone (a room or a zone, by its name in the Hue app): {its group id, its lamp ids...}; null if it has none. */
    private static String[] zone(String user) throws Exception {
        JSONObject groups = new JSONObject(call("GET", "/api/" + user + "/groups", null));
        String want = Config.HUE_ZONE.trim().toLowerCase(Locale.ROOT);
        for (Iterator<String> i = groups.keys(); i.hasNext(); ) {
            String id = i.next();
            JSONObject g = groups.optJSONObject(id);
            if (g == null || !g.optString("name").trim().toLowerCase(Locale.ROOT).equals(want)) continue;
            JSONArray lights = g.optJSONArray("lights");
            if (lights == null || lights.length() == 0) break;
            String[] out = new String[lights.length() + 1];
            out[0] = id;
            for (int j = 0; j < lights.length(); j++) out[j + 1] = lights.getString(j);
            return out;
        }
        AppLog.w("hue: no lamps in \"" + Config.HUE_ZONE + "\"");
        return null;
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
