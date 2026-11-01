package com.petrobot.hume;

import android.accessibilityservice.AccessibilityService;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * Continue Watching for MovieBox Pro, which announces nothing while it plays: no media session, no
 * notification, no Watch Next entry. Its history never leaves its own screens, so the only place a
 * title exists is the text MovieBox draws on its cards — every card's label is a view it names
 * {@code tvTitle}, with a {@code tvSeasonEpisode} badge beside it on shows, and the card holding
 * focus is the one whose label is filled in. Moving along the row teaches Hume those titles, which
 * then sit on the carousel like any other app's, pictured by name from JustWatch because MovieBox
 * publishes no artwork either.
 *
 * <p>It also resumes from those same cards. MovieBox does export a per-title link, but keyed on its
 * own catalogue id ({@code movieboxprotxchannels://…/playvideo/<id>-<1|0>}), and it publishes that
 * id nowhere the TV can read: no media session, no notification, no Watch Next entry, no readable
 * provider (measured on a Pixel TV-style Chromecast build, and in the APK's own manifest). The cards
 * are the only handle on a title, so Resume walks to the card and presses its own CONTINUE.
 *
 * Only MovieBox's screen is ever read, and only while it is the app in front.
 */
final class ScreenWatch {

    /** The app this reads, and the ids it reads on it. */
    static final String PKG = "com.movieboxpro.androidtv";
    private static final String ID_TITLE = "tvTitle", ID_EPISODE = "tvSeasonEpisode",
            ID_ROW = "row_content";
    /** The one row that is history rather than browsing: MovieBox's "Waiting to Watch". */
    private static final String WATCHING = "waiting to watch";
    /**
     * How long a resume may take. Opening the app to playing the title takes a few seconds; the
     * allowance is for a long row, since a card costs two moves and a row of forty is still walked.
     */
    private static final long RESUME_MS = 40000;
    /**
     * The labels MovieBox puts on the item that plays a title on its card's menu, in the order they
     * are tried: a title part-watched offers CONTINUE, one not started offers PLAY, shows RESUME.
     * Nothing here is per-title — whichever MovieBox offers for the card in front is pressed.
     */
    private static final String[] PLAY_WORDS = {"CONTINUE", "RESUME", "PLAY"};
    /** Rows longer than this many screens are walked no further; each scroll moves a full screen. */
    private static final int SCROLLS = 6;
    /** Bounds the rewind to the row's start; a row that will not rewind is walked from where it is. */
    private static final int REWINDS = 30;

    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static AccessibilityService service;

    private ScreenWatch() {
    }

    /** MovieBox's screen changed: read the cards it draws, once the focus has settled. */
    static void screen(AccessibilityService s) {
        attach(s);
        handler.removeCallbacks(scan);
        handler.postDelayed(scan, 350);
    }

    /** The accessibility service is up: keep it, and carry on with a resume waiting on it. */
    static void attach(AccessibilityService s) {
        service = s;
        if (want != null) {
            handler.removeCallbacks(drive);
            handler.postDelayed(drive, 300);
        }
    }

    static void stop() {
        handler.removeCallbacks(scan);
        handler.removeCallbacks(drive);
        service = null;
        want = null;
    }

    private static final Runnable scan = ScreenWatch::read;

    private static void read() {
        AccessibilityService s = service;
        if (s == null) return;
        AccessibilityNodeInfo root = root(s);
        // Another app may have come to the front before this ran: its screen is not ours to read.
        if (root == null || !PKG.equals(String.valueOf(root.getPackageName()))) return;
        List<AccessibilityNodeInfo> rows = new ArrayList<>();
        collect(root, rows, ID_ROW, WATCHING, 0);
        List<AccessibilityNodeInfo> labels = new ArrayList<>();
        for (AccessibilityNodeInfo row : rows) collect(row, labels, ID_TITLE, null, 0);
        for (AccessibilityNodeInfo label : labels) {
            String title = text(label);
            if (title.isEmpty()) continue;
            String sub = episode(label);
            android.util.Log.i("TvHome", "MovieBox card: \"" + title + "\" " + sub);
            MediaWatchService.Store.recordScreen(s.getApplicationContext(), PKG, title, sub);
        }
    }

    // ---------------------------------------------------------------- resume

    /**
     * The title to walk to, already reduced to letters and digits so the card's label can be
     * compared with it, and how far the walk has got: 0 waiting for the row, 1 walking it, 2
     * opening the card's menu and pressing the item that plays the title.
     */
    private static String want;
    private static long wantUntil;
    private static int wantStep, wantScrolled, wantRewound, wantBacked, wantAt, wantWaits;
    private static boolean wantRegained;

    /**
     * Asks MovieBox, once it is open, to resume {@code title}: walk its Continue Watching row until
     * the card carrying that label has focus, open the card, and press the item MovieBox offers to
     * play it — the same press the viewer would make by hand, which resumes at the saved position.
     * Gives up quietly, leaving the app on that row, when the card is not reached in time.
     */
    static void resume(String title) {
        if (title == null || title.trim().isEmpty()) return;
        want = plain(title);
        wantUntil = System.currentTimeMillis() + RESUME_MS;
        wantStep = wantScrolled = wantRewound = wantBacked = wantAt = wantWaits = 0;
        wantRegained = false;
        handler.removeCallbacks(drive);
        handler.postDelayed(drive, 600);
    }

    private static final Runnable drive = ScreenWatch::step;

    /** One move of the resume walk; it re-posts itself until the title plays or time runs out. */
    private static void step() {
        handler.removeCallbacks(drive);
        AccessibilityService s = service;
        if (want == null) return;
        if (s == null) {
            want = null;  // no accessibility service: nothing can be read or pressed
            return;
        }
        AccessibilityNodeInfo root = root(s);
        if (root == null || !PKG.equals(String.valueOf(root.getPackageName()))) {
            again();  // not MovieBox's screen yet
            return;
        }
        if (wantStep == 2) {
            continuePlaying(root);
            return;
        }
        List<AccessibilityNodeInfo> rows = new ArrayList<>();
        collect(root, rows, ID_ROW, WATCHING, 0);
        if (rows.isEmpty()) {
            // MovieBox comes back to the front in the state it was left in: on a card's own menu,
            // that menu covers the row. Backing out of it is the press the viewer would make.
            if (wantStep == 0 && wantBacked < 2 && coversTheRow(root)) {
                wantBacked++;
                s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
            }
            again();  // the row is still being drawn
            return;
        }
        AccessibilityNodeInfo row = rows.get(0);
        if (wantStep == 0) {
            // MovieBox reopens its row wherever it was left, and only the cards built around that
            // spot are readable. The walk goes left to right, so the row is rewound to its own
            // first card first: otherwise a title earlier in the row — one added since, say —
            // would sit behind the walk and never be visited.
            if (wantRewound < REWINDS
                    && row.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                wantRewound++;
                again();
                return;
            }
            // The walk starts at the earliest card in the row that takes focus, so every card from
            // there on is covered, whether or not a card before it is a card at all (a banner, a
            // spacer, a "see all" tile).
            int start = focusFirst(children(row));
            if (start < 0) {
                again();  // the row is still being laid out
                return;
            }
            wantStep = 1;
            wantAt = start;
            wantWaits = 0;
            again();
            return;
        }
        // MovieBox fills in the label of the card holding focus and of no other, so the focused card
        // is found by its label; the walk moves one card along from it. Stepping from the card that
        // is focused, rather than counting from the start of the row, keeps the walk in order: a
        // focused card is scrolled to the middle, which recycles the views behind it.
        List<AccessibilityNodeInfo> cards = children(row);
        int at = wantAt < cards.size() ? wantAt : -1;
        String seen = at < 0 ? "" : label(cards.get(at));
        if (seen.isEmpty()) {
            // MovieBox fills a card's label in a moment after the focus lands on it, so a card that
            // is still blank has not been read yet — it is not a card without a name. Focus may also
            // have moved on its own; a label anywhere in the row says where it is.
            for (int i = 0; i < cards.size() && seen.isEmpty(); i++) {
                if (i == at) continue;
                String other = label(cards.get(i));
                if (!other.isEmpty()) {
                    at = i;
                    seen = other;
                }
            }
            if (seen.isEmpty()) {
                // Nothing in view names itself: the row is either still drawing, or the walk has
                // reached the end of what MovieBox has loaded. Wait for a label, then take in more.
                if (wantWaits++ < 3) {
                    again();
                    return;
                }
                wantWaits = 0;
                // Focus can sit off the row entirely (a nav strip, a banner left focused): a card
                // that takes it will name itself, so the walk goes on from there instead of
                // scrolling past cards it has not read. Once only, so this cannot become a loop.
                if (!wantRegained) {
                    wantRegained = true;
                    int restart = focusFirst(cards);
                    if (restart >= 0) {
                        wantAt = restart;
                        again();
                        return;
                    }
                }
                if (more(row, cards)) {
                    again();
                    return;
                }
                giveUp("the row would not name its cards");
                return;
            }
        }
        if (plain(seen).equals(want)) {
            if (open(cards.get(at))) {
                android.util.Log.i("TvHome", "MovieBox resume: opening \"" + seen + "\"");
                wantStep = 2;
                handler.postDelayed(drive, 900);
                return;
            }
            giveUp("the card would not open");
            return;
        }
        wantWaits = 0;
        wantAt = at + 1;
        if (wantAt < cards.size()) {
            if (!cards.get(wantAt).performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
                giveUp("the card would not take focus");
                return;
            }
            again();
            return;
        }
        if (more(row, cards)) {
            again();
            return;
        }
        giveUp("no card labelled that on MovieBox's row");
    }

    /**
     * Brings the next stretch of the row into view. A list longer than the screen keeps going until
     * MovieBox itself stops scrolling, so no count of cards is assumed here; a scroll that leaves
     * the same card in front has reached the end of the row.
     */
    private static boolean more(AccessibilityNodeInfo row, List<AccessibilityNodeInfo> cards) {
        if (wantScrolled >= SCROLLS) return false;
        String was = firstLabel(cards);
        if (!row.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return false;
        wantScrolled++;
        wantAt = 0;
        wantWaits = 0;
        String now = firstLabel(children(row));
        return now.isEmpty() || !now.equals(was);
    }

    /** Focuses the earliest card that will take it, returning its place in the row, or -1. */
    private static int focusFirst(List<AccessibilityNodeInfo> cards) {
        for (int i = 0; i < cards.size(); i++) {
            if (cards.get(i).performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return i;
        }
        return -1;
    }

    /** The first card in the row that has been given a name, empty if none has yet. */
    private static String firstLabel(List<AccessibilityNodeInfo> cards) {
        for (AccessibilityNodeInfo card : cards) {
            String name = label(card);
            if (!name.isEmpty()) return name;
        }
        return "";
    }

    /** Whether a card's menu is in front, hiding the row it was opened from. */
    private static boolean coversTheRow(AccessibilityNodeInfo root) {
        for (String item : new String[]{"REPLAY", "TV DETAIL", "MARK AS WATCHED", "REMOVE"}) {
            if (!root.findAccessibilityNodeInfosByText(item).isEmpty()) return true;
        }
        return false;
    }

    /**
     * The card's own menu, opened by the click above: press the item that plays the title. A title
     * part-watched offers CONTINUE, an unwatched one PLAY, series may say RESUME; whichever wording
     * MovieBox uses for the title in front, the first one it offers is the press the viewer makes.
     */
    private static void continuePlaying(AccessibilityNodeInfo root) {
        // The menu is a row of items whose text is in a child view, so the label is matched on the
        // node that carries it and the press goes to the clickable around it.
        for (String word : PLAY_WORDS) {
            for (AccessibilityNodeInfo hit : root.findAccessibilityNodeInfosByText(word)) {
                if (!word.equalsIgnoreCase(text(hit))) continue;
                AccessibilityNodeInfo n = hit;
                while (n != null && !n.isClickable()) n = n.getParent();
                if (n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    android.util.Log.i("TvHome", "MovieBox resume: pressed " + word);
                    want = null;
                    handler.removeCallbacks(drive);
                    return;
                }
            }
        }
        // No menu and no row: the card's own press started the title, so there is nothing left to
        // press. The wait keeps a half-drawn menu from being mistaken for the player.
        List<AccessibilityNodeInfo> rows = new ArrayList<>();
        collect(root, rows, ID_ROW, WATCHING, 0);
        if (rows.isEmpty() && !coversTheRow(root) && wantWaits++ > 3) {
            android.util.Log.i("TvHome", "MovieBox resume: the press started playback");
            want = null;
            handler.removeCallbacks(drive);
            return;
        }
        again();
    }

    private static void again() {
        handler.removeCallbacks(drive);
        if (want == null) return;
        if (System.currentTimeMillis() > wantUntil) {
            giveUp("timed out");
            return;
        }
        handler.postDelayed(drive, 450);
    }

    private static void giveUp(String why) {
        android.util.Log.i("TvHome", "MovieBox resume gave up: " + why);
        want = null;
        handler.removeCallbacks(drive);
    }

    /** The label a card is drawing, empty on every card whose label MovieBox left blank. */
    private static String label(AccessibilityNodeInfo card) {
        AccessibilityNodeInfo title = find(card, ID_TITLE, 0);
        return title == null ? "" : text(title);
    }

    /**
     * Presses a card: the press the D-pad would make. Which view in the card takes it is MovieBox's
     * business — the clickable one, or the focusable one standing in for it — so the card's own
     * ancestors are tried from the inside out.
     */
    private static boolean open(AccessibilityNodeInfo card) {
        AccessibilityNodeInfo n = card;
        for (int i = 0; n != null && i < 10; i++, n = n.getParent()) {
            if ((n.isClickable() || n.isFocusable())
                    && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        }
        return false;
    }

    private static List<AccessibilityNodeInfo> children(AccessibilityNodeInfo n) {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        for (int i = 0, c = n.getChildCount(); i < c; i++) {
            AccessibilityNodeInfo child;
            try {
                child = n.getChild(i);
            } catch (Exception e) {
                continue;
            }
            if (child != null) out.add(child);
        }
        return out;
    }

    private static AccessibilityNodeInfo root(AccessibilityService s) {
        try {
            return s.getRootInActiveWindow();
        } catch (Exception e) {
            return null;
        }
    }

    /** A title reduced to letters and digits, so two spellings of the same name compare equal. */
    private static String plain(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) b.append(Character.toLowerCase(c));
        }
        return b.toString();
    }

    /**
     * Every node under {@code n} carrying view id {@code viewId}, and — when {@code header} is
     * given — only inside a row whose header says that. Which row matters: focusing a card on
     * MovieBox's Featured row is browsing, not watching, and must not put a title on the carousel.
     */
    private static void collect(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out,
                                String viewId, String header, int depth) {
        if (n == null || depth > 40) return;
        if (viewId.equals(id(n)) && (header == null || text(n).toLowerCase().contains(header))) out.add(n);
        for (int i = 0, c = n.getChildCount(); i < c; i++) {
            AccessibilityNodeInfo child;
            try {
                child = n.getChild(i);
            } catch (Exception e) {
                continue;
            }
            collect(child, out, viewId, header, depth + 1);
        }
    }

    /** The badge beside a label ("S29 E4"), empty for a film. */
    private static String episode(AccessibilityNodeInfo label) {
        AccessibilityNodeInfo card = label.getParent();
        AccessibilityNodeInfo badge = card == null ? null : find(card, ID_EPISODE, 0);
        return badge == null ? "" : text(badge);
    }

    private static AccessibilityNodeInfo find(AccessibilityNodeInfo n, String viewId, int depth) {
        if (n == null || depth > 12) return null;
        if (viewId.equals(id(n))) return n;
        for (int i = 0, c = n.getChildCount(); i < c; i++) {
            AccessibilityNodeInfo found;
            try {
                found = find(n.getChild(i), viewId, depth + 1);
            } catch (Exception e) {
                continue;
            }
            if (found != null) return found;
        }
        return null;
    }

    /** The view's own id, without the package prefix MovieBox puts in front of it. */
    private static String id(AccessibilityNodeInfo n) {
        String full = n.getViewIdResourceName();
        return full == null ? "" : full.substring(full.lastIndexOf('/') + 1);
    }

    /** A view's own label: its text, or the description it was given instead (a row's header). */
    private static String text(AccessibilityNodeInfo n) {
        CharSequence t = n.getText();
        if (t == null || t.length() == 0) t = n.getContentDescription();
        return t == null ? "" : t.toString().trim();
    }
}
