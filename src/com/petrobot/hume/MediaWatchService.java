package com.petrobot.hume;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the Continue Watching list. Android's own Watch Next list is reserved for system
 * launchers, so instead this listens to the media sessions apps publish while they play (title,
 * artwork, position) and remembers the latest per title. Requires notification-listener access:
 *   adb shell cmd notification allow_listener com.petrobot.hume/com.petrobot.hume.MediaWatchService
 *
 * <p>An app that publishes no session at all — MovieBox Pro — is read off its own screen instead
 * by {@link ScreenWatch}, which records through {@link Store#recordScreen}.
 */
public class MediaWatchService extends NotificationListenerService {

    MediaSessionManager msm;
    final Map<MediaSession.Token, MediaController.Callback> tracked = new HashMap<>();
    final MediaSessionManager.OnActiveSessionsChangedListener sessions = this::onSessions;

    /** Live instance while the listener is connected (Control Center uses it for Do Not Disturb). */
    static MediaWatchService instance;

    @Override
    public void onListenerConnected() {
        instance = this;
        msm = getSystemService(MediaSessionManager.class);
        ComponentName me = new ComponentName(this, MediaWatchService.class);
        try {
            msm.addOnActiveSessionsChangedListener(sessions, me);
            onSessions(msm.getActiveSessions(me));
        } catch (SecurityException e) {
            android.util.Log.w("Hume", "media sessions: " + e);
        }
    }

    @Override
    public void onListenerDisconnected() {
        instance = null;
        if (msm != null) msm.removeOnActiveSessionsChangedListener(sessions);
        tracked.clear();
    }

    void onSessions(List<MediaController> list) {
        if (list == null) return;
        for (MediaController mc : list) {
            if (tracked.containsKey(mc.getSessionToken())) continue;
            MediaController.Callback cb = new MediaController.Callback() {
                @Override public void onMetadataChanged(MediaMetadata m) {
                    Store.record(MediaWatchService.this, mc.getPackageName(), m, mc.getPlaybackState());
                }

                @Override public void onPlaybackStateChanged(PlaybackState s) {
                    Store.record(MediaWatchService.this, mc.getPackageName(), mc.getMetadata(), s);
                }

                @Override public void onSessionDestroyed() {
                    tracked.remove(mc.getSessionToken());
                }
            };
            mc.registerCallback(cb);
            tracked.put(mc.getSessionToken(), cb);
            Store.record(this, mc.getPackageName(), mc.getMetadata(), mc.getPlaybackState());
        }
    }

    static boolean granted(Context c) {
        android.app.NotificationManager nm = c.getSystemService(android.app.NotificationManager.class);
        return nm != null && nm.isNotificationListenerAccessGranted(new ComponentName(c, MediaWatchService.class));
    }

    /**
     * A media item's own id, when the session publishes one: a bare id, {@code vnd.youtube:ID}, or a
     * watch URL with {@code v=}. Anything else returns empty, which means "launch the app, don't
     * pretend to resume".
     */
    static String videoId(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.isEmpty()) return "";
        if (s.startsWith("vnd.youtube:")) s = s.substring("vnd.youtube:".length());
        try {
            String v = android.net.Uri.parse(s).getQueryParameter("v");
            if (v != null && !v.isEmpty()) return v;
        } catch (Exception ignored) {
        }
        return s.matches("[A-Za-z0-9_-]{11}") ? s : "";
    }

    /** The Continue Watching list on disk (files/continue.json + artwork in files/cw/). */
    static final class Store {
        static final int MAX = 20;
        static final String K_HIDDEN = "cw_hidden";
        /** Fallback card art is one file per app, shared by all of its titles. */
        static final String APP_ART = "app_";
        /** Title lookups per shelf load: a couple of seconds at most, and the rest follow later. */
        static final int LOOKUPS = 5;
        /**
         * Which matcher wrote a card's {@code looked} flag. Builds before 8.2.2 stored a plain
         * true, so a card they could not picture was never asked about again; the flag carries a
         * version now, and raising it re-asks those cards once, which is how a matcher fix reaches
         * titles already sitting on the shelf with a placeholder. 8.2.5 raised it: a card read off
         * MovieBox's screen now says whether it is a show or a film, which settles namesakes the
         * name alone could not ("Mystery Science Theater 3000" is a series and a film).
         */
        static final int LOOKED = 3;

        /**
         * Whether a card is still the app's own plate rather than a picture of the title. Those are
         * the ones worth looking up: an app that publishes artwork needs no help.
         */
        static boolean needsArt(String art) {
            if (art == null || art.isEmpty()) return true;
            return art.startsWith("/") && new File(art).getName().startsWith(APP_ART);
        }

        static File file(Context c) {
            return new File(c.getFilesDir(), Profiles.continueFile(Profiles.current(c).id));
        }

        static synchronized JSONArray read(Context c) {
            try {
                return new JSONArray(new String(Suggestions.readAll(new FileInputStream(file(c))), StandardCharsets.UTF_8));
            } catch (Exception e) {
                return new JSONArray();
            }
        }

        static synchronized void write(Context c, JSONArray a) {
            try (OutputStream os = new FileOutputStream(file(c))) {
                os.write(a.toString().getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            }
        }

        static String text(MediaMetadata m, String... keys) {
            for (String k : keys) {
                CharSequence s = m.getText(k);
                if (s != null && s.length() > 0) return s.toString();
            }
            return "";
        }

        /**
         * Card art for an app that publishes none of its own: its banner if it has one, else its
         * icon, on a dark plate the size of a card. Written once per app and cached on disk.
         */
        static String appArt(Context c, String pkg) {
            File dir = new File(c.getFilesDir(), "cw");
            File f = new File(dir, APP_ART + Integer.toHexString(pkg.hashCode()) + ".jpg");
            if (f.isFile() && f.length() > 0) return f.getAbsolutePath();
            android.content.pm.PackageManager pm = c.getPackageManager();
            android.graphics.drawable.Drawable d = null;
            boolean banner = true;
            try {
                android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                d = ai.loadBanner(pm);
                if (d == null) {
                    banner = false;
                    d = ai.loadIcon(pm);
                }
            } catch (Exception ignored) {
            }
            if (d == null) return "";
            try {
                dir.mkdirs();
                int w = 640, h = 360;
                Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                android.graphics.Canvas cv = new android.graphics.Canvas(b);
                android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                p.setShader(new android.graphics.LinearGradient(0, 0, 0, h, 0xFF14141A, 0xFF24242E,
                        android.graphics.Shader.TileMode.CLAMP));
                cv.drawRect(0, 0, w, h, p);
                int iw = Math.max(1, d.getIntrinsicWidth()), ih = Math.max(1, d.getIntrinsicHeight());
                // A banner is 5:3 like a card, so it fills the plate and crops; an icon sits in the middle.
                float sc = banner ? Math.max(w / (float) iw, h / (float) ih) : (h * 0.5f) / ih;
                int dw = Math.round(iw * sc), dh = Math.round(ih * sc);
                d.setBounds((w - dw) / 2, (h - dh) / 2, (w - dw) / 2 + dw, (h - dh) / 2 + dh);
                d.draw(cv);
                try (OutputStream os = new FileOutputStream(f)) {
                    b.compress(Bitmap.CompressFormat.JPEG, 88, os);
                }
                return f.getAbsolutePath();
            } catch (Exception e) {
                return "";
            }
        }

        static synchronized void record(Context c, String pkg, MediaMetadata m, PlaybackState s) {
            if (m == null || pkg == null || pkg.equals(c.getPackageName())) return;
            String title = text(m, MediaMetadata.METADATA_KEY_DISPLAY_TITLE, MediaMetadata.METADATA_KEY_TITLE);
            if (title.isEmpty()) return;
            String sub = text(m, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, MediaMetadata.METADATA_KEY_ARTIST,
                    MediaMetadata.METADATA_KEY_ALBUM);
            long dur = m.getLong(MediaMetadata.METADATA_KEY_DURATION);
            long pos = -1;
            if (s != null) {
                pos = s.getPosition();
                if (s.getState() == PlaybackState.STATE_PLAYING && s.getLastPositionUpdateTime() > 0) {
                    pos += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime()) * s.getPlaybackSpeed());
                }
            }
            String key = pkg + "|" + title;
            JSONArray old = read(c);
            JSONArray out = new JSONArray();
            JSONObject prev = null;
            for (int i = 0; i < old.length(); i++) {
                JSONObject o = old.optJSONObject(i);
                if (o == null) continue;
                if (key.equals(o.optString("key"))) prev = o;
                else out.put(o);
            }
            // Finished (last 3%): drop it from the list.
            if (dur > 0 && pos > dur * 0.97) {
                write(c, out);
                return;
            }
            // What to reopen, not just what to call it: SmartTube and the YouTube apps publish the
            // video's own id, which is the only thing a deep link can resume from.
            String mid = videoId(text(m, MediaMetadata.METADATA_KEY_MEDIA_ID,
                    MediaMetadata.METADATA_KEY_MEDIA_URI));
            try {
                String art = prev != null ? prev.optString("art") : "";
                Bitmap bmp = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if (bmp == null) bmp = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (bmp == null) bmp = m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                if (bmp != null && bmp.getWidth() >= 160) {
                    File dir = new File(c.getFilesDir(), "cw");
                    dir.mkdirs();
                    File f = new File(dir, Integer.toHexString(key.hashCode()) + ".jpg");
                    float sc = Math.min(1f, 960f / bmp.getWidth());
                    Bitmap small = sc < 1f ? Bitmap.createScaledBitmap(bmp, Math.round(bmp.getWidth() * sc),
                            Math.round(bmp.getHeight() * sc), true) : bmp;
                    try (OutputStream os = new FileOutputStream(f)) {
                        small.compress(Bitmap.CompressFormat.JPEG, 88, os);
                    }
                    art = f.getAbsolutePath();
                } else if (art.isEmpty()) {
                    String uri = text(m, MediaMetadata.METADATA_KEY_ART_URI, MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI);
                    if (uri.startsWith("http")) art = uri;
                }
                // An app that publishes no picture at all (Tubi sends only title, description and
                // duration) gets its icon on a dark plate, so its card is not blank. resolveArt()
                // then swaps in the title's own poster, if one can be found.
                if (art.isEmpty()) art = appArt(c, pkg);
                // Whether that poster lookup has run already, so a shelf load does not repeat it.
                boolean looked = prev != null && prev.optInt("looked", 0) >= LOOKED;
                JSONObject e = new JSONObject().put("key", key).put("pkg", pkg).put("title", title).put("sub", sub)
                        .put("art", art).put("pos", pos).put("dur", dur).put("mid", mid)
                        .put("looked", looked ? LOOKED : 0)
                        .put("ts", System.currentTimeMillis());
                JSONArray res = new JSONArray().put(e);
                for (int i = 0; i < out.length() && res.length() < MAX; i++) res.put(out.get(i));
                write(c, res);
            } catch (Exception ignored) {
            }
        }

        /**
         * Records a title seen on an app's own screen rather than announced (see {@link ScreenWatch}).
         * There is no session behind these, so no position and no artwork: the card is named by the
         * app's screen, and {@link #resolveArt} pictures it by name like any app that publishes none.
         * A title already on the shelf keeps its poster and its flag, so browsing MovieBox again does
         * not throw away a lookup that has already run.
         */
        static synchronized void recordScreen(Context c, String pkg, String title, String sub) {
            if (title == null || pkg == null) return;
            title = title.trim();
            if (title.isEmpty()) return;
            String key = pkg + "|" + title;
            JSONArray old = read(c);
            JSONArray out = new JSONArray();
            JSONObject prev = null;
            for (int i = 0; i < old.length(); i++) {
                JSONObject o = old.optJSONObject(i);
                if (o == null) continue;
                if (key.equals(o.optString("key"))) prev = o;
                else out.put(o);
            }
            // Seen a moment ago: nothing has changed on screen worth writing again.
            if (prev != null && System.currentTimeMillis() - prev.optLong("ts", 0) < 60000) return;
            try {
                String label = sub == null ? "" : sub.trim();
                JSONObject e = new JSONObject().put("key", key).put("pkg", pkg).put("title", title)
                        .put("sub", label.isEmpty() && prev != null ? prev.optString("sub") : label)
                        .put("art", prev != null ? prev.optString("art") : "")
                        // An episode badge is the screen saying "series"; no badge, a film. The
                        // poster lookup needs that to tell two titles of one name apart.
                        .put("kind", label.isEmpty() ? Suggestions.KIND_MOVIE : Suggestions.KIND_SHOW)
                        .put("pos", -1).put("dur", 0).put("mid", "")
                        .put("looked", prev != null ? prev.optInt("looked", 0) : 0)
                        .put("ts", System.currentTimeMillis());
                JSONArray res = new JSONArray().put(e);
                for (int i = 0; i < out.length() && res.length() < MAX; i++) res.put(out.get(i));
                write(c, res);
            } catch (Exception ignored) {
            }
        }

        /**
         * Swaps a title's own poster in for the app's plate, by looking the name up against
         * JustWatch's public catalogue. This is the only way to picture a card whose app publishes
         * no artwork — Tubi sends a title and nothing else — and it also fixes cards already on the
         * shelf, so nothing has to be played twice.
         *
         * <p>Runs on the caller's thread ({@link #list} is read off the main thread), a few titles at
         * a time: a shelf load waits for those lookups, so the count stays small and the rest are
         * picked up on later loads. A title that was found, or that the catalogue does not have,
         * is marked looked so it is never asked about again by this matcher; if the network is down
         * the batch stops and nothing is marked, so the next load tries again.
         */
        static synchronized void resolveArt(Context c) {
            JSONArray a = read(c);
            boolean changed = false;
            int tries = 0, found = 0;
            try {
                for (int i = 0; i < a.length() && tries < LOOKUPS; i++) {
                    JSONObject o = a.optJSONObject(i);
                    if (o == null || o.optInt("looked", 0) >= LOOKED || !needsArt(o.optString("art"))) continue;
                    tries++;
                    String poster = Suggestions.poster(o.optString("title"), o.optLong("dur", 0), kindOf(o));
                    if (poster == null) break;  // could not ask: try again on the next load
                    o.put("looked", LOOKED);
                    if (poster.isEmpty()) {
                        android.util.Log.i("TvHome", "no poster for \"" + o.optString("title") + "\"");
                    } else {
                        o.put("art", poster);
                        found++;
                    }
                    changed = true;
                }
            } catch (Exception e) {
                android.util.Log.w("Hume", "poster lookup: " + e);
            }
            if (tries > 0) android.util.Log.i("TvHome", "continue watching posters: " + found + "/" + tries);
            if (changed) write(c, a);
        }

        /**
         * What a card is: the kind it was recorded with, or — for a card stored before the kind was
         * — what its episode badge says. A badge means MovieBox drew a series; no badge and an old
         * entry says nothing either way, so the lookup stays strict for those.
         */
        static int kindOf(JSONObject o) {
            int kind = o.optInt("kind", Suggestions.KIND_ANY);
            if (kind != Suggestions.KIND_ANY) return kind;
            return o.optString("sub").matches("(?i)s\\d+\\s*e\\d+.*")
                    ? Suggestions.KIND_SHOW : Suggestions.KIND_ANY;
        }

        /** Drops entries last played more than 7 days ago (and their saved artwork). */
        static synchronized JSONArray pruneExpired(Context c) {
            JSONArray a = read(c), keep = new JSONArray();
            long now = System.currentTimeMillis();
            boolean changed = false;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                if (now - o.optLong("ts", now) > EXPIRE_MS) {
                    changed = true;
                    // Shared fallback art is left for the app's other titles still on the shelf.
                    String art = o.optString("art");
                    if (art.startsWith("/") && !new File(art).getName().startsWith(APP_ART)) new File(art).delete();
                } else {
                    keep.put(o);
                }
            }
            if (changed) write(c, keep);
            return keep;
        }

        static synchronized void remove(Context c, String key) {
            JSONArray old = read(c), out = new JSONArray();
            for (int i = 0; i < old.length(); i++) {
                JSONObject o = old.optJSONObject(i);
                if (o != null && !key.equals(o.optString("key"))) out.put(o);
            }
            write(c, out);
        }

        static synchronized void clear(Context c) {
            write(c, new JSONArray());
        }

        /** Apps this profile has chosen not to see on the carousel. */
        static java.util.Set<String> hidden(Context c) {
            return new java.util.HashSet<>(Profiles.homePrefs(c).getStringSet(K_HIDDEN, new java.util.HashSet<>()));
        }

        static void setHidden(Context c, java.util.Set<String> pkgs) {
            Profiles.homePrefs(c).edit().putStringSet(K_HIDDEN, new java.util.HashSet<>(pkgs)).apply();
        }

        static void show(Context c, String pkg, boolean show) {
            java.util.Set<String> h = hidden(c);
            if (show) h.remove(pkg);
            else h.add(pkg);
            setHidden(c, h);
        }

        /**
         * The apps Continue Watching is for: video apps, not every package on the TV. That is the
         * streaming services and players the launcher already knows (it opens titles in them), plus
         * any app that has a title stored — so a service outside the known list still appears once it
         * has played something, and nothing that can have a card is missing. A file manager, a
         * downloader or a settings app has nothing to resume, so it is not offered. One entry per
         * app: SmartTube's two channels count as one.
         */
        static List<String> apps(Context c) {
            List<String> out = new ArrayList<>();
            JSONArray a = read(c);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                String family = Suggestions.family(o.optString("pkg"));
                // An app that is gone has no cards left either, so it needs no row.
                if (!Suggestions.target(c, family).isEmpty()) add(out, family);
            }
            for (String pkg : launchable(c)) if (mediaApp(pkg)) add(out, Suggestions.family(pkg));
            out.sort((x, y) -> Suggestions.label(c, x).compareToIgnoreCase(Suggestions.label(c, y)));
            return out;
        }

        /**
         * Video apps the launcher knows by name, so they are offered before they have played
         * anything: YouTube, Plex, Jellyfin and Kodi. The streaming services come from Suggestions,
         * as do Stremio, Nuvio and Wholphin; SmartTube is handled separately.
         */
        static final String[] VIDEO_APPS = {
                "com.google.android.youtube.tv", "com.google.android.youtube",
                "com.google.android.youtube.tvunplugged", "com.plexapp.android",
                "org.jellyfin.androidtv", "org.xbmc.kodi",
                // Nuvio's older builds shipped under this package; still a Nuvio install.
                "com.nuvio.tv",
                // MovieBox Pro publishes no media session, so its titles are read off its own
                // cards instead (ScreenWatch). Listed here so it is offered before it has any.
                ScreenWatch.PKG};

        /** Whether this is an app Continue Watching can read a media session from. */
        static boolean mediaApp(String pkg) {
            if (Suggestions.isSmartTube(pkg)) return true;
            for (Suggestions.Provider p : Suggestions.PROVIDERS) if (p.pkg.equals(pkg)) return true;
            if (pkg.equals(Suggestions.STREMIO.pkg) || pkg.equals(Suggestions.NUVIO.pkg)
                    || pkg.equals(Suggestions.WHOLPHIN.pkg)) return true;
            for (String p : VIDEO_APPS) if (p.equals(pkg)) return true;
            return false;
        }

        static void add(List<String> list, String family) {
            if (!family.isEmpty() && !list.contains(family)) list.add(family);
        }

        /** Apps with an icon on this TV's launcher, in either launcher flavour. */
        static List<String> launchable(Context c) {
            List<String> out = new ArrayList<>();
            android.content.pm.PackageManager pm = c.getPackageManager();
            String[] cats = {android.content.Intent.CATEGORY_LEANBACK_LAUNCHER,
                    android.content.Intent.CATEGORY_LAUNCHER};
            for (String cat : cats) {
                android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_MAIN)
                        .addCategory(cat);
                for (android.content.pm.ResolveInfo r : pm.queryIntentActivities(i, 0)) {
                    if (r.activityInfo == null) continue;
                    String pkg = r.activityInfo.packageName;
                    // Ourselves, and the TV's own settings/launcher app: they play nothing.
                    if (pkg.equals(c.getPackageName()) || pkg.equals("com.android.tv.settings")
                            || pkg.equals("com.android.settings")) continue;
                    if (!out.contains(pkg)) out.add(pkg);
                }
            }
            return out;
        }

        static String appLabel(Context c, String pkg) {
            android.content.pm.PackageManager pm = c.getPackageManager();
            try {
                return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
            } catch (Exception ignored) {
                // Android 11+ hides packages the manifest does not <query>; a launcher query is
                // allowed and covers every app on the grid.
            }
            android.content.Intent main = new android.content.Intent(android.content.Intent.ACTION_MAIN)
                    .addCategory(android.content.Intent.CATEGORY_LEANBACK_LAUNCHER);
            for (android.content.pm.ResolveInfo r : pm.queryIntentActivities(main, 0)) {
                if (r.activityInfo != null && pkg.equals(r.activityInfo.packageName)) {
                    CharSequence label = r.loadLabel(pm);
                    if (label != null && label.length() > 0) return label.toString();
                }
            }
            String tail = pkg.substring(pkg.lastIndexOf('.') + 1);
            return tail.isEmpty() ? pkg : Character.toUpperCase(tail.charAt(0)) + tail.substring(1);
        }

        /** Newest first, as carousel items (pkg set, progress 0..1 or -1). */
        /** Titles not played again for this long drop off Continue Watching. */
        static final long EXPIRE_MS = 7L * 24 * 60 * 60 * 1000;

        static List<Suggestions.Item> list(Context c) {
            pruneExpired(c);
            resolveArt(c);
            JSONArray a = read(c);
            java.util.Set<String> hidden = hidden(c);
            List<Suggestions.Item> out = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                // The channel that recorded it may have been replaced by the other one: open
                // whichever build is newest, and skip the title only when the app is gone.
                String pkg = Suggestions.target(c, o.optString("pkg"));
                if (pkg.isEmpty() || hidden.contains(Suggestions.family(pkg))) continue;
                Suggestions.Item it = new Suggestions.Item();
                it.id = o.optString("key").hashCode();
                it.type = "continue";
                it.pkg = pkg;
                it.key = o.optString("key");
                it.title = o.optString("title");
                it.overview = o.optString("sub");
                // Entries recorded before the app had a picture (and apps that never publish one)
                // fall back to the app's own art, so an existing card gains it too.
                String art = o.optString("art");
                it.backdrop = art.isEmpty() ? appArt(c, pkg) : art;
                it.year = "";
                it.genres = "";
                it.mid = o.optString("mid");
                long pos = o.optLong("pos", -1), dur = o.optLong("dur", 0);
                it.progress = dur > 0 && pos >= 0 ? Math.min(1f, pos / (float) dur) : -1f;
                it.remainingMin = dur > 0 && pos >= 0 ? (int) Math.max(1, (dur - pos) / 60000) : -1;
                it.resumeSec = pos > 0 ? (int) (pos / 1000) : -1;
                out.add(it);
            }
            return out;
        }
    }
}
