package org.q5q.profiles;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.GameManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.LinearGradient;
import android.graphics.Shader;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.SystemProperties;
import android.provider.DeviceConfig;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * M438 - pagina Giochi riscritta come libreria del Game Space (stile RedMagic / ROG Armoury Crate), sempre scura,
 * neon ciano/magenta. Per ogni gioco: ultima partita (FPS medi, stabilita', durata) e tempo totale, pulsante GIOCA,
 * e le regolazioni di prima con le stesse chiavi: modalita' Android, risoluzione, limite fps, schermo intero,
 * orizzontale forzato, profilo Q5Q in gioco, tocco da gioco, sblocco FPS/grafica.
 */
public class GamesActivity extends Activity {
    private static final String TAG = "Q5QGames";
    private static final String[] MODES = {"Standard", "Prestazioni", "Risparmio"};
    private static final int[] MODE_VAL = {GameManager.GAME_MODE_STANDARD, GameManager.GAME_MODE_PERFORMANCE, GameManager.GAME_MODE_BATTERY};
    private static final String[] SCALES = {"Risoluzione piena", "90%", "80%", "70%", "50%"};
    private static final float[] SCALE_VAL = {1f, 0.9f, 0.8f, 0.7f, 0.5f};
    private static final String[] FPS = {"FPS automatici", "120 fps", "90 fps", "60 fps", "30 fps"};
    private static final int[] FPS_VAL = {0, 120, 90, 60, 30};
    private static final String[] SCREEN = {"Schermo: predefinito", "Schermo intero (no bande nere)"};
    private static final String[] ORIENT = {"Orientamento: deciso dal gioco", "Forza orizzontale (landscape)"};
    private static final String[] QPROF = {"Profilo Q5Q in gioco: Extreme (massimo)", "Profilo Q5Q in gioco: Bilanciato",
            "Profilo Q5Q in gioco: Prestazioni sostenute (meno calore)",
            "Profilo Q5Q in gioco: Adattiva (consigliata: potenza a richiesta, fluidita' costante)"};
    private static final String[] UNLOCK_ALL = {"Sblocco FPS e grafica in tutti i giochi: spento",
            "Sblocco in tutti i giochi: come Galaxy S24 Ultra", "Sblocco in tutti i giochi: come ROG Phone 8 Pro"};
    private static final String[] REFLEX = { "Reflex: bilanciato (consigliato)", "Reflex: latenza minima", "Reflex: massima fluidità", "Reflex: spento per questo gioco" };
    private static final String[] UNLOCK = {"Sblocco FPS e grafica: come impostazione generale", "Sblocco: spento (Fold5 reale)",
            "Sblocco: come Galaxy S24 Ultra", "Sblocco: come ROG Phone 8 Pro"};
    private static final String[] TOUCH = {"Tocco: come impostazione generale", "Tocco da gioco: sempre", "Tocco da gioco: mai"};

    private SharedPreferences prefs;
    private LinearLayout root;

    private int dp(float v) { return GsNeon.dp(this, v); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (getActionBar() != null) getActionBar().hide();
        getWindow().setStatusBarColor(0xFF070A12); getWindow().setNavigationBarColor(0xFF0B1020);
        prefs = getSharedPreferences("games", MODE_PRIVATE);

        ScrollView sv = new ScrollView(this);
        sv.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF070A12, 0xFF0B1020, 0xFF070A12}));
        sv.setFitsSystemWindows(true);
        root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(22), dp(18), dp(36)); sv.addView(root);

        TextView logo = GsNeon.text(this, "Q5Q // GAME SPACE", 26, GsNeon.CYAN, GsNeon.HEAD);
        logo.setLetterSpacing(0.1f);
        logo.getPaint().setShader(new LinearGradient(0, 0, dp(300), 0, GsNeon.CYAN, GsNeon.MAGENTA, Shader.TileMode.CLAMP));
        root.addView(logo);
        TextView sub = GsNeon.text(this, "Libreria giochi e regolazioni per gioco. In partita: scorri dal bordo in alto a sinistra o a destra.",
                13, GsNeon.SUB, GsNeon.BODY);
        sub.setPadding(0, dp(6), 0, dp(4)); root.addView(sub);

        PackageManager pm = getPackageManager();
        List<ApplicationInfo> games = new ArrayList<>();
        for (ApplicationInfo ai : pm.getInstalledApplications(0))
            if (ai.category == ApplicationInfo.CATEGORY_GAME || (ai.flags & ApplicationInfo.FLAG_IS_GAME) != 0) games.add(ai);
        Collections.sort(games, (x, y) -> String.valueOf(x.loadLabel(pm)).compareToIgnoreCase(String.valueOf(y.loadLabel(pm))));

        summary(pm, games);

        // interruttori generali
        root.addView(GsNeon.label(this, "Game Space"));
        LinearLayout r = new LinearLayout(this);
        r.addView(switchTile("GAME SPACE", "pannello in gioco", !"0".equals(SystemProperties.get("persist.sys.q5q.gamespace", "1")),
                v -> SystemProperties.set("persist.sys.q5q.gamespace", v ? "1" : "0")), cell(0));
        r.addView(switchTile("INDICATORE FPS", "capsula HUD in gioco", "1".equals(SystemProperties.get("persist.sys.q5q.gamehud", "0")),
                v -> SystemProperties.set("persist.sys.q5q.gamehud", v ? "1" : "0")), cell(1));
        root.addView(r);

        root.addView(GsNeon.label(this, "Sblocco massimo"));
        TextView ex = GsNeon.text(this, "Molti giochi concedono 90/120 fps e grafica al massimo solo ai modelli di un loro elenco. "
                + "Con lo sblocco il gioco (solo lui) vede un modello di quell'elenco, in modalita' Prestazioni, a risoluzione piena "
                + "e senza limite di fps. Non tocca Google ne' le verifiche di sicurezza. Alcuni giochi online lo vietano nelle loro "
                + "regole: usalo sapendolo. Se un gioco non parte o perde le impostazioni, rimettilo su \"spento\".", 12, GsNeon.SUB, GsNeon.BODY);
        root.addView(ex);
        final Spinner all = spinner(root, UNLOCK_ALL, SystemProperties.getInt("persist.sys.q5q.gunlock_all", 0));
        all.post(() -> all.setOnItemSelectedListener(new Sel() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int i, long id) {
                if (SystemProperties.getInt("persist.sys.q5q.gunlock_all", 0) == i) return;
                SystemProperties.set("persist.sys.q5q.gunlock_all", String.valueOf(i));
                Toast.makeText(GamesActivity.this, "Chiudi e riapri i giochi", Toast.LENGTH_SHORT).show();
            }
        }));

        root.addView(GsNeon.label(this, "Giochi (" + games.size() + ")"));
        if (games.isEmpty()) root.addView(GsNeon.text(this, "Nessun gioco installato (le app si riconoscono dalla categoria \"Giochi\").", 14, GsNeon.SUB, GsNeon.BODY));
        for (ApplicationInfo ai : games) addGame(pm, ai);

        // molti giochi non si dichiarano "gioco" (es. Tacticus): tutte le altre app apribili, su richiesta
        HashSet<String> inGames = new HashSet<>();
        for (ApplicationInfo ai : games) inGames.add(ai.packageName);
        Intent li = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        LinkedHashMap<String, ApplicationInfo> others = new LinkedHashMap<>();
        for (ResolveInfo ri : pm.queryIntentActivities(li, 0)) {
            String p = ri.activityInfo.packageName;
            if (inGames.contains(p) || others.containsKey(p) || p.equals(getPackageName())) continue;
            others.put(p, ri.activityInfo.applicationInfo);
        }
        final List<ApplicationInfo> rest = new ArrayList<>(others.values());
        Collections.sort(rest, (x, y) -> String.valueOf(x.loadLabel(pm)).compareToIgnoreCase(String.valueOf(y.loadLabel(pm))));
        if (!rest.isEmpty()) {
            root.addView(GsNeon.label(this, "Altre app"));
            TextView os2 = GsNeon.text(this, "Anche chi non si dichiara gioco: stesse regolazioni, utile per lo schermo intero (bande nere).", 12, GsNeon.SUB, GsNeon.BODY);
            root.addView(os2);
            final TextView more = button("MOSTRA ALTRE APP (" + rest.size() + ")", false);
            LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ml.topMargin = dp(8); root.addView(more, ml);
            more.setOnClickListener(v -> { root.removeView(more); for (ApplicationInfo ai : rest) addGame(pm, ai); });
        }
        setContentView(sv);
    }

    private abstract static class Sel implements AdapterView.OnItemSelectedListener {
        @Override public void onNothingSelected(AdapterView<?> p) { }
    }

    private LinearLayout.LayoutParams cell(int col) {
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        l.setMargins(col == 0 ? 0 : dp(4), dp(4), col == 0 ? dp(4) : 0, dp(4));
        return l;
    }

    private void summary(PackageManager pm, List<ApplicationInfo> games) {
        long total = 0, lastAt = 0; String lastPkg = null;
        for (String k : prefs.getAll().keySet()) {
            if (k.endsWith(".playtime")) total += prefs.getLong(k, 0);
            if (k.endsWith(".lastat")) { long t = prefs.getLong(k, 0); if (t > lastAt) { lastAt = t; lastPkg = k.substring(0, k.length() - 7); } }
        }
        LinearLayout c = new LinearLayout(this); c.setOrientation(LinearLayout.HORIZONTAL);
        c.setBackground(GsNeon.panel(this)); c.setPadding(dp(16), dp(14), dp(16), dp(14));
        c.addView(stat(String.valueOf(games.size()), "GIOCHI"));
        c.addView(stat(total > 0 ? GameSpace.dur(total) : "--", "TEMPO DI GIOCO"));
        GsTelemetry.Report r = lastPkg == null ? null : GsTelemetry.Report.parse(prefs.getString(lastPkg + ".last", null));
        c.addView(stat(r == null ? "--" : r.avg + " fps", r == null ? "ULTIMA PARTITA" : "ULTIMA · " + label(pm, lastPkg).toUpperCase(Locale.ROOT)));
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        l.topMargin = dp(12); root.addView(c, l);
    }

    private View stat(String big, String small) {
        LinearLayout c = new LinearLayout(this); c.setOrientation(LinearLayout.VERTICAL);
        c.addView(GsNeon.text(this, big, 18, GsNeon.TEXT, GsNeon.MONO));
        TextView s = GsNeon.text(this, small, 9.5f, GsNeon.CYAN, GsNeon.HEAD); s.setLetterSpacing(0.1f); s.setSingleLine(true);
        s.setEllipsize(android.text.TextUtils.TruncateAt.END);
        s.setPadding(0, dp(3), 0, 0); c.addView(s);
        c.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return c;
    }

    private static String label(PackageManager pm, String pkg) {
        try { return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0))); } catch (Throwable e) { return pkg; }
    }

    private interface Toggle { void set(boolean v); }

    private View switchTile(String title, String sub, boolean init, Toggle tg) {
        final LinearLayout v = new LinearLayout(this); v.setOrientation(LinearLayout.VERTICAL);
        v.setPadding(dp(12), dp(10), dp(10), dp(10));
        TextView a = GsNeon.text(this, title, 13, GsNeon.TEXT, GsNeon.HEAD); a.setLetterSpacing(0.05f);
        final TextView s = GsNeon.text(this, "", 11, GsNeon.SUB, GsNeon.BODY); s.setPadding(0, dp(3), 0, 0);
        v.addView(a); v.addView(s);
        final boolean[] st = {init};
        Runnable paint = () -> {
            s.setText((st[0] ? "● ATTIVO  " : "○ SPENTO  ") + sub); s.setTextColor(st[0] ? GsNeon.LIME : GsNeon.SUB);
            v.setBackground(GsNeon.tile(this, st[0]));
        };
        paint.run();
        v.setOnClickListener(x -> { st[0] = !st[0]; paint.run(); tg.set(st[0]); });
        return v;
    }

    private TextView button(String s, boolean primary) {
        TextView t = GsNeon.text(this, s, 12.5f, GsNeon.TEXT, GsNeon.HEAD);
        t.setLetterSpacing(0.08f); GsNeon.center(t);
        t.setPadding(dp(14), dp(9), dp(14), dp(9));
        t.setBackground(GsNeon.tile(this, primary));
        return t;
    }

    private void addGame(PackageManager pm, ApplicationInfo ai) {
        final String pkg = ai.packageName;
        LinearLayout c = new LinearLayout(this); c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(GsNeon.card(this));
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10); root.addView(c, lp);

        LinearLayout h = new LinearLayout(this); h.setGravity(Gravity.CENTER_VERTICAL);
        ImageView ic = new ImageView(this); ic.setImageDrawable(ai.loadIcon(pm));
        h.addView(ic, new LinearLayout.LayoutParams(dp(46), dp(46)));
        LinearLayout tt = new LinearLayout(this); tt.setOrientation(LinearLayout.VERTICAL); tt.setPadding(dp(12), 0, dp(8), 0);
        tt.addView(GsNeon.text(this, String.valueOf(ai.loadLabel(pm)), 16, GsNeon.TEXT, GsNeon.HEAD));
        GsTelemetry.Report r = GsTelemetry.Report.parse(prefs.getString(pkg + ".last", null));
        long play = prefs.getLong(pkg + ".playtime", 0);
        String line = r == null ? "nessuna partita registrata"
                : String.format(Locale.ROOT, "ultima: %d fps medi · %d%% stabile · %s", r.avg, r.stab, GameSpace.dur(r.secs));
        if (play > 0) line += "\ntotale " + GameSpace.dur(play);
        TextView ls = GsNeon.text(this, line, 11, r == null ? GsNeon.DIM : GsNeon.grade(r.stab, 90, 70), GsNeon.MONO);
        ls.setPadding(0, dp(3), 0, 0); tt.addView(ls);
        h.addView(tt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView play2 = button("GIOCA", true);
        play2.setOnClickListener(v -> {
            Intent i = pm.getLaunchIntentForPackage(pkg);
            if (i != null) try { startActivity(i); } catch (Throwable t) { Log.w(TAG, "avvio", t); }
        });
        h.addView(play2);
        c.addView(h);

        final LinearLayout opts = new LinearLayout(this); opts.setOrientation(LinearLayout.VERTICAL);
        opts.setVisibility(View.GONE); opts.setPadding(0, dp(6), 0, 0);
        final TextView tog = GsNeon.text(this, "REGOLAZIONI ▾", 11, GsNeon.CYAN, GsNeon.HEAD);
        tog.setLetterSpacing(0.12f); tog.setPadding(0, dp(10), 0, dp(2));
        final boolean[] built = {false};
        tog.setOnClickListener(v -> {
            if (!built[0]) { built[0] = true; buildOptions(opts, pkg); }
            boolean show = opts.getVisibility() != View.VISIBLE;
            opts.setVisibility(show ? View.VISIBLE : View.GONE);
            tog.setText(show ? "REGOLAZIONI ▴" : "REGOLAZIONI ▾");
        });
        c.addView(tog); c.addView(opts);
    }

    /** regolazioni del gioco (costruite solo all'apertura: la pagina resta leggera anche con molte app) */
    private void buildOptions(LinearLayout c, final String pkg) {
        final Spinner mode = spinner(c, MODES, prefs.getInt(pkg + ".mode", 0));
        final Spinner scale = spinner(c, SCALES, prefs.getInt(pkg + ".scale", 0));
        final Spinner fps = spinner(c, FPS, prefs.getInt(pkg + ".fps", 0));
        final Spinner scr = spinner(c, SCREEN, prefs.getInt(pkg + ".screen", 0));
        final Spinner ori = spinner(c, ORIENT, prefs.getInt(pkg + ".land", 0));
        final Spinner qp = spinner(c, QPROF, prefs.getInt(pkg + ".q5qprof", 3));
        final Spinner tc = spinner(c, TOUCH, prefs.getInt(pkg + ".touch", 0));
        final Spinner un = spinner(c, UNLOCK, SystemProperties.getInt("persist.sys.q5q.gunlock." + pkg, 0));
        // M498: profilo Fold Reflex per questo gioco (il regista q5q_reflex lo scrive nella lista del layer)
        final String rp = SystemProperties.get("persist.sys.q5q.reflex." + pkg, "");
        final Spinner rx = spinner(c, REFLEX, "min".equals(rp) ? 1 : "flu".equals(rp) ? 2 : "off".equals(rp) ? 3 : 0);
        rx.post(() -> rx.setOnItemSelectedListener(new Sel() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int i, long id) {
                String nv = i == 1 ? "min" : i == 2 ? "flu" : i == 3 ? "off" : "";
                if (nv.equals(SystemProperties.get("persist.sys.q5q.reflex." + pkg, ""))) return;
                try {
                    SystemProperties.set("persist.sys.q5q.reflex." + pkg, nv);
                    try { ((ActivityManager) getSystemService(ACTIVITY_SERVICE)).forceStopPackage(pkg); } catch (Throwable ignored) { }
                    Toast.makeText(GamesActivity.this, "Profilo Reflex salvato: vale dalla prossima apertura del gioco", Toast.LENGTH_SHORT).show();
                } catch (Throwable t) { Log.w(TAG, "reflex", t); }
            }
        }));
        final Sel l2 = new Sel() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                prefs.edit().putInt(pkg + ".q5qprof", qp.getSelectedItemPosition()).putInt(pkg + ".touch", tc.getSelectedItemPosition()).apply();
            }
        };
        qp.post(() -> { qp.setOnItemSelectedListener(l2); tc.setOnItemSelectedListener(l2); });
        final Sel l = new Sel() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                apply(pkg, mode.getSelectedItemPosition(), scale.getSelectedItemPosition(), fps.getSelectedItemPosition());
                applyScreen(pkg, scr.getSelectedItemPosition());
            }
        };
        mode.post(() -> { mode.setOnItemSelectedListener(l); scale.setOnItemSelectedListener(l); fps.setOnItemSelectedListener(l); scr.setOnItemSelectedListener(l); });
        final Sel l3 = new Sel() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { applyLand(pkg, pos); }
        };
        ori.post(() -> ori.setOnItemSelectedListener(l3));
        un.post(() -> un.setOnItemSelectedListener(new Sel() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int i, long id) {
                if (SystemProperties.getInt("persist.sys.q5q.gunlock." + pkg, 0) == i) return;
                try {
                    SystemProperties.set("persist.sys.q5q.gunlock." + pkg, i == 0 ? "" : String.valueOf(i));
                    if (i >= 2) { mode.setSelection(1); scale.setSelection(0); fps.setSelection(0); qp.setSelection(0); }
                    try { ((ActivityManager) getSystemService(ACTIVITY_SERVICE)).forceStopPackage(pkg); } catch (Throwable ignored) { }
                    Toast.makeText(GamesActivity.this, i >= 2 ? "Sblocco attivo: riapri il gioco e scegli fps/grafica nelle sue impostazioni"
                            : "Riapri il gioco", Toast.LENGTH_LONG).show();
                } catch (Throwable t) { Log.w(TAG, "gunlock", t); }
            }
        }));
    }

    /** menu a tendina nello stile neon (testo chiaro su fondo scuro, qualunque sia il tema di sistema) */
    private Spinner spinner(LinearLayout parent, String[] items, int sel) {
        Spinner s = new Spinner(this, Spinner.MODE_DROPDOWN);
        s.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, items) {
            @Override public View getView(int pos, View cv, ViewGroup p) { return style(super.getView(pos, cv, p), false); }
            @Override public View getDropDownView(int pos, View cv, ViewGroup p) { return style(super.getDropDownView(pos, cv, p), true); }
        });
        s.setPopupBackgroundDrawable(new ColorDrawable(0xF2101626));
        s.setBackground(GsNeon.tile(this, false));
        if (sel >= 0 && sel < items.length) s.setSelection(sel, false);
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        l.topMargin = dp(6);
        parent.addView(s, l);
        return s;
    }

    private View style(View v, boolean drop) {
        if (v instanceof TextView) {
            TextView t = (TextView) v;
            t.setTextColor(drop ? GsNeon.TEXT : GsNeon.TEXT); t.setTextSize(13.5f); t.setTypeface(GsNeon.BODY);
            t.setPadding(dp(12), dp(drop ? 12 : 9), dp(12), dp(drop ? 12 : 9));
            if (drop) t.setBackgroundColor(0x00000000);
        }
        return v;
    }

    // schermo intero: toglie le bande nere (letterbox) forzando il rapporto a tutto schermo per quell'app
    private void applyScreen(String pkg, int s) {
        if (prefs.getInt(pkg + ".screen", 0) == s) return;
        prefs.edit().putInt(pkg + ".screen", s).apply();
        try {
            SystemProperties.set("persist.sys.q5q.fs." + pkg, s == 1 ? "1" : "");
            String cur = SystemProperties.get("persist.sys.q5q.fullscreen_pkgs", "");
            if (!cur.isEmpty()) {
                LinkedHashSet<String> set = new LinkedHashSet<>();
                for (String p : cur.split(",")) { p = p.trim(); if (!p.isEmpty() && !p.equals(pkg)) set.add(p); }
                SystemProperties.set("persist.sys.q5q.fullscreen_pkgs", String.join(",", set));
            }
        } catch (Throwable t) { Log.w(TAG, "fullscreen_pkgs", t); }
        try {
            PackageManager pm = getPackageManager();
            int full = 6;
            try { full = PackageManager.class.getField("USER_MIN_ASPECT_RATIO_FULLSCREEN").getInt(null); } catch (Throwable ignored) { }
            Method mt = PackageManager.class.getMethod("setUserMinAspectRatio", String.class, int.class);
            mt.invoke(pm, pkg, s == 1 ? full : 0);
        } catch (Throwable ignored) { }
        try { ((ActivityManager) getSystemService(ACTIVITY_SERVICE)).forceStopPackage(pkg); } catch (Throwable ignored) { }
        Toast.makeText(this, s == 1 ? "Schermo intero attivo: riapri il gioco" : "Rapporto originale ripristinato", Toast.LENGTH_SHORT).show();
    }

    private void applyLand(String pkg, int s) {
        if (prefs.getInt(pkg + ".land", 0) == s) return;
        prefs.edit().putInt(pkg + ".land", s).apply();
        try { SystemProperties.set("persist.sys.q5q.land." + pkg, s == 1 ? "1" : ""); } catch (Throwable t) { Log.w(TAG, "land", t); }
        try { ((ActivityManager) getSystemService(ACTIVITY_SERVICE)).forceStopPackage(pkg); } catch (Throwable ignored) { }
        Toast.makeText(this, s == 1 ? "Orizzontale forzato: riapri il gioco" : "Orientamento deciso dal gioco", Toast.LENGTH_SHORT).show();
    }

    private void apply(String pkg, int m, int sc, int f) {
        if (prefs.getInt(pkg + ".mode", 0) == m && prefs.getInt(pkg + ".scale", 0) == sc && prefs.getInt(pkg + ".fps", 0) == f) return;
        prefs.edit().putInt(pkg + ".mode", m).putInt(pkg + ".scale", sc).putInt(pkg + ".fps", f).apply();
        String cfg = "downscaleFactor=" + SCALE_VAL[sc] + (FPS_VAL[f] > 0 ? ",fps=" + FPS_VAL[f] : "");
        String overlay = "mode=2," + cfg + ":mode=3," + cfg;
        try {
            if (sc == 0 && f == 0) DeviceConfig.deleteProperty("game_overlay", pkg);
            else DeviceConfig.setProperty("game_overlay", pkg, overlay, false);
        } catch (Throwable t) { Log.w(TAG, "game_overlay", t); }
        try {
            GameManager gm = getSystemService(GameManager.class);
            if (gm != null) gm.setGameMode(pkg, MODE_VAL[m]);
        } catch (Throwable t) { Log.w(TAG, "setGameMode", t); }
    }
}
