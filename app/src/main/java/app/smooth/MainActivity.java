package app.smooth;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Smooth — background video shrinker.
 *
 * Home: how much storage was reclaimed + the videos waiting to shrink.
 * Folders: the folders Smooth watches (presets + system-picker SAF folders).
 * History: the permanent ledger of what was compressed/failed/skipped/deleted.
 * Settings: shrink preset, minimum size, replace-vs-keep, auto-scan.
 *
 * Everything runs on-device; there is no INTERNET permission.
 */
public final class MainActivity extends Activity {
    private static final int REQ_NOTIF = 2001;
    private static final int REQ_MEDIA = 2002;
    private static final int REQ_TREE = 2003;

    // palette
    private static final int BG = Color.parseColor("#EEF4F7");
    private static final int INK = Color.parseColor("#10222E");
    private static final int MUTED = Color.parseColor("#5C7180");
    private static final int ACCENT = Color.parseColor("#0E7490");
    private static final int ACCENT_DARK = Color.parseColor("#083F52");
    private static final int GREEN = Color.parseColor("#12805C");
    private static final int AMBER = Color.parseColor("#B45309");
    private static final int RED = Color.parseColor("#B42318");
    private static final int LINE = Color.parseColor("#DCE7EC");
    private static final int CHIP_BG = Color.parseColor("#E3F1F6");

    private enum Tab { HOME, FOLDERS, HISTORY, SETTINGS, LOGS }

    private SmoothPrefs prefs;
    private Ledger ledger;
    private Tab tab = Tab.HOME;
    private final List<ScanEngine.Candidate> candidates = new ArrayList<>();
    private final Map<String, Integer> folderCounts = new HashMap<>();
    private final Map<String, Long> folderBytes = new HashMap<>();
    private boolean scanning = false;
    private String historyFilter = "ALL";
    // multi-select (long-press a waiting row to enter selection mode)
    private boolean selectMode = false;
    private final Set<String> selectedKeys = new HashSet<>();
    // waiting-list sort: 0 size, 1 newest, 2 name
    private volatile int sortMode = 0;

    private FrameLayout contentFrame;
    private LinearLayout tabBar;
    private View progressWrap;
    private ProgressBar progressBar;
    private TextView progressText;
    private boolean wasRunning = false;

    private Runnable afterNotif;
    private Runnable afterMedia;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            updateProgressUi();
            main.postDelayed(this, 400);
        }
    };

    // ------------------------------------------------------------------ setup

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        try { AppLog.init(new File(getFilesDir(), "smooth-log.txt")); } catch (Exception ignored) {}
        AppLog.i("Smooth", "app opened");
        prefs = new SmoothPrefs(this);
        ledger = new Ledger(new File(getFilesDir(), "ledger.txt"));
        ledger.load();
        seedFirstRun();
        buildShell();
        showTab(Tab.HOME);
        if ("history".equals(getIntent().getStringExtra("tab"))) showTab(Tab.HISTORY);
        if ("logs".equals(getIntent().getStringExtra("tab"))) showTab(Tab.LOGS);
        main.post(ticker);
        try { WatchJobService.schedule(this); } catch (Exception ignored) {}
        handleShareIntent(getIntent());
        if (prefs.autoScan()) scanAsync(false);
    }

    @Override protected void onDestroy() {
        main.removeCallbacks(ticker);
        super.onDestroy();
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        handleShareIntent(i);
        if (i != null && "history".equals(i.getStringExtra("tab"))) showTab(Tab.HISTORY);
        if (i != null && "logs".equals(i.getStringExtra("tab"))) showTab(Tab.LOGS);
    }

    private File watchDir() {
        File d = getExternalFilesDir(null);
        File w = new File(d, "watch");
        w.mkdirs();
        return w;
    }

    private void seedFirstRun() {
        if (prefs.firstRunDone()) return;
        try {
            File w = watchDir();
            FolderEntry watch = new FolderEntry(FolderEntry.TYPE_FS, w.getAbsolutePath(), "Watch folder");
            prefs.addFolder(watch);
            boolean empty = true;
            File[] kids = w.listFiles();
            if (kids != null && kids.length > 0) empty = false;
            if (empty) {
                try (InputStream in = getAssets().open("big-demo.mp4");
                     java.io.OutputStream out = new java.io.FileOutputStream(new File(w, "big-demo.mp4"))) {
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        prefs.setFirstRunDone(true);
    }

    // ------------------------------------------------------------------ shell

    private void buildShell() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        // app bar
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(18), dp(14), dp(18), dp(10));
        FrameLayout logo = new FrameLayout(this);
        logo.setBackgroundResource(R.drawable.bg_hero);
        ImageView logoIcon = new ImageView(this);
        logoIcon.setImageResource(R.drawable.ic_launcher_foreground);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER);
        logo.addView(logoIcon, lp);
        bar.addView(logo, new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView appName = text("Smooth", 21, true, INK);
        TextView tagline = text("background video shrinker", 12.5f, false, MUTED);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.leftMargin = dp(12);
        titles.addView(appName, tp);
        titles.addView(tagline, tp);
        bar.addView(titles);
        root.addView(bar);

        // progress wrap (job state, visible on every tab)
        progressWrap = buildProgressWrap();
        progressWrap.setVisibility(View.GONE);
        root.addView(progressWrap);

        contentFrame = new FrameLayout(this);
        root.addView(contentFrame, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackgroundColor(Color.WHITE);
        tabBar.setPadding(dp(6), dp(6), dp(6), dp(8));
        // top hairline
        View hair = new View(this);
        hair.setBackgroundColor(LINE);
        root.addView(hair, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        root.addView(tabBar);
        rebuildTabBar();

        setContentView(root);
    }

    private View buildProgressWrap() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(18), dp(4), dp(18), dp(10));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.getProgressDrawable().setColorFilter(ACCENT, PorterDuff.Mode.SRC_IN);
        LinearLayout.LayoutParams pb = new LinearLayout.LayoutParams(0, dp(6), 1f);
        pb.rightMargin = dp(12);
        row.addView(progressBar, pb);
        TextView cancel = text("Cancel batch", 14, true, RED);
        cancel.setPadding(dp(8), dp(6), dp(8), dp(6));
        cancel.setOnClickListener(v -> {
            CompressService.cancel();
            toast("Cancelling batch after the current frame — the rest stay waiting");
        });
        row.addView(cancel);
        wrap.addView(row);
        progressText = text("", 12.5f, false, MUTED);
        LinearLayout.LayoutParams pt = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pt.topMargin = dp(4);
        wrap.addView(progressText, pt);
        return wrap;
    }

    private void updateProgressUi() {
        boolean run = CompressService.running;
        if (run) {
            progressWrap.setVisibility(View.VISIBLE);
            progressBar.setProgress((int) Math.round(CompressService.progress * 100));
            String label = CompressService.progressLabel;
            if (label != null && !label.isEmpty()) progressText.setText(label);
        } else {
            progressWrap.setVisibility(View.GONE);
            if (wasRunning) {
                // job finished while we watched: refresh everything from disk
                ledger.load();
                rebuildCurrent();
                scanAsync(false);
            }
        }
        wasRunning = run;
    }

    private void rebuildTabBar() {
        tabBar.removeAllViews();
        Tab[] tabs = Tab.values();
        String[] labels = {"Home", "Folders", "History", "Settings", "Logs"};
        int[] icons = {R.drawable.ic_home, R.drawable.ic_folder, R.drawable.ic_history, R.drawable.ic_settings, R.drawable.ic_log};
        for (int i = 0; i < tabs.length; i++) {
            final Tab t = tabs[i];
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER_HORIZONTAL);
            item.setPadding(dp(4), dp(7), dp(4), dp(6));
            boolean sel = t == tab;
            if (sel) {
                GradientDrawable gd = new GradientDrawable();
                gd.setCornerRadius(dp(16));
                gd.setColor(CHIP_BG);
                item.setBackground(gd);
            }
            ImageView iv = new ImageView(this);
            iv.setImageResource(icons[i]);
            iv.setColorFilter(sel ? ACCENT : MUTED, PorterDuff.Mode.SRC_IN);
            FrameLayout iconBox = new FrameLayout(this);
            iconBox.addView(iv, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
            int badge = 0;
            if (t == Tab.HOME) badge = candidates.size();
            else if (t == Tab.HISTORY && ledger != null) { try { ledger.load(); badge = ledger.count(Ledger.Status.COMPRESSED); } catch (Exception ignored) {} }
            if (badge > 0) {
                TextView bd = text(badge > 99 ? "99+" : String.valueOf(badge), 9, true, Color.WHITE);
                bd.setGravity(Gravity.CENTER);
                GradientDrawable bgd = new GradientDrawable();
                bgd.setShape(GradientDrawable.OVAL);
                bgd.setColor(sel ? ACCENT_DARK : RED);
                bd.setBackground(bgd);
                bd.setPadding(dp(4), dp(1), dp(4), dp(2));
                bd.setMinWidth(dp(18));
                FrameLayout.LayoutParams bLp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, dp(18), Gravity.TOP | Gravity.END);
                iconBox.addView(bd, bLp);
            }
            item.addView(iconBox, new LinearLayout.LayoutParams(dp(36), dp(26)));
            item.setContentDescription(labels[i]);
            TextView tv = text(labels[i], 11, sel, sel ? ACCENT : MUTED);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = dp(2);
            item.addView(tv, tlp);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            ilp.leftMargin = dp(3); ilp.rightMargin = dp(3);
            item.setLayoutParams(ilp);
            item.setClickable(true);
            item.setOnClickListener(v -> showTab(t));
            tabBar.addView(item);
        }
    }

    private void showTab(Tab t) {
        tab = t;
        rebuildTabBar();
        rebuildCurrent();
    }

    private void rebuildCurrent() {
        contentFrame.removeAllViews();
        LinearLayout page;
        switch (tab) {
            case FOLDERS: page = buildFolders(); break;
            case HISTORY: page = buildHistory(); break;
            case SETTINGS: page = buildSettings(); break;
            case LOGS: page = buildLogs(); break;
            case HOME:
            default: page = buildHome(); break;
        }
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.addView(page);
        contentFrame.addView(sv);
    }

    // ------------------------------------------------------------------ helpers

    // integer sink used by dropdowns and mode pickers
    private interface IntSink { void apply(int v); }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView text(String s, float sp, boolean bold, int color) {
        TextView tv = new TextView(this);
        tv.setText(s == null ? "" : s);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return tv;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout pageRoot() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(18), dp(6), dp(18), dp(24));
        return p;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackgroundResource(R.drawable.bg_card);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = dp(12);
        c.setLayoutParams(lp);
        return c;
    }

    private void sectionHead(LinearLayout parent, String title, String right) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rp = matchWrap();
        rp.topMargin = dp(20);
        row.setLayoutParams(rp);
        TextView t = text(title, 17, true, INK);
        row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (right != null && !right.isEmpty()) row.addView(text(right, 13, false, ACCENT));
        parent.addView(row);
    }

    private TextView chip(String label, int fg, int bg) {
        TextView tv = text(label, 10.5f, true, fg);
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(20));
        gd.setColor(bg);
        tv.setBackground(gd);
        tv.setPadding(dp(9), dp(4), dp(9), dp(5));
        tv.setSingleLine(true);
        return tv;
    }

    private LinearLayout pillButton(String label, int iconRes, boolean primary) {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.HORIZONTAL);
        b.setGravity(Gravity.CENTER);
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(28));
        if (primary) gd.setColor(Color.WHITE);
        else { gd.setColor(Color.TRANSPARENT); gd.setStroke(dp(1.5f), Color.WHITE); }
        b.setBackground(gd);
        b.setPadding(dp(16), dp(11), dp(16), dp(11));
        if (iconRes != 0) {
            ImageView iv = new ImageView(this);
            iv.setImageResource(iconRes);
            iv.setColorFilter(primary ? ACCENT_DARK : Color.WHITE, PorterDuff.Mode.SRC_IN);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(19), dp(19));
            ilp.rightMargin = dp(8);
            b.addView(iv, ilp);
        }
        TextView btnLabel = text(label, 14.5f, true, primary ? ACCENT_DARK : Color.WHITE);
        btnLabel.setSingleLine(true);
        b.addView(btnLabel);
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private LinearLayout primaryButton(String label, int iconRes) {
        LinearLayout b = pillButton(label, iconRes, true);
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(28));
        gd.setColor(ACCENT);
        b.setBackground(gd);
        // recolor children for on-accent
        for (int i = 0; i < b.getChildCount(); i++) {
            View ch = b.getChildAt(i);
            if (ch instanceof ImageView) ((ImageView) ch).setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
            if (ch instanceof TextView) ((TextView) ch).setTextColor(Color.WHITE);
        }
        return b;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    /**
     * A compact framework Spinner (dropdown list) wired to a callback.
     * The programmatic initial selection does NOT fire the callback; only
     * real user picks do.
     */
    private Spinner drop(String[] items, int selection, final IntSink onPick) {
        Spinner s = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(ad);
        if (selection >= 0 && selection < items.length) s.setSelection(selection);
        s.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            private boolean boot = true;
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View v, int pos, long id) {
                if (boot) { boot = false; return; }
                onPick.apply(pos);
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
        });
        return s;
    }

    private String fmtDate(long ms) {
        if (ms <= 0) return "—";
        return new SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(new Date(ms));
    }

    private String fmtDateFull(long ms) {
        if (ms <= 0) return "—";
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(new Date(ms));
    }

    // ------------------------------------------------------------------ HOME

    /** Rounded icon tile used at the top of empty-state cards. */
    private FrameLayout iconTile(int iconRes) {
        FrameLayout tile = new FrameLayout(this);
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(14));
        gd.setColor(CHIP_BG);
        tile.setBackground(gd);
        ImageView iv = new ImageView(this);
        iv.setImageResource(iconRes);
        iv.setColorFilter(ACCENT, PorterDuff.Mode.SRC_IN);
        tile.addView(iv, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48), dp(48));
        lp.bottomMargin = dp(10);
        tile.setLayoutParams(lp);
        return tile;
    }

    private LinearLayout buildHome() {
        LinearLayout p = pageRoot();
        List<FolderEntry> folders = prefs.folders();
        ledger.load();

        // status pill
        String statusText;
        if (folders.isEmpty()) statusText = "● No folders watched yet";
        else statusText = "● Watching " + folders.size() + " folder" + (folders.size() == 1 ? "" : "s")
                + (prefs.autoScan() ? " · auto-scan on" : " · auto-scan off");
        LinearLayout pillRow = new LinearLayout(this);
        pillRow.setOrientation(LinearLayout.HORIZONTAL);
        pillRow.addView(chip(statusText, ACCENT_DARK, CHIP_BG));
        p.addView(pillRow);

        // hero card
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setBackgroundResource(R.drawable.bg_hero);
        hero.setPadding(dp(20), dp(18), dp(20), dp(18));
        LinearLayout.LayoutParams heroLp = matchWrap();
        heroLp.topMargin = dp(12);
        hero.setLayoutParams(heroLp);

        hero.addView(text("RECLAIM YOUR STORAGE", 11.5f, true, Color.parseColor("#BFE9F5")));
        long saved = ledger.totalSaved();
        TextView savedBig = text(saved > 0 ? CompressPlanner.Fmt.size(saved) + " saved" : "0 B saved yet", 30, true, Color.WHITE);
        LinearLayout.LayoutParams sbLp = matchWrap();
        sbLp.topMargin = dp(4);
        hero.addView(savedBig, sbLp);
        int doneCount = ledger.count(Ledger.Status.COMPRESSED);
        String sub = doneCount == 0
                ? "Large videos in your folders get shrunk in place — originals replaced, history remembered."
                : doneCount + " video" + (doneCount == 1 ? "" : "s") + " compressed · originals " + (prefs.keepOriginal() ? "kept" : "replaced");
        TextView heroSub = text(sub, 13.5f, false, Color.parseColor("#D7F0F7"));
        LinearLayout.LayoutParams hsLp = matchWrap();
        hsLp.topMargin = dp(4);
        hero.addView(heroSub, hsLp);

        LinearLayout ctaRow = new LinearLayout(this);
        ctaRow.setOrientation(LinearLayout.HORIZONTAL);
        ctaRow.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams ctaLp = matchWrap();
        ctaLp.topMargin = dp(16);
        ctaRow.setLayoutParams(ctaLp);
        LinearLayout scanBtn = pillButton(scanning ? "Scanning…" : "Scan now", R.drawable.ic_search, true);
        scanBtn.setOnClickListener(v -> scanAsync(true));
        LinearLayout.LayoutParams s1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        s1.rightMargin = dp(10);
        ctaRow.addView(scanBtn, s1);
        String allLabel = candidates.isEmpty() ? "Shrink all" : "Shrink all (" + candidates.size() + ")";
        LinearLayout allBtn = pillButton(allLabel, R.drawable.ic_shrink, false);
        if (candidates.isEmpty() || CompressService.running) {
            allBtn.setAlpha(0.45f);
        } else {
            allBtn.setOnClickListener(v -> confirmCompressAll());
        }
        ctaRow.addView(allBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        hero.addView(ctaRow);
        p.addView(hero);

        // waiting list
        long pendingBytes = ScanEngine.totalSize(candidates);
        sectionHead(p, "Waiting to shrink",
                candidates.isEmpty() ? "" : candidates.size() + " · " + CompressPlanner.Fmt.size(pendingBytes));

        if (selectMode) {
            LinearLayout barCard = card();
            LinearLayout barRow = new LinearLayout(this);
            barRow.setOrientation(LinearLayout.HORIZONTAL);
            barRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView selCount = text(selectedKeys.size() + " selected", 14, true, INK);
            selCount.setSingleLine(true);
            selCount.setEllipsize(android.text.TextUtils.TruncateAt.END);
            barRow.addView(selCount, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView actAll = text("All", 14, true, ACCENT);
            actAll.setPadding(dp(8), dp(10), dp(8), dp(10));
            actAll.setClickable(true);
            actAll.setOnClickListener(v -> {
                for (ScanEngine.Candidate c : candidates) selectedKeys.add(candKey(c));
                rebuildCurrent();
            });
            barRow.addView(actAll);
            TextView actDone = text("Done", 14, true, MUTED);
            actDone.setPadding(dp(8), dp(10), dp(6), dp(10));
            actDone.setClickable(true);
            actDone.setOnClickListener(v -> { clearSelection(); rebuildCurrent(); });
            barRow.addView(actDone);
            barCard.addView(barRow);
            // second row: the two batch actions (one row of four squeezed
            // the count text to vertical on narrow screens)
            LinearLayout actRow = new LinearLayout(this);
            actRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams arLp = matchWrap(); arLp.topMargin = dp(2);
            actRow.setLayoutParams(arLp);
            TextView actCompress = text("Compress", 14, true, ACCENT);
            actCompress.setPadding(dp(8), dp(10), dp(12), dp(10));
            actCompress.setClickable(selectedKeys.size() > 0);
            if (selectedKeys.isEmpty()) actCompress.setAlpha(0.4f);
            actCompress.setOnClickListener(v -> compressSelected());
            actRow.addView(actCompress, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView actSkip = text("Cancel shrink", 14, true, RED);
            actSkip.setPadding(dp(8), dp(10), dp(8), dp(10));
            actSkip.setClickable(selectedKeys.size() > 0);
            if (selectedKeys.isEmpty()) actSkip.setAlpha(0.4f);
            actSkip.setOnClickListener(v -> confirmCancelSelected());
            actRow.addView(actSkip);
            barCard.addView(actRow);
            p.addView(barCard);
            TextView selHint = text("Tap rows to select. Cancel shrink removes videos from the waiting list (they won't be offered again unless the file changes).", 12, false, MUTED);
            LinearLayout.LayoutParams shLp = matchWrap(); shLp.topMargin = dp(6);
            selHint.setLayoutParams(shLp);
            p.addView(selHint);
        }

        if (!candidates.isEmpty() && !selectMode) {
            LinearLayout batchRow = new LinearLayout(this);
            batchRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams brLp = matchWrap(); brLp.topMargin = dp(10);
            batchRow.setLayoutParams(brLp);
            TextView selBtn = chip("Select", ACCENT_DARK, CHIP_BG);
            LinearLayout.LayoutParams sbLp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sbLp2.rightMargin = dp(8);
            selBtn.setLayoutParams(sbLp2);
            selBtn.setClickable(true);
            selBtn.setOnClickListener(v -> {
                selectMode = true;
                rebuildCurrent();
            });
            batchRow.addView(selBtn);
            TextView cancelAllBtn = chip("Cancel all waiting", RED, Color.parseColor("#FDECEA"));
            LinearLayout.LayoutParams caLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            caLp.rightMargin = dp(8);
            cancelAllBtn.setLayoutParams(caLp);
            cancelAllBtn.setClickable(true);
            cancelAllBtn.setOnClickListener(v -> confirmCancelAllWaiting());
            batchRow.addView(cancelAllBtn);
            p.addView(batchRow);
            TextView batchHint = text("Select several videos to compress or cancel them in one batch.", 12, false, MUTED);
            LinearLayout.LayoutParams bhLp = matchWrap(); bhLp.topMargin = dp(4);
            batchHint.setLayoutParams(bhLp);
            p.addView(batchHint);
        }

        if (candidates.size() > 1) {
            LinearLayout sortRow = new LinearLayout(this);
            sortRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams srLp = matchWrap(); srLp.topMargin = dp(10);
            sortRow.setLayoutParams(srLp);
            String[] sortLabels = {"Size", "Newest", "Name"};
            for (int i = 0; i < sortLabels.length; i++) {
                final int mode = i;
                boolean sel = sortMode == mode;
                TextView sc = chip(sel ? "✓ " + sortLabels[i] : sortLabels[i],
                        sel ? Color.WHITE : ACCENT_DARK, sel ? ACCENT : CHIP_BG);
                LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                scLp.rightMargin = dp(8);
                sc.setLayoutParams(scLp);
                sc.setClickable(true);
                sc.setOnClickListener(v -> {
                    sortMode = mode;
                    sortCandidatesList(candidates);
                    rebuildCurrent();
                });
                sortRow.addView(sc);
            }
            p.addView(sortRow);
        }

        if (folders.isEmpty()) {
            LinearLayout c = card();
            c.addView(iconTile(R.drawable.ic_folder));
            c.addView(text("No folders yet", 16, true, INK));
            TextView body = text("Point Smooth at the folders where your big downloads land — Download, or any folder via the system picker.", 13.5f, false, MUTED);
            LinearLayout.LayoutParams bLp = matchWrap(); bLp.topMargin = dp(6);
            c.addView(body, bLp);
            LinearLayout go = primaryButton("Add a folder", R.drawable.ic_folder);
            LinearLayout.LayoutParams gLp = matchWrap(); gLp.topMargin = dp(12);
            go.setLayoutParams(gLp);
            go.setOnClickListener(v -> showTab(Tab.FOLDERS));
            c.addView(go);
            p.addView(c);
        } else if (candidates.isEmpty()) {
            LinearLayout c = card();
            c.addView(iconTile(R.drawable.ic_shrink));
            c.addView(text("All tidy", 16, true, INK));
            TextView body = text(scanning ? "Scanning your folders…" : "No videos over " + prefs.minSizeMb() + " MB are waiting. New downloads will show up here after a scan.",
                    13.5f, false, MUTED);
            LinearLayout.LayoutParams bLp = matchWrap(); bLp.topMargin = dp(6);
            c.addView(body, bLp);
            p.addView(c);
        } else {
            int shown = Math.min(candidates.size(), 60);
            for (int i = 0; i < shown; i++) {
                p.addView(candidateRow(candidates.get(i)));
            }
            if (candidates.size() > shown) {
                TextView more = text("+ " + (candidates.size() - shown) + " more — use Shrink all", 13, false, MUTED);
                LinearLayout.LayoutParams mLp = matchWrap(); mLp.topMargin = dp(10);
                more.setLayoutParams(mLp);
                p.addView(more);
            }
        }

        // last scan line
        long last = prefs.lastScanAt();
        if (last > 0) {
            TextView ls = text("Last scan " + fmtDate(last) + " · " + folders.size() + " folders · min " + prefs.minSizeMb() + " MB",
                    12, false, MUTED);
            LinearLayout.LayoutParams lsLp = matchWrap();
            lsLp.topMargin = dp(16);
            ls.setLayoutParams(lsLp);
            p.addView(ls);
        }
        return p;
    }

    private String candKey(ScanEngine.Candidate c) { return c.path + "|" + c.size; }

    private void sortCandidatesList(List<ScanEngine.Candidate> list) {
        final int m = sortMode;
        java.util.Collections.sort(list, (a, b) -> {
            if (m == 1) return Long.compare(b.lastModified, a.lastModified);
            if (m == 2) return a.name.compareToIgnoreCase(b.name);
            return Long.compare(b.size, a.size);
        });
    }

    private void toggleSelected(ScanEngine.Candidate c) {
        String k = candKey(c);
        if (!selectedKeys.remove(k)) selectedKeys.add(k);
        if (selectedKeys.isEmpty()) selectMode = false;
        rebuildCurrent();
    }

    private void clearSelection() {
        selectedKeys.clear();
        selectMode = false;
    }

    private LinearLayout candidateRow(final ScanEngine.Candidate c) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        if (selectedKeys.contains(candKey(c))) {
            GradientDrawable selBg = new GradientDrawable();
            selBg.setCornerRadius(dp(20));
            selBg.setColor(Color.parseColor("#EAF5F9"));
            selBg.setStroke(dp(2), ACCENT);
            row.setBackground(selBg);
        } else {
            row.setBackgroundResource(R.drawable.bg_card);
        }
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams rp = matchWrap();
        rp.topMargin = dp(10);
        rp.leftMargin = dp(1); rp.rightMargin = dp(1);
        row.setLayoutParams(rp);
        row.setClickable(true);

        // thumb: gradient + play glyph until a real frame arrives (guest keeps fallback)
        FrameLayout thumb = new FrameLayout(this);
        thumb.setBackgroundResource(R.drawable.bg_thumb);
        ImageView play = new ImageView(this);
        play.setImageResource(R.drawable.ic_play);
        play.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
        thumb.addView(play, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
        final ImageView thumbImg = new ImageView(this);
        thumbImg.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbImg.setVisibility(View.GONE);
        thumb.addView(thumbImg, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (c.probe != null && c.probe.durationMs > 0) {
            TextView durBadge = text(CompressPlanner.Fmt.duration(c.probe.durationMs), 9, true, Color.WHITE);
            GradientDrawable dbg = new GradientDrawable();
            dbg.setCornerRadius(dp(8));
            dbg.setColor(Color.argb(170, 0, 0, 0));
            durBadge.setBackground(dbg);
            durBadge.setPadding(dp(6), dp(2), dp(6), dp(3));
            FrameLayout.LayoutParams dbLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
            dbLp.bottomMargin = dp(4);
            dbLp.rightMargin = dp(4);
            thumb.addView(durBadge, dbLp);
        }
        LinearLayout.LayoutParams thLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        thLp.rightMargin = dp(12);
        row.addView(thumb, thLp);
        loadThumb(c, thumbImg, play);

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        TextView name = text(c.name, 14.5f, true, INK);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        mid.addView(name);
        String meta = candidateMeta(c);
        TextView metaTv = text(meta, 12.5f, false, MUTED);
        metaTv.setSingleLine(true);
        metaTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams mLp = matchWrap(); mLp.topMargin = dp(2);
        mid.addView(metaTv, mLp);
        // plan line
        String planLine = candidatePlanLine(c);
        if (planLine != null) {
            TextView pl = text(planLine, 12, true, GREEN);
            LinearLayout.LayoutParams plLp = matchWrap(); plLp.topMargin = dp(2);
            mid.addView(pl, plLp);
        }
        // per-video shrink mode: a dropdown list, independent of the global/folder mode
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams mrLp = matchWrap(); mrLp.topMargin = dp(4);
        modeRow.setLayoutParams(mrLp);
        TextView modeLab = text("Mode", 11, true, MUTED);
        LinearLayout.LayoutParams mlLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlLp.rightMargin = dp(6);
        modeRow.addView(modeLab, mlLp);
        final String cam = prefs.candidateMode(c.path, c.size);
        int camIdx = (cam == null || cam.isEmpty()) ? 0 : modeDropdownIndex(cam);
        final Spinner camDrop = drop(modeDropdownItems(), camIdx, pos -> {
            prefs.setCandidateMode(c.path, c.size, modeDropdownValue(pos));
            rebuildCurrent();
        });
        camDrop.setContentDescription("Shrink mode for " + c.name + ". Open the list to change it.");
        LinearLayout.LayoutParams csLp = new LinearLayout.LayoutParams(dp(146), ViewGroup.LayoutParams.WRAP_CONTENT);
        camDrop.setLayoutParams(csLp);
        modeRow.addView(camDrop);
        mid.addView(modeRow);
        row.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // batch friendly: remove this one video from the waiting list
        if (!selectMode) {
            TextView cancelOne = text("✕", 16, true, RED);
            cancelOne.setPadding(dp(8), dp(10), dp(8), dp(10));
            cancelOne.setClickable(true);
            cancelOne.setContentDescription("Cancel shrink for " + c.name + " (removes it from the waiting list)");
            cancelOne.setOnClickListener(v -> skipCandidate(c));
            LinearLayout.LayoutParams coLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            coLp.rightMargin = dp(2);
            cancelOne.setLayoutParams(coLp);
            row.addView(cancelOne);
        }

        // quick compress button
        FrameLayout qb = new FrameLayout(this);
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(ACCENT);
        qb.setBackground(gd);
        ImageView sh = new ImageView(this);
        sh.setImageResource(R.drawable.ic_shrink);
        sh.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
        qb.addView(sh, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        qb.setClickable(true);
        qb.setContentDescription("Compress " + c.name);
        qb.setVisibility(selectMode ? View.GONE : View.VISIBLE);
        qb.setOnClickListener(v -> confirmCompressOne(c));
        LinearLayout.LayoutParams qbLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        qbLp.leftMargin = dp(8);
        row.addView(qb, qbLp);

        row.setOnClickListener(v -> {
            if (selectMode) toggleSelected(c);
            else showCandidateDetail(c);
        });
        row.setOnLongClickListener(v -> {
            selectMode = true;
            toggleSelected(c);
            return true;
        });
        return row;
    }

    // ---- thumbnails (memory LRU + disk JPEG cache; failures keep the gradient) ----

    private static final ExecutorService THUMB_BG = Executors.newSingleThreadExecutor();
    private final Map<String, Bitmap> thumbMem = java.util.Collections.synchronizedMap(
            new LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Bitmap> eldest) { return size() > 48; }
            });

    private void loadThumb(final ScanEngine.Candidate c, final ImageView target, final ImageView playIcon) {
        loadThumbPath(c.path, c.size, c.lastModified, target, playIcon);
    }

    private void loadThumbPath(final String path, long size, long mtime, final ImageView target, final ImageView playIcon) {
        final String key = path + "|" + size + "|" + mtime;
        Bitmap hit = thumbMem.get(key);
        if (hit != null) {
            target.setImageBitmap(hit);
            target.setVisibility(View.VISIBLE);
            if (playIcon != null) playIcon.setVisibility(View.GONE);
            return;
        }
        THUMB_BG.execute(() -> {
            Bitmap bmp = decodeThumbDisk(key);
            if (bmp == null) bmp = generateThumbPath(path, key);
            if (bmp != null) thumbMem.put(key, bmp);
            final Bitmap show = bmp;
            runOnUiThread(() -> {
                if (show != null && target.isAttachedToWindow()) {
                    target.setImageBitmap(show);
                    target.setVisibility(View.VISIBLE);
                    if (playIcon != null) playIcon.setVisibility(View.GONE);
                }
            });
        });
    }

    private File thumbFile(String key) {
        File dir = new File(getCacheDir(), "thumbs");
        dir.mkdirs();
        return new File(dir, Integer.toHexString(key.hashCode()) + ".jpg");
    }

    /** Bound the on-disk thumbnail cache (RAM/disk respectful): keep the newest ~150 files. */
    private void pruneThumbs() {
        try {
            File dir = new File(getCacheDir(), "thumbs");
            File[] files = dir.listFiles();
            if (files == null || files.length <= 200) return;
            java.util.Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            int excess = files.length - 150;
            for (int i = 0; i < excess && i < files.length; i++) {
                try { files[i].delete(); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    private Bitmap decodeThumbDisk(String key) {
        try {
            File f = thumbFile(key);
            if (!f.isFile() || f.length() == 0) return null;
            return BitmapFactory.decodeFile(f.getAbsolutePath());
        } catch (Exception e) {
            return null;
        }
    }

    private Bitmap generateThumbPath(String path, String key) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        ParcelFileDescriptor pfd = null;
        try {
            if (SafFolders.isSafPath(path)) {
                pfd = getContentResolver().openFileDescriptor(
                        Uri.parse(SafFolders.docUriOf(path)), "r");
                if (pfd == null) return null;
                mmr.setDataSource(pfd.getFileDescriptor());
            } else {
                mmr.setDataSource(path);
            }
            Bitmap frame = null;
            try { frame = mmr.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC); } catch (Exception ignored) {}
            if (frame == null) { try { frame = mmr.getFrameAtTime(); } catch (Exception ignored) {} }
            if (frame == null) return null;
            int tw = 240;
            Bitmap scaled = frame.getWidth() > tw
                    ? Bitmap.createScaledBitmap(frame, tw, Math.max(1, frame.getHeight() * tw / frame.getWidth()), true)
                    : frame;
            try (FileOutputStream out = new FileOutputStream(thumbFile(key))) {
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out);
            } catch (Exception ignored) {}
            pruneThumbs();
            return scaled;
        } catch (Exception e) {
            return null; // headless guest (no extractor) lands here: gradient fallback
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
            if (pfd != null) try { pfd.close(); } catch (Exception ignored) {}
        }
    }

    private String candidateMeta(ScanEngine.Candidate c) {
        StringBuilder sb = new StringBuilder();
        sb.append(CompressPlanner.Fmt.size(c.size));
        if (c.probe != null) {
            if (c.probe.durationMs > 0) sb.append(" · ").append(CompressPlanner.Fmt.duration(c.probe.durationMs));
            int dw = c.probe.displayWidth(), dh = c.probe.displayHeight();
            if (dw > 0 && dh > 0) sb.append(" · ").append(dw).append("×").append(dh);
        }
        return sb.toString();
    }

    private String candidatePlanLine(ScanEngine.Candidate c) {
        if (c.probe == null) return null;
        CompressPlanner.Plan plan = prefs.planForCandidate(c);
        if (plan.estOutBytes <= 0) return "→ " + plan.summary;
        long pct = c.size > 0 ? Math.round((plan.estOutBytes * 100.0) / c.size) : 100;
        if (pct >= 98) return "→ already small (" + plan.summary + ")";
        return "→ ~" + CompressPlanner.Fmt.size(plan.estOutBytes) + " (−" + (100 - pct) + "%)";
    }

    // ------------------------------------------------------------------ FOLDERS

    private static final String[][] PRESETS = {
            {"Download", "Download"},
            {"Movies", "Movies"},
            {"Pictures", "Pictures"},
            {"DCIM", "DCIM"},
    };

    private LinearLayout buildFolders() {
        LinearLayout p = pageRoot();
        LinearLayout intro = card();
        intro.addView(text("How watching works", 16, true, INK));
        String[] steps = {
                "1 · Add the folders where big videos land (Instagram downloads, camera exports…).",
                "2 · Smooth spots videos over " + prefs.minSizeMb() + " MB when you scan or open the app.",
                "3 · Compress replaces each original in place — or keeps it, if you prefer — and remembers everything in History.",
        };
        for (String s : steps) {
            TextView t = text(s, 13.5f, false, MUTED);
            LinearLayout.LayoutParams lp = matchWrap(); lp.topMargin = dp(6);
            intro.addView(t, lp);
        }
        p.addView(intro);

        sectionHead(p, "Your folders", "");
        TextView modeHint = text("Use a folder's Mode dropdown to override the global shrink preset for that folder only. Tap the folder row for more options.", 12.5f, false, MUTED);
        LinearLayout.LayoutParams mhLp = matchWrap(); mhLp.topMargin = dp(4);
        modeHint.setLayoutParams(mhLp);
        p.addView(modeHint);
        List<FolderEntry> folders = prefs.folders();
        if (folders.isEmpty()) {
            LinearLayout c = card();
            c.addView(text("Nothing watched yet — add your first folder below.", 13.5f, false, MUTED));
            p.addView(c);
        }
        for (final FolderEntry f : folders) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackgroundResource(R.drawable.bg_card);
            row.setPadding(dp(14), dp(12), dp(8), dp(12));
            LinearLayout.LayoutParams rp = matchWrap();
            rp.topMargin = dp(10);
            row.setLayoutParams(rp);

            FrameLayout ib = new FrameLayout(this);
            GradientDrawable gd = new GradientDrawable();
            gd.setCornerRadius(dp(12)); gd.setColor(CHIP_BG);
            ib.setBackground(gd);
            ImageView iv = new ImageView(this);
            iv.setImageResource(R.drawable.ic_folder);
            iv.setColorFilter(ACCENT, PorterDuff.Mode.SRC_IN);
            ib.addView(iv, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
            row.addView(ib, new LinearLayout.LayoutParams(dp(44), dp(44)));

            LinearLayout mid = new LinearLayout(this);
            mid.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            midLp.leftMargin = dp(12);
            mid.setLayoutParams(midLp);
            mid.addView(text(f.label, 15, true, INK));
            TextView path = text(f.isSaf() ? f.displayPath() : f.path, 12, false, MUTED);
            path.setSingleLine(true);
            path.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams pp = matchWrap(); pp.topMargin = dp(2);
            mid.addView(path, pp);
            String meta;
            Integer cnt = folderCounts.get(f.key());
            Long byt = folderBytes.get(f.key());
            if (!f.isSaf() && !new File(f.path).exists()) meta = "Not found on this device";
            else if (cnt != null && byt != null && cnt > 0) meta = cnt + " large · " + CompressPlanner.Fmt.size(byt);
            else meta = scanning ? "Scanning…" : "No large videos found";
            TextView mt = text(meta, 12, false, ACCENT);
            LinearLayout.LayoutParams mp = matchWrap(); mp.topMargin = dp(2);
            mid.addView(mt, mp);
            // per-folder controls: mode dropdown list + compress-all-in-folder chip
            LinearLayout chipsRow = new LinearLayout(this);
            chipsRow.setOrientation(LinearLayout.HORIZONTAL);
            chipsRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams crLp = matchWrap(); crLp.topMargin = dp(6);
            chipsRow.setLayoutParams(crLp);
            // mode dropdown (list, not tap-to-cycle)
            final String[] modeItems = modeDropdownItems();
            final Spinner modeSp = drop(modeItems, modeDropdownIndex(f.mode), pos -> setFolderMode(f, modeDropdownValue(pos)));
            modeSp.setContentDescription("Shrink mode for " + f.label + ": " + folderModeLabel(f.mode) + ". Open the list to change it.");
            LinearLayout.LayoutParams msLp = new LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.WRAP_CONTENT);
            msLp.rightMargin = dp(8);
            modeSp.setLayoutParams(msLp);
            chipsRow.addView(modeSp);
            final TextView folderCompress = chip("Compress all here", ACCENT, CHIP_BG);
            folderCompress.setPadding(dp(10), dp(6), dp(10), dp(7));
            folderCompress.setClickable(true);
            folderCompress.setContentDescription("Compress all waiting videos in " + f.label);
            folderCompress.setOnClickListener(v -> compressAllInFolder(f));
            chipsRow.addView(folderCompress);
            mid.addView(chipsRow);
            row.addView(mid);

            FrameLayout del = new FrameLayout(this);
            ImageView dv = new ImageView(this);
            dv.setImageResource(R.drawable.ic_delete);
            dv.setColorFilter(RED, PorterDuff.Mode.SRC_IN);
            del.addView(dv, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
            del.setClickable(true);
            del.setContentDescription("Stop watching " + f.label);
            del.setOnClickListener(v -> confirmRemoveFolder(f));
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dp(44), dp(44));
            row.addView(del, dLp);
            // tapping the folder row opens more options
            row.setClickable(true);
            row.setOnClickListener(v -> folderMenu(f));
            p.addView(row);
        }

        sectionHead(p, "Add a folder", "");
        // preset chips
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams chLp = matchWrap(); chLp.topMargin = dp(10);
        chips.setLayoutParams(chLp);
        for (String[] preset : PRESETS) {
            final String label = preset[0];
            final String dirName = preset[1];
            boolean added = hasFolderPath(presetPath(dirName));
            TextView chipView = chip(added ? "✓ " + label : "+ " + label,
                    added ? GREEN : ACCENT_DARK, added ? Color.parseColor("#E2F4EA") : CHIP_BG);
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cp.rightMargin = dp(8);
            chipView.setLayoutParams(cp);
            if (!added) chipView.setOnClickListener(v -> addPresetFolder(label, dirName));
            chips.addView(chipView);
        }
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.addView(chips);
        p.addView(hsv);

        LinearLayout pick = primaryButton("Pick any folder (system picker)", R.drawable.ic_folder);
        LinearLayout.LayoutParams pkLp = matchWrap(); pkLp.topMargin = dp(14);
        pick.setLayoutParams(pkLp);
        pick.setOnClickListener(v -> pickFolderTree());
        p.addView(pick);

        TextView note = text("Presets use Android's media permission. The picker works for any folder, including SD cards.", 12.5f, false, MUTED);
        LinearLayout.LayoutParams nLp = matchWrap(); nLp.topMargin = dp(10);
        note.setLayoutParams(nLp);
        p.addView(note);
        return p;
    }

    private String folderModeLabel(String rawMode) {
        if (rawMode == null || rawMode.isEmpty()) return "Global";
        if (rawMode.startsWith(SmoothPrefs.PRESET_PREFIX)) {
            return "\u25c6 " + rawMode.substring(SmoothPrefs.PRESET_PREFIX.length());
        }
        try {
            switch (CompressPlanner.Mode.valueOf(rawMode)) {
                case BALANCED: return "Balanced";
                case SMALLER: return "Smaller";
                case RES_480: return "480p";
                case RES_720: return "720p";
                case RES_1080: return "1080p";
                case PERCENT: return "% of original";
                case TARGET_SIZE: return "Target MB";
                case LOSSLESS: return "Near-lossless";
                case CUSTOM: return "Custom";
                default: return "Global";
            }
        } catch (Exception e) {
            return "Global";
        }
    }

    /** Dropdown options for a shrink mode: Global + built-ins + every saved
     *  custom preset by name (so one video or folder can use its own preset). */
    private String[] modeDropdownItems() {
        java.util.ArrayList<String> list = new java.util.ArrayList<>();
        list.add("Global");
        list.add("Balanced");
        list.add("Smaller");
        list.add("480p");
        list.add("720p");
        list.add("1080p");
        list.add("% of original");
        list.add("Target MB");
        list.add("Near-lossless");
        for (CustomPreset cp : prefs.presets()) list.add("\u25c6 " + cp.name);
        return list.toArray(new String[0]);
    }

    private int modeDropdownIndex(String mode) {
        if (mode == null || mode.isEmpty()) return 0;
        if (mode.startsWith(SmoothPrefs.PRESET_PREFIX)) {
            String name = mode.substring(SmoothPrefs.PRESET_PREFIX.length());
            List<CustomPreset> ps = prefs.presets();
            for (int i = 0; i < ps.size(); i++) if (ps.get(i).name.equals(name)) return 9 + i;
            return 0;
        }
        try {
            switch (CompressPlanner.Mode.valueOf(mode)) {
                case BALANCED: return 1;
                case SMALLER: return 2;
                case RES_480: return 3;
                case RES_720: return 4;
                case RES_1080: return 5;
                case PERCENT: return 6;
                case TARGET_SIZE: return 7;
                case LOSSLESS: return 8;
                case CUSTOM: {
                    String act = prefs.activePresetName();
                    List<CustomPreset> ps = prefs.presets();
                    for (int i = 0; i < ps.size(); i++) if (ps.get(i).name.equals(act)) return 9 + i;
                    return 0;
                }
                default: return 0;
            }
        } catch (Exception e) {
            return 0;
        }
    }

    private String modeDropdownValue(int pos) {
        if (pos >= 9) {
            List<CustomPreset> ps = prefs.presets();
            int i = pos - 9;
            if (i < ps.size()) return SmoothPrefs.PRESET_PREFIX + ps.get(i).name;
            return "";
        }
        switch (pos) {
            case 1: return CompressPlanner.Mode.BALANCED.name();
            case 2: return CompressPlanner.Mode.SMALLER.name();
            case 3: return CompressPlanner.Mode.RES_480.name();
            case 4: return CompressPlanner.Mode.RES_720.name();
            case 5: return CompressPlanner.Mode.RES_1080.name();
            case 6: return CompressPlanner.Mode.PERCENT.name();
            case 7: return CompressPlanner.Mode.TARGET_SIZE.name();
            case 8: return CompressPlanner.Mode.LOSSLESS.name();
            case 9: return CompressPlanner.Mode.CUSTOM.name();
            default: return "";
        }
    }

    private void setFolderMode(FolderEntry f, String rawMode) {
        List<FolderEntry> all = prefs.folders();
        for (FolderEntry x : all) if (x.key().equals(f.key())) x.mode = rawMode;
        prefs.setFolders(all);
        folderCounts.remove(f.key());
        toast(f.label + ": mode " + folderModeLabel(rawMode));
        rebuildCurrent();
        scanAsync(false);
    }

    private void compressAllInFolder(final FolderEntry f) {
        List<ScanEngine.Candidate> inFolder = new ArrayList<>();
        for (ScanEngine.Candidate c : candidates) if (f.key().equals(c.folderKey)) inFolder.add(c);
        if (inFolder.isEmpty()) {
            toast("No large videos waiting in " + f.label + " yet — scanning");
            scanAsync(false);
        } else {
            confirmCompressList(inFolder, "Shrink in " + f.label);
        }
    }

    private void rescanFolder(final FolderEntry f) {
        folderCounts.remove(f.key());
        folderBytes.remove(f.key());
        toast("Rescanning " + f.label + "…");
        scanAsync(false);
    }

    /** "More options" when tapping a folder row. */
    private void folderMenu(final FolderEntry f) {
        String[] opts = {"Compress all here", "Rescan this folder", "Change shrink mode…", "Stop watching…"};
        new AlertDialog.Builder(this)
                .setTitle(f.label)
                .setItems(opts, (d, w) -> {
                    switch (w) {
                        case 0: compressAllInFolder(f); break;
                        case 1: rescanFolder(f); break;
                        case 2: changeModeDialog(f); break;
                        case 3: confirmRemoveFolder(f); break;
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Single-choice mode list (same options as the folder dropdown). */
    private void changeModeDialog(final FolderEntry f) {
        final String[] items = modeDropdownItems();
        int sel = Math.max(0, modeDropdownIndex(f.mode));
        new AlertDialog.Builder(this)
                .setTitle("Shrink mode for " + f.label)
                .setSingleChoiceItems(items, sel, (d, w) -> {
                    setFolderMode(f, modeDropdownValue(w));
                    d.dismiss();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private String presetPath(String dirName) {
        File dir;
        if ("DCIM".equals(dirName)) dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
        else if ("Movies".equals(dirName)) dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES);
        else if ("Pictures".equals(dirName)) dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES);
        else dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        return dir.getAbsolutePath();
    }

    private boolean hasFolderPath(String path) {
        for (FolderEntry f : prefs.folders()) if (!f.isSaf() && f.path.equals(path)) return true;
        return false;
    }

    private void addPresetFolder(String label, String dirName) {
        String path = presetPath(dirName);
        FolderEntry f = new FolderEntry(FolderEntry.TYPE_FS, path, label);
        prefs.addFolder(f);
        toast(label + " added");
        afterMedia = () -> scanAsync(false);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.READ_MEDIA_VIDEO}, REQ_MEDIA);
        } else {
            Runnable r = afterMedia; afterMedia = null; if (r != null) r.run();
        }
        rebuildCurrent();
    }

    private void pickFolderTree() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            startActivityForResult(i, REQ_TREE);
        } catch (Exception e) {
            toast("No folder picker available on this device.");
        }
    }

    private void confirmRemoveFolder(final FolderEntry f) {
        new AlertDialog.Builder(this)
                .setTitle("Stop watching this folder?")
                .setMessage(f.label + "\nVideos already compressed stay in History; Smooth just stops scanning here.")
                .setPositiveButton("Stop watching", (d, w) -> {
                    prefs.removeFolder(f);
                    folderCounts.remove(f.key());
                    folderBytes.remove(f.key());
                    toast("Folder removed");
                    rebuildCurrent();
                    scanAsync(false);
                })
                .setNegativeButton("Keep", null)
                .show();
    }

    // ------------------------------------------------------------------ HISTORY

    private LinearLayout buildHistory() {
        LinearLayout p = pageRoot();
        ledger.load();
        List<Ledger.Entry> all = ledger.entries();

        LinearLayout sum = card();
        long saved = ledger.totalSaved();
        sum.addView(text("TOTAL SAVED", 11.5f, true, ACCENT));
        TextView big = text(CompressPlanner.Fmt.size(saved), 26, true, INK);
        LinearLayout.LayoutParams bLp = matchWrap(); bLp.topMargin = dp(2);
        sum.addView(big, bLp);
        int comp = ledger.count(Ledger.Status.COMPRESSED);
        int del = ledger.count(Ledger.Status.DELETED);
        String sub = comp + " compressed · " + ledger.count(Ledger.Status.FAILED) + " failed · "
                + ledger.count(Ledger.Status.SKIPPED) + " skipped · " + del + " deleted remembered";
        TextView subTv = text(sub, 13, false, MUTED);
        LinearLayout.LayoutParams sLp = matchWrap(); sLp.topMargin = dp(2);
        sum.addView(subTv, sLp);
        p.addView(sum);

        // filter chips
        String[] filters = {"ALL", "COMPRESSED", "FAILED", "SKIPPED", "DELETED"};
        String[] labels = {"All", "Compressed", "Failed", "Skipped", "Deleted"};
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams chipsLp = matchWrap(); chipsLp.topMargin = dp(14);
        chips.setLayoutParams(chipsLp);
        for (int i = 0; i < filters.length; i++) {
            final String f = filters[i];
            boolean sel = f.equals(historyFilter);
            TextView cv = chip(labels[i], sel ? Color.WHITE : ACCENT_DARK, sel ? ACCENT : CHIP_BG);
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cp.rightMargin = dp(8);
            cv.setLayoutParams(cp);
            cv.setClickable(true);
            cv.setOnClickListener(v -> { historyFilter = f; rebuildCurrent(); });
            chips.addView(cv);
        }
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.addView(chips);
        p.addView(hsv);

        int resettable = ledger.count(Ledger.Status.COMPRESSED)
                + ledger.count(Ledger.Status.FAILED) + ledger.count(Ledger.Status.SKIPPED);
        if (resettable > 0) {
            LinearLayout forget = pillButton("Forget & re-offer all (" + resettable + ") — test presets", 0, false);
            GradientDrawable fgd = new GradientDrawable();
            fgd.setCornerRadius(dp(28));
            fgd.setColor(Color.TRANSPARENT);
            fgd.setStroke(dp(1.5f), AMBER);
            forget.setBackground(fgd);
            for (int i = 0; i < forget.getChildCount(); i++) {
                View ch = forget.getChildAt(i);
                if (ch instanceof ImageView) ((ImageView) ch).setColorFilter(AMBER, PorterDuff.Mode.SRC_IN);
                if (ch instanceof TextView) ((TextView) ch).setTextColor(AMBER);
            }
            LinearLayout.LayoutParams fLp = matchWrap(); fLp.topMargin = dp(10);
            forget.setLayoutParams(fLp);
            forget.setOnClickListener(v -> confirmForgetAll());
            p.addView(forget);
        }

        List<Ledger.Entry> shownList = new ArrayList<>();
        for (Ledger.Entry e : all) {
            if ("ALL".equals(historyFilter) || e.status.name().equals(historyFilter)) shownList.add(e);
        }
        sectionHead(p, "History", shownList.size() + " shown");
        if (shownList.isEmpty()) {
            LinearLayout c = card();
            c.addView(iconTile(R.drawable.ic_history));
            c.addView(text("Nothing here yet", 15, true, INK));
            TextView t = text("Compressed, failed, skipped and deleted videos are remembered here — even after the file itself is gone.",
                    13.5f, false, MUTED);
            LinearLayout.LayoutParams lp = matchWrap(); lp.topMargin = dp(6);
            c.addView(t, lp);
            p.addView(c);
        }
        for (final Ledger.Entry e : shownList) {
            p.addView(historyRow(e));
        }
        return p;
    }

    private LinearLayout historyRow(final Ledger.Entry e) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.bg_card);
        row.setPadding(dp(14), dp(12), dp(12), dp(12));
        LinearLayout.LayoutParams rp = matchWrap();
        rp.topMargin = dp(10);
        row.setLayoutParams(rp);
        row.setClickable(true);

        // thumbnail (result file for compressed/deleted, original otherwise; gradient fallback)
        FrameLayout hthumb = new FrameLayout(this);
        hthumb.setBackgroundResource(R.drawable.bg_thumb);
        ImageView hplay = new ImageView(this);
        hplay.setImageResource(R.drawable.ic_play);
        hplay.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
        hthumb.addView(hplay, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        final ImageView hthumbImg = new ImageView(this);
        hthumbImg.setScaleType(ImageView.ScaleType.CENTER_CROP);
        hthumbImg.setVisibility(View.GONE);
        hthumb.addView(hthumbImg, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams htLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        htLp.rightMargin = dp(12);
        row.addView(hthumb, htLp);
        String thumbPath = (e.status == Ledger.Status.COMPRESSED || e.status == Ledger.Status.DELETED) && !e.newPath.isEmpty()
                ? e.newPath : e.origPath;
        long thumbSize = e.newSize > 0 ? e.newSize : e.origSize;
        if (thumbPath != null && !thumbPath.isEmpty()) loadThumbPath(thumbPath, thumbSize, e.createdAt, hthumbImg, hplay);

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        TextView name = text(e.name, 14.5f, true, INK);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        mid.addView(name);
        String line2;
        switch (e.status) {
            case COMPRESSED:
                line2 = CompressPlanner.Fmt.size(e.origSize) + " → " + CompressPlanner.Fmt.size(e.newSize)
                        + " · −" + CompressPlanner.Fmt.size(e.savedBytes());
                break;
            case DELETED:
                line2 = "Deleted " + (e.newSize > 0 ? CompressPlanner.Fmt.size(e.newSize) : CompressPlanner.Fmt.size(e.origSize)) + " · remembered";
                break;
            case FAILED:
                line2 = "Failed · " + CompressPlanner.Fmt.size(e.origSize) + " original kept";
                break;
            case SKIPPED:
            default:
                line2 = "Skipped · " + CompressPlanner.Fmt.size(e.origSize);
                break;
        }
        TextView l2 = text(line2, 12.5f, false, MUTED);
        l2.setSingleLine(true);
        l2.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams l2Lp = matchWrap(); l2Lp.topMargin = dp(2);
        mid.addView(l2, l2Lp);
        TextView l3 = text(fmtDateFull(e.createdAt) + (e.plan.isEmpty() ? "" : " · " + e.plan), 11.5f, false, MUTED);
        l3.setSingleLine(true);
        l3.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams l3Lp = matchWrap(); l3Lp.topMargin = dp(1);
        mid.addView(l3, l3Lp);
        row.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        int fg, bgc; String label;
        switch (e.status) {
            case COMPRESSED: fg = GREEN; bgc = Color.parseColor("#E2F4EA"); label = "COMPRESSED"; break;
            case FAILED: fg = RED; bgc = Color.parseColor("#FDECEA"); label = "FAILED"; break;
            case SKIPPED: fg = AMBER; bgc = Color.parseColor("#FEF3C7"); label = "SKIPPED"; break;
            case DELETED: fg = MUTED; bgc = Color.parseColor("#EEF2F4"); label = "DELETED"; break;
            default: fg = MUTED; bgc = CHIP_BG; label = e.status.name(); break;
        }
        row.addView(chip(label, fg, bgc));
        row.setOnClickListener(v -> showHistoryDetail(e));
        return row;
    }

    // ------------------------------------------------------------------ LOGS

    /** Internal logcat: Smooth's own log lines (encoder attempts, fed/out
     *  counters, batch results), kept on the phone in files/smooth-log.txt.
     *  This is the first place to look when a compression fails. */
    private LinearLayout buildLogs() {
        LinearLayout p = pageRoot();
        sectionHead(p, "Internal log", AppLog.size() + " lines");

        LinearLayout c = card();
        c.addView(text("Smooth's own logcat", 16, true, INK));
        TextView intro = text("Every encoder attempt, batch start/finish and failure is recorded here and kept on this phone. "
                + "If a shrink fails, copy or share this log — the encoder name, colour format, frames fed/muxed and attempt label "
                + "say exactly which step went wrong.", 13.5f, false, MUTED);
        LinearLayout.LayoutParams inLp = matchWrap(); inLp.topMargin = dp(4);
        c.addView(intro, inLp);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams aLp = matchWrap(); aLp.topMargin = dp(10);
        actions.setLayoutParams(aLp);
        TextView refresh = text("Refresh", 14, true, ACCENT);
        refresh.setPadding(dp(8), dp(10), dp(12), dp(10));
        refresh.setClickable(true);
        refresh.setOnClickListener(v -> rebuildCurrent());
        actions.addView(refresh);
        TextView copy = text("Copy", 14, true, ACCENT);
        copy.setPadding(dp(8), dp(10), dp(12), dp(10));
        copy.setClickable(true);
        copy.setOnClickListener(v -> {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Smooth internal log", AppLog.dump()));
                toast("Internal log copied (" + AppLog.size() + " lines)");
            } catch (Exception e) {
                toast("Couldn't copy the log: " + e.getMessage());
            }
        });
        actions.addView(copy);
        TextView share = text("Share", 14, true, ACCENT);
        share.setPadding(dp(8), dp(10), dp(12), dp(10));
        share.setClickable(true);
        share.setOnClickListener(v -> {
            try {
                String text = AppLog.dump();
                if (text.isEmpty()) { toast("Log is empty"); return; }
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_SUBJECT, "Smooth internal log");
                i.putExtra(Intent.EXTRA_TEXT, text.length() > 100_000 ? text.substring(text.length() - 100_000) : text);
                startActivity(Intent.createChooser(i, "Share internal log"));
            } catch (Exception e) {
                toast("Couldn't share the log: " + e.getMessage());
            }
        });
        actions.addView(share);
        TextView clear = text("Clear", 14, true, RED);
        clear.setPadding(dp(8), dp(10), dp(8), dp(10));
        clear.setClickable(true);
        clear.setOnClickListener(v -> {
            AppLog.clear();
            AppLog.i("Smooth", "log cleared by user");
            toast("Internal log cleared");
            rebuildCurrent();
        });
        actions.addView(clear);
        c.addView(actions);
        p.addView(c);

        // Live phone state (battery/heat/RAM) - refreshed with the page.
        LinearLayout phoneCard = card();
        phoneCard.addView(text("Phone right now", 16, true, INK));
        PhoneGuard.Snapshot ps = PhoneMonitor.snapshot(this);
        StringBuilder pb = new StringBuilder();
        pb.append("Battery: ").append(ps.batteryPct < 0 ? "unknown" : ps.batteryPct + "%")
                .append(ps.charging ? " · charging" : ps.plugged ? " · plugged" : " · unplugged")
                .append(" · ").append(PhoneGuard.tempLabel(ps.tempX10))
                .append(" · health ").append(PhoneGuard.healthLabel(ps.health));
        if (ps.capacityPct >= 0) pb.append(" · capacity ").append(ps.capacityPct).append("%");
        pb.append("\nThermal: ").append(PhoneGuard.thermalLabel(ps.thermal))
                .append(prefs.gentle() ? " (Gentle pauses at MODERATE)" : " (guard pauses at SEVERE)");
        if (ps.processPssKb >= 0) {
            pb.append("\nSmooth RAM (PSS): ").append(CompressPlanner.Fmt.size(ps.processPssKb * 1024L));
        }
        if (ps.cpuTimeMs >= 0) {
            pb.append("\nSmooth CPU time: ").append(CompressPlanner.Fmt.duration(ps.cpuTimeMs)).append(" total");
        }
        if (ps.availMemBytes >= 0 && ps.totalMemBytes > 0) {
            pb.append("\nPhone RAM free: ").append(CompressPlanner.Fmt.size(ps.availMemBytes))
                    .append(" of ").append(CompressPlanner.Fmt.size(ps.totalMemBytes))
                    .append(ps.lowMemory ? " · LOW" : "");
        }
        pb.append("\nGuard: ").append(prefs.batteryGuard()
                ? "ON - pauses (never cancels) below " + prefs.batteryPausePct()
                        + "% unplugged, at 42.0°C, or on thermal throttling"
                : "OFF - compression will not pause for battery/heat");
        TextView phoneBody = text(pb.toString(), 13.5f, false, MUTED);
        LinearLayout.LayoutParams pbLp = matchWrap(); pbLp.topMargin = dp(4);
        phoneBody.setLayoutParams(pbLp);
        phoneCard.addView(phoneBody);
        p.addView(phoneCard);

        LinearLayout logCard = card();
        logCard.addView(text("Latest lines", 14, true, INK));
        TextView body = text(AppLog.size() == 0 ? "No log lines yet — compress a video and the attempt details will appear here."
                : AppLog.dump(500), 11, false, INK);
        body.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        body.setTextIsSelectable(true);
        LinearLayout.LayoutParams bLp = matchWrap(); bLp.topMargin = dp(8);
        body.setLayoutParams(bLp);
        logCard.addView(body);
        p.addView(logCard);
        return p;
    }

    // ------------------------------------------------------------------ SETTINGS

    private LinearLayout buildSettings() {
        LinearLayout p = pageRoot();

        LinearLayout shrink = card();
        shrink.addView(text("Shrink to", 16, true, INK));
        addModeRow(shrink, CompressPlanner.Mode.BALANCED, "Balanced", "Cap longest side at 1280px, roughly 40% smaller");
        addModeRow(shrink, CompressPlanner.Mode.SMALLER, "Smaller", "Cap longest side at 854px, roughly 65% smaller");
        addModeRow(shrink, CompressPlanner.Mode.RES_480, "480p", "Explicit 480p cap (854px longest side)");
        addModeRow(shrink, CompressPlanner.Mode.RES_720, "720p", "Explicit 720p cap (1280px longest side)");
        addModeRow(shrink, CompressPlanner.Mode.RES_1080, "1080p", "Explicit 1080p cap (1920px longest side)");
        addModeRow(shrink, CompressPlanner.Mode.PERCENT, "Percentage of original", "Aim for a percentage of the current file size");
        if (prefs.mode() == CompressPlanner.Mode.PERCENT) {
            shrink.addView(seekRow(prefs.percent(), 10, 90, 10, v -> {
                prefs.setPercent(v);
                return "Aim for " + v + "% of original";
            }));
        }
        addModeRow(shrink, CompressPlanner.Mode.TARGET_SIZE, "Target file size", "Aim for at most this many megabytes");
        if (prefs.mode() == CompressPlanner.Mode.TARGET_SIZE) {
            shrink.addView(seekRow(prefs.targetMb(), 2, 100, 2, v -> {
                prefs.setTargetMb(v);
                return "Aim for ≤ " + v + " MB";
            }));
        }
        addModeRow(shrink, CompressPlanner.Mode.LOSSLESS, "Near-lossless", "Original resolution at max quality (constant-quality encode when supported) — largest output");

        // ---- custom named presets ----
        List<CustomPreset> presets = prefs.presets();
        sectionHead(shrink, "Custom presets",
                presets.isEmpty() ? "" : presets.size() + " saved");
        TextView cpNote = text("Make your own size (720p, 854x480…), quality/CRF, bitrate, codec, fps, keyframe and audio combination. Custom presets may be selected as a global mode, per folder or per video.", 12.5f, false, MUTED);
        LinearLayout.LayoutParams cpNp = matchWrap(); cpNp.topMargin = dp(4);
        shrink.addView(cpNote, cpNp);
        for (final CustomPreset cp : presets) addCustomPresetRow(shrink, cp);
        LinearLayout newPreset = primaryButton("＋ New custom preset", R.drawable.ic_settings);
        LinearLayout.LayoutParams npLp = matchWrap(); npLp.topMargin = dp(14);
        newPreset.setLayoutParams(npLp);
        newPreset.setOnClickListener(v -> showPresetEditor(null));
        shrink.addView(newPreset);

        p.addView(shrink);

        LinearLayout which = card();
        which.addView(text("Which videos", 16, true, INK));
        TextView minNote = text("Only videos at least this big are candidates", 13, false, MUTED);
        LinearLayout.LayoutParams mnLp = matchWrap(); mnLp.topMargin = dp(4);
        which.addView(minNote, mnLp);
        which.addView(seekRow(prefs.minSizeMb(), 1, 100, 1, v -> {
            prefs.setMinSizeMb(v);
            return "At least " + v + " MB";
        }));
        p.addView(which);

        LinearLayout after = card();
        after.addView(text("After compressing", 16, true, INK));
        after.addView(switchRow("Replace the original", "Delete the big original, keep only the shrunk file",
                !prefs.keepOriginal(), on -> { prefs.setKeepOriginal(!on); rebuildCurrent(); }));
        after.addView(switchRow("Keep the original too", "Write a “_smooth” copy and leave the original untouched",
                prefs.keepOriginal(), on -> { prefs.setKeepOriginal(on); rebuildCurrent(); }));
        after.addView(switchRow("Scan on launch", "Look for new large videos every time Smooth opens",
                prefs.autoScan(), on -> prefs.setAutoScan(on)));
        after.addView(switchRow("Only while charging", "Background jobs wait until the phone is plugged in",
                prefs.chargingOnly(), on -> prefs.setChargingOnly(on)));
        after.addView(switchRow("Auto-shrink new finds", "When the background watch notices new large videos, compress them instead of only notifying",
                prefs.autoShrinkNew(), on -> prefs.setAutoShrinkNew(on)));
        p.addView(after);

        LinearLayout battery = card();
        battery.addView(text("Battery & heat", 16, true, INK));
        battery.addView(switchRow("Gentle mode", "Lowest encoder complexity, pauses earlier when warm, stops under 15% battery unplugged",
                prefs.gentle(), on -> prefs.setGentle(on)));
        battery.addView(switchRow("Guard battery & heat", "Continuously pause compression (never cancel it) when the battery runs low unplugged, gets hot, or the phone is thermally throttling. Jobs resume by themselves - and every reading lands in the Logs tab",
                prefs.batteryGuard(), on -> { prefs.setBatteryGuard(on); rebuildCurrent(); }));
        if (prefs.batteryGuard()) {
            battery.addView(seekRow(prefs.batteryPausePct(), 5, 50, 5, v -> {
                prefs.setBatteryPausePct(v);
                return "Pause unplugged below " + v + "%";
            }));
        }
        // frame-rate cap dropdown list
        LinearLayout fpsRow = new LinearLayout(this);
        fpsRow.setOrientation(LinearLayout.HORIZONTAL);
        fpsRow.setGravity(Gravity.CENTER_VERTICAL);
        fpsRow.setPadding(0, dp(10), 0, dp(2));
        LinearLayout fpsCol = new LinearLayout(this);
        fpsCol.setOrientation(LinearLayout.VERTICAL);
        fpsCol.addView(text("Frame rate cap", 15, false, INK));
        TextView fpsDesc = text("Cap 60fps screen recordings to save size, heat and battery", 12.5f, false, MUTED);
        LinearLayout.LayoutParams fdLp = matchWrap(); fdLp.topMargin = dp(1);
        fpsCol.addView(fpsDesc, fdLp);
        fpsRow.addView(fpsCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final int[] fpsOptions = {0, 24, 30, 60};
        final String[] fpsLabels = {"Original", "24 fps", "30 fps", "60 fps"};
        int fpsSel = 0;
        for (int i = 0; i < fpsOptions.length; i++) if (fpsOptions[i] == prefs.fpsCap()) fpsSel = i;
        Spinner fpsDrop = drop(fpsLabels, fpsSel, pos -> prefs.setFpsCap(fpsOptions[pos]));
        fpsDrop.setContentDescription("Frame rate cap: " + fpsLabels[fpsSel] + ". Open the list to change it.");
        LinearLayout.LayoutParams fsLp = new LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.WRAP_CONTENT);
        fpsRow.addView(fpsDrop, fsLp);
        battery.addView(fpsRow);
        // output codec dropdown list (replaces the tap-to-cycle chip)
        LinearLayout codecRow = new LinearLayout(this);
        codecRow.setOrientation(LinearLayout.HORIZONTAL);
        codecRow.setGravity(Gravity.CENTER_VERTICAL);
        codecRow.setPadding(0, dp(10), 0, dp(2));
        LinearLayout codecCol = new LinearLayout(this);
        codecCol.setOrientation(LinearLayout.VERTICAL);
        codecCol.addView(text("Output codec", 15, false, INK));
        TextView codecDesc = text("Auto picks HEVC only with a hardware encoder; H.264 plays everywhere", 12.5f, false, MUTED);
        LinearLayout.LayoutParams cdLp = matchWrap(); cdLp.topMargin = dp(1);
        codecCol.addView(codecDesc, cdLp);
        codecRow.addView(codecCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final String[] codecLabels = {"Auto", "H.264", "HEVC"};
        Spinner codecDrop = drop(codecLabels, prefs.outputCodec(), pos -> prefs.setOutputCodec(pos));
        codecDrop.setContentDescription("Output codec: " + codecLabels[prefs.outputCodec()] + ". Open the list to change it.");
        LinearLayout.LayoutParams cdLp2 = new LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.WRAP_CONTENT);
        codecRow.addView(codecDrop, cdLp2);
        battery.addView(codecRow);
        p.addView(battery);

        LinearLayout access = card();
        access.addView(text("Folder access", 16, true, INK));
        TextView note = text("Some Android versions need extra access for preset folders like Download. The picker never does.",
                13, false, MUTED);
        LinearLayout.LayoutParams nLp = matchWrap(); nLp.topMargin = dp(4);
        access.addView(note, nLp);
        LinearLayout pick = primaryButton("Pick a folder", R.drawable.ic_folder);
        LinearLayout.LayoutParams pkLp = matchWrap(); pkLp.topMargin = dp(12);
        pick.setLayoutParams(pkLp);
        pick.setOnClickListener(v -> pickFolderTree());
        access.addView(pick);
        LinearLayout allFiles = pillButton("All-files access settings", R.drawable.ic_settings, false);
        // recolor outline button to accent outline on white card
        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(28));
        gd.setColor(Color.TRANSPARENT);
        gd.setStroke(dp(1.5f), ACCENT);
        allFiles.setBackground(gd);
        for (int i = 0; i < allFiles.getChildCount(); i++) {
            View ch = allFiles.getChildAt(i);
            if (ch instanceof ImageView) ((ImageView) ch).setColorFilter(ACCENT, PorterDuff.Mode.SRC_IN);
            if (ch instanceof TextView) ((TextView) ch).setTextColor(ACCENT);
        }
        LinearLayout.LayoutParams afLp = matchWrap(); afLp.topMargin = dp(10);
        allFiles.setLayoutParams(afLp);
        allFiles.setOnClickListener(v -> openAllFilesSettings());
        access.addView(allFiles);
        p.addView(access);

        LinearLayout about = card();
        about.addView(text("About Smooth", 16, true, INK));
        TextView ab = text("Version 1.5.0 · 100% offline (no INTERNET permission)\nCompression uses Android's built-in MediaCodec — no uploads, no account, nothing leaves the phone.",
                13.5f, false, MUTED);
        LinearLayout.LayoutParams abLp = matchWrap(); abLp.topMargin = dp(4);
        about.addView(ab, abLp);
        LinearLayout clear = pillButton("Clear history…", R.drawable.ic_delete, false);
        GradientDrawable gd2 = new GradientDrawable();
        gd2.setCornerRadius(dp(28));
        gd2.setColor(Color.TRANSPARENT);
        gd2.setStroke(dp(1.5f), RED);
        clear.setBackground(gd2);
        for (int i = 0; i < clear.getChildCount(); i++) {
            View ch = clear.getChildAt(i);
            if (ch instanceof ImageView) ((ImageView) ch).setColorFilter(RED, PorterDuff.Mode.SRC_IN);
            if (ch instanceof TextView) ((TextView) ch).setTextColor(RED);
        }
        LinearLayout.LayoutParams clLp = matchWrap(); clLp.topMargin = dp(12);
        clear.setLayoutParams(clLp);
        clear.setOnClickListener(v -> confirmClearHistory());
        about.addView(clear);
        LinearLayout viewLog = primaryButton("View internal log", R.drawable.ic_log);
        LinearLayout.LayoutParams vlLp = matchWrap(); vlLp.topMargin = dp(10);
        viewLog.setLayoutParams(vlLp);
        viewLog.setOnClickListener(v -> showTab(Tab.LOGS));
        about.addView(viewLog);
        p.addView(about);
        return p;
    }

    private interface IntMapper { String apply(int v); }
    private interface BoolSink { void apply(boolean v); }

    private LinearLayout seekRow(int initial, int min, int max, int step, final IntMapper mapper) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        final TextView label = text(mapper.apply(initial), 13.5f, true, ACCENT_DARK);
        LinearLayout.LayoutParams lLp = matchWrap(); lLp.topMargin = dp(8);
        label.setLayoutParams(lLp);
        col.addView(label);
        SeekBar sb = new SeekBar(this);
        sb.setMax((max - min) / step);
        sb.setProgress((initial - min) / step);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int prog, boolean fromUser) {
                if (!fromUser) return;
                int v = min + prog * step;
                label.setText(mapper.apply(v));
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        LinearLayout.LayoutParams sbLp = matchWrap(); sbLp.topMargin = dp(2);
        sb.setLayoutParams(sbLp);
        col.addView(sb);
        return col;
    }

    private void addModeRow(LinearLayout parent, final CompressPlanner.Mode mode, String title, String desc) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(2));
        boolean sel = prefs.mode() == mode;
        // radio
        FrameLayout radio = new FrameLayout(this);
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        if (sel) { ring.setColor(ACCENT); }
        else { ring.setColor(Color.TRANSPARENT); ring.setStroke(dp(2), MUTED); }
        radio.setBackground(ring);
        if (sel) {
            View inner = new View(this);
            GradientDrawable id = new GradientDrawable();
            id.setShape(GradientDrawable.OVAL); id.setColor(Color.WHITE);
            inner.setBackground(id);
            radio.addView(inner, new FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER));
        }
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(dp(22), dp(22));
        rLp.rightMargin = dp(12);
        row.addView(radio, rLp);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(text(title, 15, sel, INK));
        TextView d = text(desc, 12.5f, false, MUTED);
        LinearLayout.LayoutParams dLp = matchWrap(); dLp.topMargin = dp(1);
        col.addView(d, dLp);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.setClickable(true);
        row.setOnClickListener(v -> {
            prefs.setMode(mode);
            rebuildCurrent();
        });
        parent.addView(row);
    }

    // ---- custom preset rows and editor ---------------------------------------

    private void addCustomPresetRow(LinearLayout parent, final CustomPreset cp) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(2));
        boolean sel = prefs.mode() == CompressPlanner.Mode.CUSTOM && cp.name.equals(prefs.activePresetName());
        FrameLayout radio = new FrameLayout(this);
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        if (sel) ring.setColor(ACCENT);
        else { ring.setColor(Color.TRANSPARENT); ring.setStroke(dp(2), MUTED); }
        radio.setBackground(ring);
        if (sel) {
            View inner = new View(this);
            GradientDrawable id = new GradientDrawable();
            id.setShape(GradientDrawable.OVAL); id.setColor(Color.WHITE);
            inner.setBackground(id);
            radio.addView(inner, new FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER));
        }
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(dp(22), dp(22));
        rLp.rightMargin = dp(12);
        row.addView(radio, rLp);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(text(cp.name, 15, sel, INK));
        TextView d = text(cp.describe(), 12.5f, false, MUTED);
        LinearLayout.LayoutParams dLp = matchWrap(); dLp.topMargin = dp(1);
        col.addView(d, dLp);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        FrameLayout edit = new FrameLayout(this);
        GradientDrawable eg = new GradientDrawable();
        eg.setCornerRadius(dp(12)); eg.setColor(CHIP_BG);
        edit.setBackground(eg);
        TextView en = text("Edit", 12, true, ACCENT_DARK);
        edit.addView(en, new FrameLayout.LayoutParams(dp(34), dp(22), Gravity.CENTER));
        edit.setClickable(true);
        edit.setContentDescription("Edit preset " + cp.name);
        edit.setOnClickListener(v -> showPresetEditor(cp));
        row.addView(edit, new LinearLayout.LayoutParams(dp(34), dp(22)));
        row.setClickable(true);
        row.setOnClickListener(v -> {
            prefs.setMode(CompressPlanner.Mode.CUSTOM);
            prefs.setActivePresetName(cp.name);
            toast("Shrink mode: " + cp.name);
            rebuildCurrent();
        });
        parent.addView(row);
    }

    private int indexOfVal(int[] arr, int v) {
        for (int i = 0; i < arr.length; i++) if (arr[i] == v) return i;
        return 0;
    }

    /** Dialog to create or edit a named custom preset (all dropdowns, saved in one go). */
    private void showPresetEditor(final CustomPreset existing) {
        final boolean editing = existing != null;
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setPadding(dp(24), dp(20), dp(24), dp(4));
        v.addView(text(editing ? "Edit \"" + existing.name + "\"" : "New custom preset", 16, true, INK));
        TextView note = text("Name the combination, then set size, quality/CRF, bitrate, codec, fps, keyframes and audio. "
                + "Custom size: type 720p (height 720, width auto), 854w, 480h, 1280 (longest side) or an exact 854x480. "
                + "Blank custom fields fall back to the dropdown above them.", 12.5f, false, MUTED);
        LinearLayout.LayoutParams nLpv = matchWrap(); nLpv.topMargin = dp(4);
        v.addView(note, nLpv);

        final EditText name = new EditText(this);
        name.setHint("Preset name");
        name.setSingleLine(true);
        if (editing) name.setText(existing.name);
        LinearLayout.LayoutParams nameLp = matchWrap(); nameLp.topMargin = dp(14);
        name.setLayoutParams(nameLp);
        v.addView(name);

        final int[] caps = {0, 854, 1280, 1920, 3840};
        final String[] capLabels = {"Original", "480p (854px)", "720p (1280px)", "1080p (1920px)", "4K (3840px)"};
        final int[] bitrates = {0, 250, 500, 750, 1000, 1500, 2000, 3000, 5000, 8000, 12000};
        final String[] bitrateLabels = {"Auto (from source)", "250 kbps", "500 kbps", "750 kbps", "1 Mbps",
                "1.5 Mbps", "2 Mbps", "3 Mbps", "5 Mbps", "8 Mbps", "12 Mbps"};
        final int[] fpsOpts = {0, 24, 30, 48, 60, 120};
        final String[] fpsLabels = {"Original", "24 fps", "30 fps", "48 fps", "60 fps", "120 fps"};
        final String[] codecLabels = {"Auto", "H.264", "HEVC"};
        final String[] qualityLabels = {"Auto (bitrate)", "CBR (fixed bitrate)", "VBR (variable bitrate)", "CQ / CRF (quality)"};
        final int[] gopOpts = {0, 1, 2, 5, 10};
        final String[] gopLabels = {"Auto (every 2s)", "Every 1s", "Every 2s", "Every 5s", "Every 10s"};
        final int[] audioOpts = {0, 64, 96, 128, 192, 256};
        final String[] audioLabels = {"Auto (copy AAC / 128k)", "64 kbps", "96 kbps", "128 kbps", "192 kbps", "256 kbps"};

        Spinner capDrop = fieldDropdown(v, "Resolution cap", capLabels,
                editing ? indexOfVal(caps, existing.capLong) : 0);
        String sizePrefill = "";
        if (editing) {
            if (existing.dimKind != CustomPreset.DIM_LONGEST) {
                sizePrefill = existing.dimensionText();
            } else if (existing.capLong > 0 && indexOfVal(caps, existing.capLong) == 0 && caps[0] != existing.capLong) {
                sizePrefill = String.valueOf(existing.capLong);
            }
        }
        final EditText sizeText = fieldText(v, "Custom size (optional)", "720p, 854w, 1280 or 854x480",
                InputType.TYPE_CLASS_TEXT, sizePrefill);
        Spinner qualitySp = fieldDropdown(v, "Quality mode", qualityLabels,
                editing ? Math.max(0, Math.min(3, existing.qualityMode)) : 0);
        final EditText crfText = fieldText(v, "CRF for CQ mode (optional)", "0-51, lower = better (blank = auto)",
                InputType.TYPE_CLASS_NUMBER,
                editing && existing.crf >= 0 ? String.valueOf(existing.crf) : "");
        Spinner brDrop = fieldDropdown(v, "Video bitrate", bitrateLabels,
                editing ? indexOfVal(bitrates, existing.bitrateKbps) : 0);
        String brPrefill = "";
        if (editing && existing.bitrateKbps > 0 && !containsVal(bitrates, existing.bitrateKbps)) {
            brPrefill = String.valueOf(existing.bitrateKbps);
        }
        final EditText brText = fieldText(v, "Or exact bitrate kbps (optional)", "e.g. 1800",
                InputType.TYPE_CLASS_NUMBER, brPrefill);
        Spinner codecSp = fieldDropdown(v, "Codec", codecLabels,
                editing ? existing.codec : 0);
        Spinner fpsSp = fieldDropdown(v, "Frame rate", fpsLabels,
                editing ? indexOfVal(fpsOpts, existing.fps) : 0);
        String fpsPrefill = "";
        if (editing && existing.fps > 0 && !containsVal(fpsOpts, existing.fps)) {
            fpsPrefill = String.valueOf(existing.fps);
        }
        final EditText fpsText = fieldText(v, "Or exact fps (optional)", "e.g. 25",
                InputType.TYPE_CLASS_NUMBER, fpsPrefill);
        Spinner gopSp = fieldDropdown(v, "Keyframe interval", gopLabels,
                editing ? indexOfVal(gopOpts, existing.gopSeconds) : 0);
        Spinner audioSp = fieldDropdown(v, "Audio bitrate", audioLabels,
                editing ? indexOfVal(audioOpts, existing.audioBitrateKbps) : 0);

        ScrollView sv = new ScrollView(this);
        sv.addView(v);
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setView(sv)
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel", null)
                .create();
        if (editing) {
            dlg.setButton(AlertDialog.BUTTON_NEUTRAL, "Delete", (d, w) -> {
                prefs.deletePreset(existing.name);
                toast("Preset deleted");
                rebuildCurrent();
            });
        }
        dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(btn -> {
            String n = name.getText() == null ? "" : name.getText().toString().trim();
            if (n.isEmpty()) {
                toast("Give the preset a name first");
                return;
            }
            final int[] dimSpec;
            try {
                dimSpec = CustomPreset.parseDimension(sizeText.getText() == null ? "" : sizeText.getText().toString());
            } catch (IllegalArgumentException ex) {
                toast("Custom size: " + ex.getMessage());
                return;
            }
            final Integer exactBitrate;
            final Integer exactFps;
            final Integer exactCrf;
            try {
                exactBitrate = parseOptionalInt(brText);
                if (exactBitrate != null && (exactBitrate < 50 || exactBitrate > 50000)) {
                    toast("Bitrate must be 50-50000 kbps");
                    return;
                }
                exactFps = parseOptionalInt(fpsText);
                if (exactFps != null && (exactFps < 1 || exactFps > 240)) {
                    toast("FPS must be 1-240");
                    return;
                }
                exactCrf = parseOptionalInt(crfText);
                if (exactCrf != null && (exactCrf < 0 || exactCrf > 51)) {
                    toast("CRF must be 0-51 (lower = better quality)");
                    return;
                }
            } catch (NumberFormatException nfe) {
                toast("Numbers only in the custom fields");
                return;
            }
            int capVal = caps[capDrop.getSelectedItemPosition()];
            int brVal = exactBitrate != null ? exactBitrate : bitrates[brDrop.getSelectedItemPosition()];
            int fpsVal = exactFps != null ? exactFps : fpsOpts[fpsSp.getSelectedItemPosition()];
            CustomPreset cp = new CustomPreset(n,
                    capVal,
                    brVal,
                    codecSp.getSelectedItemPosition(),
                    fpsVal);
            cp.qualityMode = qualitySp.getSelectedItemPosition();
            cp.crf = exactCrf != null ? exactCrf : CustomPreset.CRF_AUTO;
            cp.gopSeconds = gopOpts[gopSp.getSelectedItemPosition()];
            cp.audioBitrateKbps = audioOpts[audioSp.getSelectedItemPosition()];
            if (dimSpec != null) {
                cp.applyDimension(dimSpec);
            } else {
                cp.dimKind = CustomPreset.DIM_LONGEST;
                cp.dimValue = cp.capLong;
            }
            prefs.upsertPreset(cp);
            if (editing && existing.name.equals(prefs.activePresetName())) prefs.setActivePresetName(n);
            toast(editing ? "Preset updated" : "Preset saved");
            dlg.dismiss();
            rebuildCurrent();
        }));
        dlg.show();
    }

    private boolean containsVal(int[] arr, int v) {
        for (int a : arr) if (a == v) return true;
        return false;
    }

    /** Blank field -> null; otherwise the parsed integer (throws NumberFormatException). */
    private Integer parseOptionalInt(EditText et) {
        String s = et.getText() == null ? "" : et.getText().toString().trim();
        if (s.isEmpty()) return null;
        return Integer.valueOf(Integer.parseInt(s));
    }

    private EditText fieldText(LinearLayout container, String label, String hint, int inputType, String prefill) {
        TextView t = text(label, 13, true, ACCENT_DARK);
        LinearLayout.LayoutParams tl = matchWrap(); tl.topMargin = dp(12);
        container.addView(t, tl);
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setSingleLine(true);
        et.setInputType(inputType);
        if (prefill != null && !prefill.isEmpty()) et.setText(prefill);
        LinearLayout.LayoutParams el = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        et.setLayoutParams(el);
        container.addView(et);
        return et;
    }

    private Spinner fieldDropdown(LinearLayout container, String label, String[] items, int sel) {
        TextView t = text(label, 13, true, ACCENT_DARK);
        LinearLayout.LayoutParams tl = matchWrap(); tl.topMargin = dp(12);
        container.addView(t, tl);
        Spinner sp = drop(items, sel, i -> {});
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.setLayoutParams(sl);
        container.addView(sp);
        return sp;
    }

    private LinearLayout switchRow(String title, String desc, boolean initial, final BoolSink sink) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(2));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(text(title, 15, false, INK));
        TextView d = text(desc, 12.5f, false, MUTED);
        LinearLayout.LayoutParams dLp = matchWrap(); dLp.topMargin = dp(1);
        col.addView(d, dLp);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        sw.setChecked(initial);
        sw.setOnCheckedChangeListener((btn, on) -> sink.apply(on));
        row.addView(sw);
        return row;
    }

    private void openAllFilesSettings() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try { startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)); }
            catch (Exception e2) { toast("Couldn't open settings on this device."); }
        }
    }

    private void confirmClearHistory() {
        new AlertDialog.Builder(this)
                .setTitle("Clear all history?")
                .setMessage("The ledger of compressed, failed, skipped and deleted videos will be forgotten. Files on disk are not touched — but Smooth will offer those videos again.")
                .setPositiveButton("Clear history", (d, w) -> {
                    ledger.clear();
                    toast("History cleared");
                    rebuildCurrent();
                    scanAsync(false);
                })
                .setNegativeButton("Keep", null)
                .show();
    }

    // ------------------------------------------------------------------ dialogs

    private void showCandidateDetail(final ScanEngine.Candidate c) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(4), dp(20), dp(4));
        CompressPlanner.Plan plan = c.probe != null ? prefs.planForCandidate(c) : null;
        body.addView(detailRow("File", c.name));
        body.addView(detailRow("Folder", c.folderLabel));
        body.addView(detailRow("Size", CompressPlanner.Fmt.size(c.size)));
        if (c.probe != null) {
            if (c.probe.durationMs > 0) body.addView(detailRow("Duration", CompressPlanner.Fmt.duration(c.probe.durationMs)));
            if (c.probe.displayWidth() > 0) body.addView(detailRow("Dimensions", c.probe.displayWidth() + "×" + c.probe.displayHeight()
                    + (c.probe.rotation != 0 ? " (rotated " + c.probe.rotation + "°)" : "")));
            if (c.probe.bitrateBps > 0) body.addView(detailRow("Bitrate", CompressPlanner.Fmt.bitrate(c.probe.bitrateBps) + " est."));
            if (c.probe.videoCodec != null) body.addView(detailRow("Video", c.probe.videoCodec));
            if (plan != null) {
                body.addView(detailRow("Plan", plan.summary));
                if (plan.estOutBytes > 0) {
                    long pct = c.size > 0 ? Math.round(plan.estOutBytes * 100.0 / c.size) : 100;
                    body.addView(detailRow("Estimated result", "~" + CompressPlanner.Fmt.size(plan.estOutBytes)
                            + (pct < 98 ? " (−" + (100 - pct) + "%)" : " (already small)")));
                }
            }
        } else {
            body.addView(detailRow("Plan", "Probed at compression time (picked folder)"));
        }
        body.addView(detailRow("After", prefs.keepOriginal() ? "Original kept; writes a _smooth copy" : "Original replaced in place"));

        // per-video shrink mode (applies to this file only; Global = folder/global)
        final AlertDialog[] dlgRef = new AlertDialog[1];
        final String cam = prefs.candidateMode(c.path, c.size);
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams modeLp = matchWrap(); modeLp.topMargin = dp(10);
        modeRow.setLayoutParams(modeLp);
        TextView modeLab = text("Shrink mode", 13, true, MUTED);
        LinearLayout.LayoutParams ml2 = new LinearLayout.LayoutParams(dp(120), ViewGroup.LayoutParams.WRAP_CONTENT);
        modeRow.addView(modeLab, ml2);
        final int camIdx = (cam == null || cam.isEmpty()) ? 0 : modeDropdownIndex(cam);
        final Spinner camDrop = drop(modeDropdownItems(), camIdx, pos -> {
            prefs.setCandidateMode(c.path, c.size, modeDropdownValue(pos));
            dlgRef[0].dismiss();
            showCandidateDetail(c);
        });
        LinearLayout.LayoutParams cs2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        camDrop.setLayoutParams(cs2);
        modeRow.addView(camDrop);
        body.addView(modeRow);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Shrink this video?")
                .setView(body)
                .setPositiveButton("Compress now", (d, w) -> confirmCompressOne(c))
                .setNeutralButton("Cancel shrink", (d, w) -> skipCandidate(c))
                .setNegativeButton("Close", null);
        dlgRef[0] = b.create();
        dlgRef[0].show();
    }

    private View detailRow(String label, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rp = matchWrap();
        rp.topMargin = dp(5);
        row.setLayoutParams(rp);
        TextView k = text(label, 13, true, MUTED);
        row.addView(k, new LinearLayout.LayoutParams(dp(120), ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView v = text(value, 13.5f, false, INK);
        v.setTextIsSelectable(true);
        row.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    private void showHistoryDetail(final Ledger.Entry e) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(4), dp(20), dp(4));
        body.addView(detailText("Name", e.name));
        body.addView(detailText("Status", e.status.name()));
        body.addView(detailText("When", fmtDateFull(e.createdAt)));
        body.addView(detailText("Original size", CompressPlanner.Fmt.size(e.origSize)));
        if (e.newSize > 0) body.addView(detailText("Compressed size", CompressPlanner.Fmt.size(e.newSize)));
        if (e.status == Ledger.Status.COMPRESSED) body.addView(detailText("Saved", CompressPlanner.Fmt.size(e.savedBytes())));
        if (!e.plan.isEmpty()) body.addView(detailText("Plan", e.plan));
        if (e.durationMs > 0) body.addView(detailText("Duration", CompressPlanner.Fmt.duration(e.durationMs)));
        body.addView(detailText("Original path", e.origPath));
        if (!e.newPath.isEmpty()) body.addView(detailText("Result path", e.newPath));
        if (!e.error.isEmpty()) body.addView(detailText("Error", e.error));

        if (e.status == Ledger.Status.COMPRESSED && !e.newPath.isEmpty()) {
            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams aLp = matchWrap(); aLp.topMargin = dp(14);
            actions.setLayoutParams(aLp);
            TextView openBtn = text("Open file", 14.5f, true, ACCENT);
            openBtn.setPadding(dp(10), dp(10), dp(16), dp(10));
            openBtn.setClickable(true);
            openBtn.setOnClickListener(v -> openEntryFile(e, false));
            actions.addView(openBtn);
            TextView shareBtn = text("Share file", 14.5f, true, ACCENT);
            shareBtn.setPadding(dp(10), dp(10), dp(10), dp(10));
            shareBtn.setClickable(true);
            shareBtn.setOnClickListener(v -> openEntryFile(e, true));
            actions.addView(shareBtn);
            body.addView(actions);
        }

        // Re-shrink: forget the entry and offer the (still-existing) file again
        // with the current preset - no more one-by-one forgetting to test presets.
        final AlertDialog[] dlgRef2 = new AlertDialog[1];
        boolean canReshrink = (e.status == Ledger.Status.COMPRESSED || e.status == Ledger.Status.FAILED
                || e.status == Ledger.Status.SKIPPED) && recompressTargetExists(e);
        if (canReshrink) {
            LinearLayout ra = new LinearLayout(this);
            ra.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams raLp = matchWrap(); raLp.topMargin = dp(4);
            ra.setLayoutParams(raLp);
            TextView reshrink = text("Re-shrink with current preset…", 14.5f, true, AMBER);
            reshrink.setPadding(dp(10), dp(10), dp(10), dp(10));
            reshrink.setClickable(true);
            reshrink.setOnClickListener(v -> {
                dlgRef2[0].dismiss();
                reshrinkEntry(e);
            });
            ra.addView(reshrink);
            body.addView(ra);
        }

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("History entry")
                .setView(body);
        if (e.status == Ledger.Status.COMPRESSED && !e.newPath.isEmpty()) {
            b.setNeutralButton("Delete file", (d, w) -> deleteHistoryFile(e));
        }
        b.setPositiveButton("Forget entry", (d, w) -> {
            ledger.remove(e);
            toast("Forgotten");
            rebuildCurrent();
        });
        b.setNegativeButton("Close", null);
        dlgRef2[0] = b.create();
        dlgRef2[0].show();
    }

    /** True when one of this entry's files (result, else original) is still on disk. */
    private boolean recompressTargetExists(Ledger.Entry e) {
        String[] paths = {e.newPath, e.origPath};
        for (String p : paths) {
            if (p == null || p.isEmpty() || SafFolders.isSafPath(p)) continue;
            try { if (new File(p).isFile()) return true; } catch (Exception ignored) {}
        }
        return false;
    }

    /** Forget one history entry and re-scan so the file is offered again. */
    private void reshrinkEntry(Ledger.Entry e) {
        ledger.remove(e);
        String gone = recompressTargetExists(e) ? "" : " (file not on disk)";
        toast("Forgotten" + gone + " — rescanning to re-offer " + e.name);
        rebuildCurrent();
        scanAsync(false);
    }

    /** Forget every compressed/failed/skipped entry at once (keeps deleted tombstones). */
    private void confirmForgetAll() {
        new AlertDialog.Builder(this)
                .setTitle("Forget & re-offer everything?")
                .setMessage("Every compressed, failed and skipped entry is removed from History. Files still on disk are offered again on the next scan — handy when testing different presets. Deleted-video tombstones are kept.")
                .setPositiveButton("Forget all", (d, w) -> {
                    int n = ledger.forgetShrinkResults();
                    toast(n + " entry" + (n == 1 ? "" : "s") + " forgotten — rescanning");
                    rebuildCurrent();
                    scanAsync(false);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private View detailText(String label, String value) {
        return detailRow(label, value);
    }

    // ------------------------------------------------------------------ actions

    private static String mimeForName(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".3gp")) return "video/3gpp";
        return "video/mp4";
    }

    /** Open (view) or share a compressed result. Copies outside-root files into cache/shared first. */
    private void openEntryFile(final Ledger.Entry e, final boolean share) {
        new Thread(() -> {
            Uri uri = null;
            String mime = mimeForName(e.name);
            try {
                File file = null;
                if (SafFolders.isSafPath(e.newPath)) {
                    File dir = new File(getCacheDir(), "shared");
                    dir.mkdirs();
                    file = new File(dir, e.name);
                    if (SafFolders.copyToFile(this, e.newPath, file) <= 0) file = null;
                } else {
                    file = new File(e.newPath);
                    if (!file.isFile()) file = null;
                }
                if (file != null) {
                    uri = SmoothProvider.uriForFile(this, file);
                    if (uri == null) {
                        File dir = new File(getCacheDir(), "shared");
                        dir.mkdirs();
                        File copy = new File(dir, file.getName());
                        try (InputStream in = new java.io.FileInputStream(file);
                             FileOutputStream out = new FileOutputStream(copy)) {
                            byte[] buf = new byte[1 << 16];
                            int n;
                            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        }
                        uri = SmoothProvider.uriForFile(this, copy);
                    }
                }
            } catch (Exception ignored) {}
            final Uri useUri = uri;
            final String useMime = mime;
            runOnUiThread(() -> {
                if (useUri == null) {
                    toast("Couldn't open that file (gone or no permission).");
                    return;
                }
                try {
                    Intent i;
                    if (share) {
                        i = new Intent(Intent.ACTION_SEND);
                        i.putExtra(Intent.EXTRA_STREAM, useUri);
                        i.setType(useMime);
                        i.setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(i, "Share video"));
                    } else {
                        i = new Intent(Intent.ACTION_VIEW);
                        i.setDataAndType(useUri, useMime);
                        i.setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(i);
                    }
                } catch (Exception ex) {
                    toast("No app can open this file type.");
                }
            });
        }).start();
    }

    private void deleteHistoryFile(final Ledger.Entry e) {
        new Thread(() -> {
            boolean ok = false;
            String path = e.newPath;
            if (SafFolders.isSafPath(path)) {
                ok = SafFolders.deleteDocument(this, path);
            } else {
                try { ok = new File(path).delete(); } catch (Exception ex) { ok = false; }
            }
            final boolean deleted = ok;
            runOnUiThread(() -> {
                if (deleted) {
                    // Remember what was deleted: replace entry with a tombstone.
                    Ledger.Entry tomb = new Ledger.Entry();
                    tomb.status = Ledger.Status.DELETED;
                    tomb.createdAt = e.createdAt;
                    tomb.origSize = e.origSize;
                    tomb.newSize = e.newSize;
                    tomb.durationMs = e.durationMs;
                    tomb.origPath = e.origPath;
                    tomb.newPath = e.newPath;
                    tomb.name = e.name;
                    tomb.plan = e.plan;
                    tomb.error = "file deleted " + fmtDateFull(System.currentTimeMillis());
                    ledger.remove(e);
                    ledger.add(tomb);
                    toast("Deleted — remembered in History");
                } else {
                    toast("Couldn't delete that file (already gone or no permission).");
                }
                rebuildCurrent();
            });
        }).start();
    }

    private void addSkippedEntry(final ScanEngine.Candidate c) {
        Ledger.Entry e = new Ledger.Entry();
        e.status = Ledger.Status.SKIPPED;
        e.createdAt = System.currentTimeMillis();
        e.origSize = c.size;
        e.newSize = 0;
        e.durationMs = c.probe != null ? c.probe.durationMs : 0;
        e.origPath = c.path;
        e.newPath = "";
        e.name = c.name;
        ledger.add(e);
    }

    private void skipCandidate(final ScanEngine.Candidate c) {
        if (CompressService.running) {
            toast("Cancel the running batch first (Cancel batch above)");
            return;
        }
        addSkippedEntry(c);
        candidates.remove(c);
        selectedKeys.remove(candKey(c));
        toast("Shrink cancelled for " + c.name + " — won't be offered again unless the file changes");
        rebuildCurrent();
        rebuildTabBar();
    }

    /** Batch-cancel the selected waiting videos (confirm first). */
    private void confirmCancelSelected() {
        if (CompressService.running) {
            toast("Cancel the running batch first (Cancel batch above)");
            return;
        }
        if (selectedKeys.isEmpty()) return;
        int n = selectedKeys.size();
        new AlertDialog.Builder(this)
                .setTitle("Cancel shrink for " + n + " video" + (n == 1 ? "" : "s") + "?")
                .setMessage("They will be removed from the waiting list and marked skipped, so Smooth won't offer them again unless the files change. "
                        + "You can bring any of them back anytime from History (“Re-shrink with current preset…”). Files on disk are not touched.")
                .setPositiveButton("Cancel shrink", (d, w) -> skipSelected())
                .setNegativeButton("Keep waiting", null)
                .show();
    }

    /** Cancel shrink for EVERY waiting video at once (confirm first). */
    private void confirmCancelAllWaiting() {
        if (CompressService.running) {
            toast("Cancel the running batch first (Cancel batch above)");
            return;
        }
        if (candidates.isEmpty()) return;
        new AlertDialog.Builder(this)
                .setTitle("Cancel shrink for all " + candidates.size() + " waiting videos?")
                .setMessage("The waiting list will be emptied and every video marked skipped, so Smooth won't offer them again unless the files change. "
                        + "Any of them can be brought back from History (“Re-shrink with current preset…”). Files on disk are not touched.")
                .setPositiveButton("Cancel all shrink", (d, w) -> {
                    int n = candidates.size();
                    for (ScanEngine.Candidate c : candidates) addSkippedEntry(c);
                    candidates.clear();
                    clearSelection();
                    AppLog.i("Smooth", "batch cancel: removed all " + n + " waiting videos");
                    toast("Shrink cancelled for all " + n + " videos — waiting list is empty");
                    rebuildCurrent();
                    rebuildTabBar();
                })
                .setNegativeButton("Keep waiting", null)
                .show();
    }

    private void compressSelected() {
        if (CompressService.running) {
            toast("A batch is already running — cancel it first (Cancel batch above)");
            return;
        }
        List<ScanEngine.Candidate> list = new ArrayList<>();
        for (ScanEngine.Candidate c : candidates) if (selectedKeys.contains(candKey(c))) list.add(c);
        clearSelection();
        if (!list.isEmpty()) startCompress(list);
        rebuildCurrent();
    }

    private void skipSelected() {
        List<ScanEngine.Candidate> list = new ArrayList<>();
        for (ScanEngine.Candidate c : candidates) if (selectedKeys.contains(candKey(c))) list.add(c);
        for (ScanEngine.Candidate c : list) addSkippedEntry(c);
        candidates.removeAll(list);
        clearSelection();
        AppLog.i("Smooth", "batch cancel: removed " + list.size() + " selected waiting videos");
        toast("Shrink cancelled for " + list.size() + " video" + (list.size() == 1 ? "" : "s"));
        rebuildCurrent();
        rebuildTabBar();
    }

    private void confirmCompressOne(final ScanEngine.Candidate c) {
        List<ScanEngine.Candidate> one = new ArrayList<>();
        one.add(c);
        startCompress(one);
    }

    private void confirmCompressAll() {
        confirmCompressList(new ArrayList<>(candidates), "Shrink");
    }

    private void confirmCompressList(final List<ScanEngine.Candidate> list, final String title) {
        if (list == null || list.isEmpty()) return;
        long total = ScanEngine.totalSize(list);
        new AlertDialog.Builder(this)
                .setTitle(title + " " + list.size() + " video" + (list.size() == 1 ? "" : "s") + "?")
                .setMessage("Together they're " + CompressPlanner.Fmt.size(total) + ". "
                        + (prefs.keepOriginal() ? "Originals are kept; _smooth copies are written." : "Originals will be replaced in place."))
                .setPositiveButton("Shrink", (d, w) -> startCompress(new ArrayList<>(list)))
                .setNegativeButton("Not yet", null)
                .show();
    }

    private void startCompress(final List<ScanEngine.Candidate> queue) {
        if (queue == null || queue.isEmpty()) return;
        if (CompressService.running) {
            // The service ignores a second start while running, which would
            // silently drop this queue. Say so instead.
            toast("A batch is already running — cancel it first (Cancel batch above)");
            return;
        }
        // probe SAF candidates up front would need copies; the service probes its temp copy.
        afterNotif = () -> {
            CompressService.pendingQueue = new ArrayList<>(queue);
            try {
                Intent i = new Intent(this, CompressService.class);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
                else startService(i);
                wasRunning = true;
                toast(queue.size() == 1 ? "Compressing in the background…" : "Compressing " + queue.size() + " videos in the background…");
            } catch (Exception e) {
                toast("Couldn't start background compression: " + e.getMessage());
            }
        };
        if (Build.VERSION.SDK_INT >= 33 && !prefs.notifAsked()
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            prefs.setNotifAsked(true);
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        } else {
            Runnable r = afterNotif; afterNotif = null; r.run();
        }
    }

    // ------------------------------------------------------------------ scan

    private void scanAsync(final boolean announce) {
        if (scanning) return;
        scanning = true;
        if (tab == Tab.HOME) rebuildCurrent(); // show Scanning… state
        new Thread(() -> {
            ledger.load();
            List<ScanEngine.Candidate> all = new ArrayList<>();
            folderCounts.clear();
            folderBytes.clear();
            for (FolderEntry f : prefs.folders()) {
                List<ScanEngine.Candidate> found;
                if (f.isSaf()) {
                    found = SafFolders.listTree(this, f, prefs.minSizeBytes(), 500);
                } else {
                    File root = new File(f.path);
                    found = root.exists()
                            ? ScanEngine.scanFileFolder(root, f.label, f.key(), prefs.minSizeBytes(), 4, 500)
                            : new ArrayList<>();
                }
                long bytes = 0;
                for (ScanEngine.Candidate c : found) bytes += c.size;
                folderCounts.put(f.key(), found.size());
                folderBytes.put(f.key(), bytes);
                all.addAll(found);
            }
            List<ScanEngine.Candidate> keep = new ArrayList<>();
            for (ScanEngine.Candidate c : all) {
                if (ledger.knows(c.path, c.size)) continue;
                if (ledger.isOurOutput(c.path, c.size)) continue;
                keep.add(c);
            }
            // probe filesystem candidates (SAF probes happen at compress time)
            for (ScanEngine.Candidate c : keep) {
                if (!SafFolders.isSafPath(c.path)) ScanEngine.probeCandidate(c);
            }
            final List<ScanEngine.Candidate> dedupedKeep = ScanEngine.dedupeCandidates(keep);
            sortCandidatesList(dedupedKeep);
            candidates.clear();
            candidates.addAll(dedupedKeep);
            prefs.setLastScanAt(System.currentTimeMillis());
            scanning = false;
            runOnUiThread(() -> {
                Set<String> alive = new HashSet<>();
                for (ScanEngine.Candidate c : candidates) alive.add(candKey(c));
                selectedKeys.retainAll(alive);
                if (selectedKeys.isEmpty()) selectMode = false;
                rebuildCurrent();
                rebuildTabBar();
                if (announce) toast(dedupedKeep.isEmpty() ? "Scan done — nothing large waiting" : "Scan done — " + dedupedKeep.size() + " waiting");
            });
        }).start();
    }

    // ------------------------------------------------------------------ share import

    private void handleShareIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_SEND.equals(action) && !Intent.ACTION_SEND_MULTIPLE.equals(action)) return;
        final List<Uri> uris = new ArrayList<>();
        try {
            if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
                ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (list != null) uris.addAll(list);
            } else {
                Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                if (u != null) uris.add(u);
            }
        } catch (Exception ignored) {}
        if (uris.isEmpty()) return;
        intent.setAction(null);
        new Thread(() -> {
            int ok = 0;
            for (Uri u : uris) {
                try {
                    String name = queryName(u);
                    if (name == null || name.isEmpty()) name = "shared_" + System.currentTimeMillis() + extOf(u);
                    File dest = new File(watchDir(), name);
                    int n = 1;
                    while (dest.exists()) dest = new File(watchDir(), "shared_" + n++ + "_" + name);
                    try (InputStream in = getContentResolver().openInputStream(u);
                         java.io.OutputStream out = new java.io.FileOutputStream(dest)) {
                        if (in == null) continue;
                        byte[] buf = new byte[1 << 16];
                        int r;
                        while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                    }
                    if (dest.length() > 0) ok++;
                } catch (Exception ignored) {}
            }
            final int imported = ok;
            runOnUiThread(() -> {
                toast(imported == 1 ? "Imported into Smooth watch folder" : "Imported " + imported + " videos");
                showTab(Tab.HOME);
                scanAsync(false);
            });
        }).start();
    }

    private String extOf(Uri u) {
        String t = getContentResolver().getType(u);
        if ("video/quicktime".equals(t)) return ".mov";
        if ("video/x-matroska".equals(t)) return ".mkv";
        if ("video/webm".equals(t)) return ".webm";
        if ("video/3gpp".equals(t)) return ".3gp";
        return ".mp4";
    }

    private String queryName(Uri u) {
        try {
            Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null) {
                if (c.moveToFirst()) {
                    int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    String n = i >= 0 ? c.getString(i) : null;
                    c.close();
                    return n;
                }
                c.close();
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ------------------------------------------------------------------ results

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(code, perms, grants);
        if (code == REQ_NOTIF) {
            Runnable r = afterNotif; afterNotif = null;
            if (r != null) r.run();
        } else if (code == REQ_MEDIA) {
            Runnable r = afterMedia; afterMedia = null;
            if (r != null) r.run();
        }
    }

    @Override protected void onActivityResult(int code, int resultCode, Intent data) {
        super.onActivityResult(code, resultCode, data);
        if (code == REQ_TREE && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            Uri tree = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {}
            String label = cleanTreeLabel(tree.toString());
            FolderEntry f = new FolderEntry(FolderEntry.TYPE_SAF, tree.toString(), label);
            prefs.addFolder(f);
            toast(label + " added — Smooth is watching it");
            rebuildCurrent();
            scanAsync(false);
        }
    }

    private String cleanTreeLabel(String treeUri) {
        try {
            String id = android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(treeUri));
            // e.g. "primary:Download" or "primary:DCIM/Camera"
            int colon = id.indexOf(':');
            String tail = colon >= 0 ? id.substring(colon + 1) : id;
            if (tail.isEmpty()) tail = "Picked folder";
            return tail;
        } catch (Exception e) {
            return "Picked folder";
        }
    }
}
