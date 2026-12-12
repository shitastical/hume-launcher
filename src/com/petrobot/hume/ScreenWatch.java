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
            ID_ROW = "row_content", ID_LIST = "container_list";
    /** The one row that is history rather than browsing: MovieBox's "Waiting to Watch". */
    private static final String WATCHING = "waiting to watch";
    /** The tab of MovieBox's screen that holds that row; its other tabs show other things. */
    private static final String TAB_HOME = "Featured";
    /**
     * How long a resume may take: opening the app, finding the row from wherever it was left, and a
     * long row walked twice over (rewound, then left to right) all fit inside this.
     */
    private static final long RESUME_MS = 60000;
    /**
     * How long to wait before looking again. A card names itself within a frame or two of taking the
     * focus, so stepping waits only a blink; a scroll and a press that open something get longer.
     */
    private static final long TICK = 90, SETTLE = 220, OPENED = 600;
    /**
     * The least a Back press may follow the one before it: MovieBox answers a Back by closing one
     * screen and starting the next, and pressing again while that next screen is still drawing
     * spends a press on a window that has not arrived yet.
     */
    private static final long BACK_GAP = 700;
    /** How long after MovieBox comes to the front its first screen is still being drawn. */
    private static final long FRONT_GAP = 1000;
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
        // While a resume is walking the row, reading it would mean two walks of the whole screen for
        // every card: the walk itself is what needs the screen then, and the row is already known.
        if (want != null) return;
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
    private static int wantStep, wantScrolled, wantRewound, wantWaits;
    /** 0: walking from where MovieBox left the focus, 1: rewinding to the start, 2: walking again. */
    private static int wantPass;
    /** Whether MovieBox was still starting up, so a screen with no rows yet is not pressed at. */
    private static boolean wantStarting;
    /** How far the walk has gone getting back to the row; each move is counted so none can loop. */
    private static int wantBacks, wantTabs, wantUps, wantRelaunched, wantSettled, wantFocusFails;
    /**
     * When the resume started, when Back was last pressed, and when MovieBox first came to the front
     * after being asked for — all three for pacing the walk.
     */
    private static long wantStart, wantBackAt, wantFrontAt;
    /** The row as last found, kept while MovieBox still answers for it: finding it is a whole scan. */
    private static AccessibilityNodeInfo wantRow;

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
        wantStep = wantScrolled = wantRewound = wantWaits = wantPass = 0;
        wantBacks = wantTabs = wantUps = wantRelaunched = wantSettled = wantFocusFails = 0;
        wantStarting = false;
        wantRow = null;
        wantStart = wantBackAt = wantFrontAt = 0;
        handler.removeCallbacks(drive);
        handler.postDelayed(drive, 150);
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
        if (wantStart == 0) wantStart = System.currentTimeMillis();
        AccessibilityNodeInfo root = root(s);
        if (root == null || !PKG.equals(String.valueOf(root.getPackageName()))) {
            // MovieBox is not in front: still starting, or a Back press left it. Ask it back to the
            // front, and otherwise wait — its screen is not ours to press while it is not there.
            wantStarting = true;
            if (wantBacks > 0 && wantRelaunched++ < 2) launch(s);
            again(SETTLE);
            return;
        }
        if (wantStarting && wantFrontAt == 0) wantFrontAt = System.currentTimeMillis();
        if (wantStep == 2) {
            continuePlaying(root);
            return;
        }
        AccessibilityNodeInfo row = rowOn(root);
        if (row == null) {
            // MovieBox reopens in whatever state it was left in — a title's page, the player, another
            // tab, or scrolled past the row — so the walk gets itself there first.
            navigate(s, root);
            again(SETTLE);
            return;
        }
        wantStarting = false;
        List<AccessibilityNodeInfo> cards = cards(row);
        if (cards.isEmpty()) {
            again(SETTLE);  // the row is still being laid out
            return;
        }
        // MovieBox reopens its row wherever it was left, and only the cards built around that spot
        // are readable. The walk goes left to right, so the row is first taken back to its own first
        // card: a title before that spot — one added since, say — would otherwise never be visited.
        if (wantPass == 0) {
            String was = firstLabel(cards);
            if (wantRewound++ < REWINDS
                    && row.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                // A row already at its first card still accepts the scroll and stays where it is;
                // asking again would spend the whole allowance on a row that will not move.
                String now = firstLabel(cards(row));
                if (!was.isEmpty() && was.equals(now)) wantRewound = REWINDS;
                again(SETTLE);
                return;
            }
            wantPass = 1;
            again(SETTLE);
            return;
        }
        // MovieBox gives the label to the card holding focus and to no other, and marks that card
        // focused, so the walk steps from there. Counting cards from the start of the row would not
        // do: focusing a card scrolls it to the middle and recycles the views behind it.
        int at = focusedIndex(cards);
        if (at < 0) {
            // Focus sits outside the row (a nav strip, a banner left focused): take it on a card and
            // the walk goes on from wherever it lands, instead of scrolling past cards unread.
            if (focusFirst(cards) >= 0) {
                again(SETTLE);
                return;
            }
            if (more(row, cards)) {
                again(SETTLE);
                return;
            }
            giveUp("the row's cards would not take focus");
            return;
        }
        String seen = label(cards.get(at));
        if (seen.isEmpty()) {
            // The label is filled in a moment after the focus lands on it: a card that is still
            // blank has not been read yet, it is not a card without a name.
            if (wantWaits++ < 6) {
                again();
                return;
            }
            wantWaits = 0;
            // Focused but never named: the card in front has nothing to compare, so the walk takes
            // in more of the row rather than mistaking this for the end of it.
            if (more(row, cards)) {
                again(SETTLE);
                return;
            }
            giveUp("the row would not name the card in front");
            return;
        }
        wantWaits = 0;
        if (plain(seen).equals(want)) {
            if (open(cards.get(at))) {
                android.util.Log.i("TvHome", "MovieBox resume: opening \"" + seen + "\"");
                wantStep = 2;
                handler.postDelayed(drive, OPENED);
                return;
            }
            giveUp("the card would not open");
            return;
        }
        // Not this one: one card along.
        if (at + 1 < cards.size()) {
            if (!cards.get(at + 1).performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
                // A row mid-scroll, or a card being recycled, refuses the focus and takes it a
                // moment later: the step is retried from a fresh look rather than ending the walk.
                if (wantFocusFails++ < 5) {
                    again(SETTLE);
                    return;
                }
                giveUp("the card after " + at + " would not take focus");
                return;
            }
            wantFocusFails = 0;
            again();
            return;
        }
        // The end of what is in view: take in more of the row.
        if (more(row, cards)) {
            again(SETTLE);
            return;
        }
        giveUp("no card labelled that on MovieBox's row");
    }

    /**
     * The row's cards, in the order they sit on it. MovieBox's row is a RecyclerView of plain
     * FrameLayouts, each holding the card's own focusable, clickable FrameLayout: the row's children
     * are wrappers, and focusing a wrapper fails, so the card is the first focusable node down.
     */
    private static List<AccessibilityNodeInfo> cards(AccessibilityNodeInfo row) {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        for (AccessibilityNodeInfo wrapper : children(row)) {
            AccessibilityNodeInfo card = focusable(wrapper, 0);
            if (card != null) out.add(card);
        }
        return out;
    }

    /** The first node at or under {@code n} that can hold the focus — the card inside its wrapper. */
    private static AccessibilityNodeInfo focusable(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 3) return null;
        if (n.isFocusable()) return n;
        for (AccessibilityNodeInfo child : children(n)) {
            AccessibilityNodeInfo found = focusable(child, depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    /** Where the focus is on the row, or -1 when it is not on any of its cards. */
    private static int focusedIndex(List<AccessibilityNodeInfo> cards) {
        for (int i = 0; i < cards.size(); i++) {
            if (cards.get(i).isFocused()) return i;
        }
        return -1;
    }

    /**
     * MovieBox's Waiting to Watch row, if it is on screen. The row found last time is kept while
     * MovieBox still answers for it: finding it means walking the whole screen, and the walk asks
     * once for every card it steps over.
     */
    private static AccessibilityNodeInfo rowOn(AccessibilityNodeInfo root) {
        if (wantRow != null) {
            if (wantRow.refresh() && isWatchingRow(wantRow) && wantRow.getChildCount() > 0) return wantRow;
            wantRow = null;
        }
        List<AccessibilityNodeInfo> rows = new ArrayList<>();
        collect(root, rows, ID_ROW, WATCHING, 0);
        if (!rows.isEmpty()) wantRow = rows.get(0);
        return wantRow;
    }

    /** Whether this is the row named by {@code WATCHING}: MovieBox describes the row with its title. */
    private static boolean isWatchingRow(AccessibilityNodeInfo n) {
        return ID_ROW.equals(id(n)) && text(n).toLowerCase().contains(WATCHING);
    }

    /**
     * Gets MovieBox back to the row from wherever the app was left. Its rows live in one scrolling
     * list whose tabs sit at the top of it, so the row is found by scrolling that list up; a title's
     * own page, the player or the search screen is left with Back, the press the viewer would make;
     * and another of its tabs is pressed back to the tab the row is on. Every move is counted, so a
     * screen that refuses them all ends the walk instead of looping on it.
     */
    private static void navigate(AccessibilityService s, AccessibilityNodeInfo root) {
        // MovieBox is still drawing its first screen: the row and its chrome arrive a moment after
        // the app comes to the front, and what is there before them is a splash to leave alone.
        if (wantStarting && wantSettled++ < 3) return;
        wantSettled = 0;
        // The tab bar is on every one of MovieBox's own screens. The row lives on one of its tabs,
        // so being on another tab is a press away — Back would leave the screen entirely.
        AccessibilityNodeInfo home = tab(root, TAB_HOME);
        if (home != null && !home.isSelected()) {
            if (wantTabs++ < 2) {
                android.util.Log.i("TvHome", "MovieBox resume: to the " + TAB_HOME + " tab");
                home.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            } else {
                giveUp("MovieBox would not switch to the " + TAB_HOME + " tab");
            }
            return;
        }
        // On the right tab, but the row sits above the browsing rows: the screen is scrolled up.
        if (wantUps++ < 12 && up(root)) return;
        // Nothing to scroll: a title's page, the player or the search screen is in front, and Back
        // is the press that leaves it.
        long now = System.currentTimeMillis();
        // A resume that had to open MovieBox sees its splash screen first, which carries no tabs, so
        // it reads like a screen to leave; a Back pressed on it lands on nothing and the app spends
        // the opening moments being pushed around instead of drawing the row.
        boolean starting = wantFrontAt != 0 && now - wantFrontAt < FRONT_GAP;
        if (home == null && !starting && wantBacks < 3 && now - wantBackAt >= BACK_GAP) {
            wantBacks++;
            wantBackAt = now;
            android.util.Log.i("TvHome", "MovieBox resume: leaving the screen in front");
            s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
            return;
        }
        if (home == null && (starting || wantBacks < 3)) return;  // the last press is still taking effect
        giveUp("the row is not on MovieBox's " + TAB_HOME + " screen");
    }

    /** Scrolls MovieBox's screen back towards its top, where the row and the tabs sit. */
    private static boolean up(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> lists = new ArrayList<>();
        collect(root, lists, ID_LIST, null, 0);
        for (AccessibilityNodeInfo list : lists) {
            if (list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) return true;
        }
        return false;
    }

    /** The tab bar's entry labelled {@code name}, if that bar is on screen. */
    private static AccessibilityNodeInfo tab(AccessibilityNodeInfo root, String name) {
        for (AccessibilityNodeInfo hit : root.findAccessibilityNodeInfosByText(name)) {
            if (!name.equalsIgnoreCase(text(hit))) continue;
            AccessibilityNodeInfo n = hit;
            for (int i = 0; n != null && i < 4; i++, n = n.getParent()) {
                if (n.isClickable()) return n;
            }
        }
        return null;
    }

    /** Asks MovieBox back to the front on its own first screen, after a Back press left it. */
    private static void launch(AccessibilityService s) {
        android.content.Intent i = s.getPackageManager().getLeanbackLaunchIntentForPackage(PKG);
        if (i == null) i = s.getPackageManager().getLaunchIntentForPackage(PKG);
        if (i == null) return;
        i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            s.startActivity(i);
        } catch (Exception ignored) {
        }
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
        wantWaits = 0;
        String now = firstLabel(cards(row));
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
                    android.util.Log.i("TvHome", "MovieBox resume: pressed " + word + took());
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
        if (rows.isEmpty() && !coversTheRow(root) && wantWaits++ > 8) {
            android.util.Log.i("TvHome", "MovieBox resume: the press started playback");
            want = null;
            handler.removeCallbacks(drive);
            return;
        }
        again(SETTLE);
    }

/**
     * How long the walk has taken so far, for the log: the walk is the only part of a resume that
     * waits on another app, so it is the part worth timing when the whole thing feels slow.
     */
    private static String took() {
        return wantStart == 0 ? "" : " (" + (System.currentTimeMillis() - wantStart) + " ms)";
    }

    private static void again() {
        again(TICK);
    }

    /** Looks again after {@code after} ms, or gives up when the allowance has run out. */
    private static void again(long after) {
        handler.removeCallbacks(drive);
        if (want == null) return;
        if (System.currentTimeMillis() > wantUntil) {
            giveUp("timed out");
            return;
        }
        handler.postDelayed(drive, after);
    }

    private static void giveUp(String why) {
        android.util.Log.i("TvHome", "MovieBox resume gave up: " + why + took());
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
