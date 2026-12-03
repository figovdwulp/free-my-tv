package io.freemytv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Movie night, while the movie plays in another app: dims the Hue lamps, puts them back as they were on pause and dims
 * them again on play (from the apps' media sessions, when Android lets us read them: the Now Playing widget's
 * permission), and ends it all (lamps back, saved states forgotten) when the home screen comes back or after 5 hours.
 * A foreground service in its own process, as the sleep timer's: :home isn't kept in memory under the movie.
 */
public class FilmNight extends Service {
    private static final String END = "end";
    private static final long LONGEST = 5 * 3600_000L;

    static void start(Context c) {
        c.startForegroundService(new Intent(c, FilmNight.class));
    }

    /** The home screen is back: the lamps as they were, and the night is over. */
    static void end(Context c) {
        try {
            c.startService(new Intent(c, FilmNight.class).setAction(END));
        } catch (RuntimeException e) {   // not allowed from the background: the next resume tries again
            AppLog.w("movie night: " + e.getMessage());
        }
    }

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<MediaController> controllers = new ArrayList<>();
    private MediaSessionManager sessions;
    private Boolean playing;   // what the lamps follow now: null until a player says
    private final Runnable timeUp = () -> finish();

    private final MediaController.Callback callback = new MediaController.Callback() {
        @Override public void onPlaybackStateChanged(PlaybackState state) { follow(); }
        @Override public void onSessionDestroyed() { follow(); }
    };

    private final MediaSessionManager.OnActiveSessionsChangedListener changed = list -> watch(list, true);

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("movie", Ui.tr("Movie night"), NotificationManager.IMPORTANCE_MIN));
        startForeground(2, new Notification.Builder(this, "movie").setSmallIcon(R.drawable.icon)
                .setContentTitle(Ui.tr("Movie night")).build());
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && END.equals(intent.getAction())) {
            finish();
            return START_NOT_STICKY;
        }
        run(() -> Hue.dim(this));
        playing = true;
        handler.removeCallbacks(timeUp);
        handler.postDelayed(timeUp, LONGEST);
        if (sessions == null) {
            try {
                sessions = getSystemService(MediaSessionManager.class);
                sessions.addOnActiveSessionsChangedListener(changed, NowPlaying.component(this), handler);
                // What was already there (a video left paused) doesn't count: only what changes from now on.
                watch(sessions.getActiveSessions(NowPlaying.component(this)), false);
            } catch (SecurityException e) {   // no Now Playing permission: the lamps stay dim until the home screen
                sessions = null;
                AppLog.w("movie night: can't read what's playing (Now Playing widget off)");
            }
        }
        return START_NOT_STICKY;
    }

    private void watch(List<MediaController> list, boolean follow) {
        for (MediaController mc : controllers) mc.unregisterCallback(callback);
        controllers.clear();
        if (list != null) {
            for (MediaController mc : list) {
                mc.registerCallback(callback, handler);
                controllers.add(mc);
            }
        }
        if (follow) follow();
    }

    /** Playing anywhere: dim; paused or stopped (after something played): back as they were. */
    private void follow() {
        boolean any = false, seen = false;
        for (MediaController mc : controllers) {
            PlaybackState s = mc.getPlaybackState();
            if (s == null) continue;
            seen = true;
            if (s.getState() == PlaybackState.STATE_PLAYING || s.getState() == PlaybackState.STATE_BUFFERING) any = true;
        }
        if (!seen) return;   // no player has said anything yet (the movie is still opening)
        if (playing != null && playing == any) return;
        playing = any;
        if (any) run(() -> Hue.dim(this));
        else run(() -> Hue.restore(this, false));
    }

    private void finish() {
        handler.removeCallbacks(timeUp);
        run(() -> Hue.restore(this, true));
        io.execute(() -> handler.post(this::stopSelf));   // after the lamps are back
    }

    private interface Job { void run() throws Exception; }

    private void run(Job job) {
        io.execute(() -> {
            try {
                job.run();
            } catch (Exception e) {   // the bridge away or asleep: the next change tries again
                AppLog.w("movie night: " + e.getMessage());
            }
        });
    }

    @Override public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        for (MediaController mc : controllers) mc.unregisterCallback(callback);
        controllers.clear();
        if (sessions != null) sessions.removeOnActiveSessionsChangedListener(changed);
        io.shutdown();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
