package org.q5q.gallery;

import android.app.Activity;
import android.content.ContentValues;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.net.Uri;
import android.opengl.GLES30;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * M500: editor video professionale della Galleria. Anteprima GPU dal vivo con gli stessi shader dell'esportazione
 * (colore, filtri, nitidezza, riduzione rumore, ritaglio, rotazione, specchio, testo, dissolvenze), timeline con
 * parti (dividi / elimina / maniglie), velocita' 0,1x-8x con audio a intonazione invariata, fps 24-120 con
 * interpolazione a flusso ottico, stabilizzazione, risoluzione fino a 4K, HEVC/H.264, qualita', volume e dissolvenze
 * audio, foto dal fotogramma, annulla/ripeti. L'originale non viene mai toccato: si salva una copia in Film/Q5Q.
 */
public final class Q5qVideoEdit extends FrameLayout {
    private static final String TAG = "Q5qVideoEdit";

    public interface Host { void onClose(Uri saved); }

    private final Activity a;
    private final Uri uri;
    private final String path;
    private final Host host;
    private final float dp;
    private final Handler main = new Handler(Looper.getMainLooper());

    private Q5qVideoEngine.P p = new Q5qVideoEngine.P();
    private final ArrayList<Q5qVideoEngine.P> hist = new ArrayList<>();
    private int hi = -1;

    private int vw, vh, srcRot; private long durMs; private float srcFps = 30;
    private final TextureView tex;
    private Anteprima prev;
    private MediaPlayer mp;
    private final Timeline tl;
    private final TextView timeTxt, playBtn;
    private final LinearLayout panel;
    private final List<TextView> tabs = new ArrayList<>();
    private int tab;
    private int selSeg = 0;
    private final LinearLayout busy; private final TextView busyTxt; private final ProgressBar busyBar;
    private volatile Q5qVideoEngine engine;
    private final TextView undoB, redoB;

    private static final String[] TABS = {"Taglia", "Velocità", "Colore", "Filtri", "Qualità", "FPS", "Inquadra", "Stabilizza", "Testo", "Audio"};

    public Q5qVideoEdit(Activity act, Uri u, String pth, int insetTop, int insetBottom, Host h) {
        super(act);
        a = act; uri = u; path = pth; host = h;
        dp = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1, act.getResources().getDisplayMetrics());
        setBackgroundColor(0xff05040a);
        setClickable(true);
        readInfo();
        p.seg.add(new long[]{0, durMs * 1000});

        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(0, insetTop, 0, insetBottom);
        addView(col, new LayoutParams(-1, -1));

        LinearLayout top = new LinearLayout(act);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(d(10), d(6), d(10), d(6));
        top.addView(btn("Chiudi", v -> close(null), false));
        undoB = icon("↶", v -> undo());
        redoB = icon("↷", v -> redo());
        top.addView(undoB); top.addView(redoB);
        TextView title = new TextView(act);
        title.setText("Editor video"); title.setTextColor(Color.WHITE); title.setTextSize(16); title.setGravity(Gravity.CENTER);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        top.addView(btn("Esporta", v -> exportSheet(), true));
        col.addView(top);
        commit();

        FrameLayout pv = new FrameLayout(act);
        tex = new TextureView(act);
        pv.addView(tex, new LayoutParams(-1, -1));
        playBtn = new TextView(act);
        playBtn.setText("▶"); playBtn.setTextColor(Color.WHITE); playBtn.setTextSize(15); playBtn.setGravity(Gravity.CENTER);
        playBtn.setBackground(glass(0x66000000, 22));
        LayoutParams pbl = new LayoutParams(d(52), d(44), Gravity.BOTTOM | Gravity.START);
        pbl.leftMargin = d(12); pbl.bottomMargin = d(10);
        pv.addView(playBtn, pbl);
        playBtn.setOnClickListener(v -> togglePlay());
        tex.setOnClickListener(v -> togglePlay());
        col.addView(pv, new LinearLayout.LayoutParams(-1, 0, 1));
        tex.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int hh) { if (prev == null) prev = new Anteprima(st, w, hh); }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int hh) { if (prev != null) prev.size(w, hh); }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) { stopAll(); return false; }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });

        LinearLayout bot = new LinearLayout(act);
        bot.setOrientation(LinearLayout.VERTICAL);
        bot.setPadding(d(10), d(8), d(10), d(8));
        GradientDrawable g = new GradientDrawable(); g.setColor(0xf014111c);
        g.setCornerRadii(new float[]{d(22), d(22), d(22), d(22), 0, 0, 0, 0});
        g.setStroke(Math.max(1, d(0.8f)), 0x2effffff);
        bot.setBackground(g);
        timeTxt = new TextView(act);
        timeTxt.setTextColor(0xffd9d2e6); timeTxt.setTextSize(12.5f); timeTxt.setGravity(Gravity.CENTER);
        bot.addView(timeTxt);
        tl = new Timeline();
        LinearLayout.LayoutParams tll = new LinearLayout.LayoutParams(-1, d(64));
        tll.topMargin = d(4); tll.bottomMargin = d(6);
        bot.addView(tl, tll);
        HorizontalScrollView ts = new HorizontalScrollView(act);
        ts.setHorizontalScrollBarEnabled(false);
        LinearLayout tr = new LinearLayout(act);
        for (int i = 0; i < TABS.length; i++) {
            final int k = i;
            TextView t = chip(TABS[i], v -> { tab = k; paintTabs(); buildPanel(); });
            tabs.add(t); tr.addView(t);
        }
        ts.addView(tr);
        bot.addView(ts);
        ScrollView ps = new ScrollView(act);
        panel = new LinearLayout(act);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(d(2), d(8), d(2), 0);
        ps.addView(panel);
        bot.addView(ps, new LinearLayout.LayoutParams(-1, d(176)));
        col.addView(bot);

        busy = new LinearLayout(act);
        busy.setOrientation(LinearLayout.VERTICAL); busy.setGravity(Gravity.CENTER);
        busy.setBackgroundColor(0xcc000000); busy.setClickable(true); busy.setVisibility(GONE);
        busyTxt = new TextView(act);
        busyTxt.setTextColor(Color.WHITE); busyTxt.setTextSize(15); busyTxt.setGravity(Gravity.CENTER); busyTxt.setPadding(d(24), 0, d(24), d(10));
        busy.addView(busyTxt);
        busyBar = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
        busyBar.setMax(1000);
        busyBar.setProgressTintList(ColorStateList.valueOf(0xffc9b6ff));
        busy.addView(busyBar, new LinearLayout.LayoutParams(d(260), d(8)));
        TextView stop = btn("Annulla", v -> { Q5qVideoEngine e = engine; if (e != null) e.cancel = true; }, false);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-2, -2); sl.topMargin = d(18);
        busy.addView(stop, sl);
        addView(busy, new LayoutParams(-1, -1));

        paintTabs();
        buildPanel();
        updateTime();
        tl.loadFrames();
    }

    private int d(float v) { return Math.round(v * dp); }

    // ------------------------------------------------------------------ annulla / ripeti

    private void commit() {
        while (hist.size() > hi + 1) hist.remove(hist.size() - 1);
        hist.add(p.copy()); hi = hist.size() - 1;
        if (hist.size() > 200) { hist.remove(0); hi--; }
        paintUndo();
    }

    private void undo() { if (hi <= 0) return; hi--; restore(); }
    private void redo() { if (hi >= hist.size() - 1) return; hi++; restore(); }

    private void restore() {
        p = hist.get(hi).copy();
        selSeg = Math.max(0, Math.min(selSeg, p.seg.size() - 1));
        if (prev != null) prev.textChanged();
        applyPlayer(); buildPanel(); redraw(); updateTime(); tl.invalidate(); paintUndo();
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
    }

    private void paintUndo() {
        undoB.setAlpha(hi > 0 ? 1f : 0.35f);
        redoB.setAlpha(hi < hist.size() - 1 ? 1f : 0.35f);
    }

    // ------------------------------------------------------------------ interfaccia

    private GradientDrawable glass(int col, float r) {
        GradientDrawable g = new GradientDrawable(); g.setColor(col); g.setCornerRadius(d(r));
        g.setStroke(Math.max(1, d(0.8f)), 0x2effffff); return g;
    }

    private TextView btn(String t, View.OnClickListener l, boolean primary) {
        TextView b = new TextView(a);
        b.setText(t); b.setTextSize(14); b.setGravity(Gravity.CENTER);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setTextColor(primary ? 0xff17121f : Color.WHITE);
        b.setPadding(d(16), d(9), d(16), d(9));
        GradientDrawable g = new GradientDrawable(); g.setCornerRadius(d(20)); g.setColor(primary ? 0xffe9e1ff : 0x33ffffff);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), g, null));
        b.setOnClickListener(l);
        return b;
    }

    private TextView icon(String t, View.OnClickListener l) {
        TextView b = new TextView(a);
        b.setText(t); b.setTextSize(21); b.setTextColor(Color.WHITE); b.setGravity(Gravity.CENTER);
        b.setPadding(d(10), 0, d(10), 0);
        b.setOnClickListener(l);
        return b;
    }

    private TextView chip(String t, View.OnClickListener l) {
        TextView b = new TextView(a);
        b.setText(t); b.setTextSize(13.5f); b.setGravity(Gravity.CENTER);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setPadding(d(14), d(8), d(14), d(8));
        if (l != null) b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2); lp.rightMargin = d(6);
        b.setLayoutParams(lp);
        paint(b, false);
        return b;
    }

    private void paint(TextView c, boolean on) {
        GradientDrawable g = new GradientDrawable(); g.setCornerRadius(d(18));
        g.setColor(on ? 0xffe9e1ff : 0x22ffffff);
        if (!on) g.setStroke(Math.max(1, d(0.8f)), 0x2effffff);
        c.setBackground(g);
        c.setTextColor(on ? 0xff17121f : Color.WHITE);
    }

    private void paintTabs() { for (int i = 0; i < tabs.size(); i++) paint(tabs.get(i), i == tab); }

    private interface IntOn { void on(int k); }
    private interface FloatOn { void on(float x); }
    private interface Fmt { String f(float x); }

    private View chips(String[] labels, int sel, IntOn on) {
        LinearLayout r = new LinearLayout(a);
        List<TextView> l = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            final int k = i;
            TextView c = chip(labels[i], null);
            c.setOnClickListener(v -> { for (int j = 0; j < l.size(); j++) paint(l.get(j), j == k); on.on(k); });
            paint(c, i == sel);
            l.add(c); r.addView(c);
        }
        HorizontalScrollView hs = new HorizontalScrollView(a);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setPadding(0, d(3), 0, d(5));
        hs.addView(r);
        return hs;
    }

    private void label(String t) {
        TextView l = new TextView(a);
        l.setText(t); l.setTextColor(0xffa79fb6); l.setTextSize(12.5f); l.setPadding(d(4), d(4), 0, d(2));
        panel.addView(l);
    }

    private void slider(String name, float min, float max, float val, Fmt fmt, FloatOn set) {
        LinearLayout r = new LinearLayout(a);
        r.setGravity(Gravity.CENTER_VERTICAL);
        TextView l = new TextView(a);
        l.setText(name); l.setTextColor(0xffeee8f8); l.setTextSize(13.5f);
        r.addView(l, new LinearLayout.LayoutParams(d(108), -2));
        SeekBar sb = new SeekBar(a);
        sb.setMax(1000);
        sb.setProgress(Math.round((Math.max(min, Math.min(max, val)) - min) / (max - min) * 1000));
        sb.setProgressTintList(ColorStateList.valueOf(0xffc9b6ff));
        sb.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        sb.setProgressBackgroundTintList(ColorStateList.valueOf(0x55ffffff));
        TextView v = new TextView(a);
        v.setTextColor(0xffa79fb6); v.setTextSize(12.5f); v.setGravity(Gravity.END);
        v.setText(fmt.f(val));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int pr, boolean user) {
                if (!user) return;
                float x = min + (max - min) * pr / 1000f;
                if (min < 0 && max > 0 && Math.abs(x) < (max - min) * 0.015f) x = 0;
                set.on(x); v.setText(fmt.f(x)); redraw(); updateTime();
            }
            @Override public void onStartTrackingTouch(SeekBar s) { getParent().requestDisallowInterceptTouchEvent(true); }
            @Override public void onStopTrackingTouch(SeekBar s) { commit(); }
        });
        r.addView(sb, new LinearLayout.LayoutParams(0, d(40), 1));
        r.addView(v, new LinearLayout.LayoutParams(d(62), -2));
        panel.addView(r);
    }

    private static String pct(float v) { int x = Math.round(v * 100); return (x > 0 ? "+" : "") + x; }

    private View row(View... vs) {
        LinearLayout r = new LinearLayout(a);
        for (View v : vs) r.addView(v);
        HorizontalScrollView hs = new HorizontalScrollView(a); hs.setHorizontalScrollBarEnabled(false); hs.addView(r);
        return hs;
    }

    private void buildPanel() {
        panel.removeAllViews();
        switch (tab) {
            case 0: {
                panel.addView(row(
                        chip("✂ Dividi qui", v -> split()),
                        chip("🗑 Elimina parte", v -> deleteSeg()),
                        chip("↺ Tutto il video", v -> { p.seg.clear(); p.seg.add(new long[]{0, durMs * 1000}); selSeg = 0; commit(); tl.invalidate(); updateTime(); }),
                        chip("▣ Foto da qui", v -> grabFrame())));
                label("Trascina le maniglie chiare della parte scelta. Tocca una parte per sceglierla, tocca la striscia per spostarti. Dividi ed Elimina tolgono i pezzi che non vuoi.");
                break;
            }
            case 1: {
                final float[] sp = {0.1f, 0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f, 4f, 8f};
                String[] lb = new String[sp.length]; int sel = -1;
                for (int i = 0; i < sp.length; i++) { lb[i] = fmtX(sp[i]); if (Math.abs(sp[i] - p.speed) < 0.001f) sel = i; }
                label("Velocità");
                panel.addView(chips(lb, sel, k -> { p.speed = sp[k]; applyPlayer(); commit(); updateTime(); buildPanel(); }));
                slider("Fine", 0.1f, 8f, p.speed, this::fmtX, x -> { p.speed = Math.max(0.1f, x); applyPlayer(); });
                label("Audio quando cambi velocità");
                panel.addView(chips(new String[]{"Voce naturale", "Effetto nastro"}, p.keepPitch ? 0 : 1, k -> { p.keepPitch = k == 0; applyPlayer(); commit(); }));
                label("Rallentatore fluido: nella scheda FPS scegli 60 o 120 e «Fluido», i fotogrammi mancanti vengono creati.");
                break;
            }
            case 2: {
                slider("Esposizione", -1, 1, p.expo, Q5qVideoEdit::pct, x -> p.expo = x);
                slider("Luminosità", -1, 1, p.bright, Q5qVideoEdit::pct, x -> p.bright = x);
                slider("Contrasto", -1, 1, p.contrast, Q5qVideoEdit::pct, x -> p.contrast = x);
                slider("Saturazione", -1, 1, p.sat, Q5qVideoEdit::pct, x -> p.sat = x);
                slider("Vividezza", -1, 1, p.vib, Q5qVideoEdit::pct, x -> p.vib = x);
                slider("Calore", -1, 1, p.warm, Q5qVideoEdit::pct, x -> p.warm = x);
                slider("Tinta", -1, 1, p.tint, Q5qVideoEdit::pct, x -> p.tint = x);
                slider("Vignettatura", 0, 1, p.vig, Q5qVideoEdit::pct, x -> p.vig = x);
                slider("Grana", 0, 1, p.grain, Q5qVideoEdit::pct, x -> p.grain = x);
                panel.addView(row(
                        chip("✨ Auto", v -> { p.expo = 0.06f; p.contrast = 0.14f; p.vib = 0.3f; p.sharp = Math.max(p.sharp, 0.25f); commit(); buildPanel(); redraw(); }),
                        chip("Azzera colore", v -> { p.expo = p.bright = p.contrast = p.sat = p.vib = p.warm = p.tint = p.vig = p.grain = 0; commit(); buildPanel(); redraw(); })));
                break;
            }
            case 3: {
                label("Filtri (si sommano alle regolazioni di Colore)");
                panel.addView(chips(Q5qVideoEngine.FILTRI, p.filter, k -> { p.filter = k; commit(); redraw(); }));
                break;
            }
            case 4: {
                slider("Nitidezza", 0, 1, p.sharp, Q5qVideoEdit::pct, x -> p.sharp = x);
                slider("Riduci rumore", 0, 1, p.den, Q5qVideoEdit::pct, x -> p.den = x);
                label("Risoluzione di uscita (anche più alta dell'originale)");
                final int[] rs = risoluzioni();
                int sel = 0; for (int i = 0; i < rs.length; i++) if (rs[i] == p.outShort) sel = i;
                panel.addView(chips(etichette(rs), sel, k -> { p.outShort = rs[k]; commit(); }));
                panel.addView(row(chip("✨ Migliora qualità", v -> {
                    p.sharp = 0.45f; p.den = 0.5f;
                    int s = Math.min(vw, vh);
                    if (p.outShort == 0 && s < 1440) p.outShort = Math.min(s <= 720 ? 1080 : 1440, maxShort());
                    commit(); buildPanel(); redraw();
                })));
                break;
            }
            case 5: {
                final int[] fs = {0, 24, 25, 30, 48, 60, 90, 120};
                int sel = 0; for (int i = 0; i < fs.length; i++) if (fs[i] == p.outFps) sel = i;
                label("Fotogrammi al secondo (originale: " + Math.round(srcFps) + ")");
                panel.addView(chips(new String[]{"Originale", "24", "25", "30", "48", "60", "90", "120"}, sel, k -> { p.outFps = fs[k]; commit(); updateTime(); }));
                label("Come creare o togliere i fotogrammi");
                panel.addView(chips(new String[]{"Semplice", "Fusione", "Fluido (flusso ottico)"}, p.fpsMode, k -> { p.fpsMode = k; commit(); }));
                label("Fluido calcola il movimento tra due fotogrammi e crea quelli intermedi (30→60/120, rallentatori morbidi). Fusione sfuma i fotogrammi (mosso cinematografico).");
                break;
            }
            case 6: {
                panel.addView(row(
                        chip("Ruota ↻", v -> { p.rot = (p.rot + 90) % 360; p.cl = p.ct = 0; p.cr = p.cb = 1; commit(); redraw(); buildPanel(); }),
                        chip("Specchia ⇄", v -> { p.flip = !p.flip; commit(); redraw(); })));
                label("Formato");
                final float[] rr = {0, 16f / 9, 9f / 16, 1f, 4f / 5, 21f / 9};
                panel.addView(chips(new String[]{"Libero", "16:9", "9:16", "1:1", "4:5", "21:9"}, -1, k -> { crop(rr[k]); commit(); redraw(); buildPanel(); }));
                slider("Zoom", 1f, 3f, 1f / Math.max(0.05f, Math.max(p.cr - p.cl, p.cb - p.ct)), x -> String.format(Locale.ITALY, "%.2fx", x), this::zoomCrop);
                slider("Sposta ↔", -1, 1, (p.cl + p.cr) - 1, Q5qVideoEdit::pct, x -> moveCrop(x, Float.NaN));
                slider("Sposta ↕", -1, 1, (p.ct + p.cb) - 1, Q5qVideoEdit::pct, y -> moveCrop(Float.NaN, y));
                break;
            }
            case 7: {
                panel.addView(chips(new String[]{"Spenta", "Attiva"}, p.stab ? 1 : 0, k -> { p.stab = k == 1; commit(); redraw(); }));
                slider("Intensità", 0, 1, p.stabAmt, Q5qVideoEdit::pct, x -> p.stabAmt = x);
                label("Il movimento della ripresa viene misurato e levigato, i bordi si ritagliano quanto basta. In anteprima vedi il ritaglio; la correzione si applica all'esportazione.");
                break;
            }
            case 8: {
                EditText et = new EditText(a);
                et.setText(p.text); et.setHint("Scrivi un titolo..."); et.setTextColor(Color.WHITE); et.setHintTextColor(0xff8d86a0);
                et.setBackground(glass(0x22ffffff, 14)); et.setPadding(d(14), d(10), d(14), d(10));
                et.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int st, int c, int af) { }
                    @Override public void onTextChanged(CharSequence s, int st, int b, int c) { }
                    @Override public void afterTextChanged(Editable e) {
                        p.text = e.toString();
                        if (prev != null) prev.textChanged();
                        redraw();
                        main.removeCallbacks(textCommit); main.postDelayed(textCommit, 800);
                    }
                });
                panel.addView(et);
                slider("Dimensione", 0.4f, 2.5f, p.textSize, x -> Math.round(x * 100) + "%", x -> { p.textSize = x; if (prev != null) prev.textChanged(); });
                slider("Posizione", 0.05f, 0.95f, p.textY, x -> x < 0.33f ? "in alto" : x > 0.66f ? "in basso" : "centro", x -> { p.textY = x; if (prev != null) prev.textChanged(); });
                final int[] cols = {Color.WHITE, 0xff111111, 0xffffd34d, 0xffff5c7a, 0xff6ad1ff, 0xffb48cff};
                panel.addView(chips(new String[]{"Bianco", "Nero", "Giallo", "Rosa", "Azzurro", "Viola"}, -1, k -> { p.textColor = cols[k]; if (prev != null) prev.textChanged(); commit(); redraw(); }));
                panel.addView(chips(new String[]{"Per tutto il video", "Primi 3 s", "Primi 6 s"}, p.textSecs <= 0 ? 0 : p.textSecs <= 3 ? 1 : 2, k -> { p.textSecs = new float[]{0, 3, 6}[k]; commit(); }));
                break;
            }
            case 9: {
                panel.addView(chips(new String[]{"Con audio", "Senza audio"}, p.mute ? 1 : 0, k -> { p.mute = k == 1; applyPlayer(); commit(); }));
                slider("Volume", 0, 2, p.volume, x -> Math.round(x * 100) + "%", x -> { p.volume = x; applyPlayer(); });
                slider("Dissolv. inizio", 0, 3, p.fadeIn, x -> String.format(Locale.ITALY, "%.1f s", x), x -> p.fadeIn = x);
                slider("Dissolv. fine", 0, 3, p.fadeOut, x -> String.format(Locale.ITALY, "%.1f s", x), x -> p.fadeOut = x);
                label("Le dissolvenze valgono per immagine (dal e verso il nero) e audio.");
                break;
            }
        }
    }


    // M501: solo le risoluzioni che il codificatore produce davvero con queste proporzioni
    private int mMaxShort = -1;
    private int maxShort() {
        if (mMaxShort < 0) mMaxShort = Q5qVideoEngine.latoCortoMassimo(vw, vh);
        return mMaxShort;
    }
    private int[] risoluzioni() {
        int[] all = {0, 720, 1080, 1440, 2160};
        int m = maxShort();
        int n = 0; for (int r : all) if (r == 0 || r <= m) n++;
        int[] out = new int[n]; int i = 0;
        for (int r : all) if (r == 0 || r <= m) out[i++] = r;
        if (p.outShort > m) p.outShort = 0;
        return out;
    }
    private static String[] etichette(int[] rs) {
        String[] l = new String[rs.length];
        for (int i = 0; i < rs.length; i++) l[i] = rs[i] == 0 ? "Originale" : rs[i] == 2160 ? "4K" : rs[i] + "p";
        return l;
    }

    private final Runnable textCommit = this::commit;

    private String fmtX(float s) {
        if (Math.abs(s - Math.round(s)) < 0.001f) return Math.round(s) + "x";
        String t = String.format(Locale.ITALY, "%.2f", s);
        if (t.endsWith("0")) t = t.substring(0, t.length() - 1);
        return t + "x";
    }

    // ------------------------------------------------------------------ inquadratura

    private void crop(float ratio) {
        int[] dd = Q5qVideoEngine.dims(p, vw, vh, srcRot);
        float dw = dd[0], dh = dd[1];
        if (ratio <= 0) { p.cl = 0; p.ct = 0; p.cr = 1; p.cb = 1; return; }
        float cur = dw / dh, w = 1, h = 1;
        if (ratio < cur) w = ratio / cur; else h = cur / ratio;
        p.cl = (1 - w) / 2; p.cr = p.cl + w; p.ct = (1 - h) / 2; p.cb = p.ct + h;
    }

    private void zoomCrop(float z) {
        float cx = (p.cl + p.cr) / 2, cy = (p.ct + p.cb) / 2;
        float w0 = p.cr - p.cl, h0 = p.cb - p.ct;
        float m = Math.max(w0, h0);
        float w = w0 / m / z, h = h0 / m / z;
        cx = Math.max(w / 2, Math.min(1 - w / 2, cx)); cy = Math.max(h / 2, Math.min(1 - h / 2, cy));
        p.cl = cx - w / 2; p.cr = cx + w / 2; p.ct = cy - h / 2; p.cb = cy + h / 2;
    }

    private void moveCrop(float x, float y) {
        float w = p.cr - p.cl, h = p.cb - p.ct;
        if (!Float.isNaN(x)) { float cx = Math.max(w / 2, Math.min(1 - w / 2, (x + 1) / 2)); p.cl = cx - w / 2; p.cr = cx + w / 2; }
        if (!Float.isNaN(y)) { float cy = Math.max(h / 2, Math.min(1 - h / 2, (y + 1) / 2)); p.ct = cy - h / 2; p.cb = cy + h / 2; }
    }

    // ------------------------------------------------------------------ parti

    private long posUs() { return mp != null ? safePos() * 1000L : (long) (tl.play * durMs * 1000); }
    private int safePos() { try { return mp.getCurrentPosition(); } catch (Throwable t) { return 0; } }

    private void split() {
        long t = posUs();
        for (int i = 0; i < p.seg.size(); i++) {
            long[] s = p.seg.get(i);
            if (t > s[0] + 100_000 && t < s[1] - 100_000) {
                p.seg.add(i + 1, new long[]{t, s[1]});
                s[1] = t;
                selSeg = i + 1;
                commit(); tl.invalidate(); updateTime();
                performHapticFeedback(HapticFeedbackConstants.CONFIRM);
                return;
            }
        }
        Toast.makeText(a, "Porta la testina dentro una parte per dividerla", Toast.LENGTH_SHORT).show();
    }

    private void deleteSeg() {
        if (p.seg.size() <= 1) { Toast.makeText(a, "Serve almeno una parte: dividi prima il video", Toast.LENGTH_SHORT).show(); return; }
        p.seg.remove(Math.max(0, Math.min(selSeg, p.seg.size() - 1)));
        selSeg = Math.max(0, Math.min(selSeg, p.seg.size() - 1));
        commit(); tl.invalidate(); updateTime();
        performHapticFeedback(HapticFeedbackConstants.CONFIRM);
    }

    private void updateTime() {
        long out = p.outUs() / 1000;
        String f = (p.outFps > 0 ? p.outFps : Math.round(srcFps)) + " fps";
        timeTxt.setText(fmt(posUs() / 1000) + "  ·  finale " + fmt(out) + "  ·  " + p.seg.size() + (p.seg.size() == 1 ? " parte" : " parti")
                + "  ·  " + fmtX(p.speed) + "  ·  " + f);
    }

    private static String fmt(long ms) {
        long t = Math.max(0, ms) / 100;
        return String.format(Locale.ROOT, "%d:%02d,%d", t / 600, (t / 10) % 60, t % 10);
    }

    // ------------------------------------------------------------------ informazioni e lettore

    private MediaMetadataRetriever retr() throws Exception {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        if (path != null && new File(path).canRead()) r.setDataSource(path); else r.setDataSource(a, uri);
        return r;
    }

    private void readInfo() {
        MediaMetadataRetriever r = null;
        try {
            r = retr();
            vw = parse(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            vh = parse(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            srcRot = parse(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            durMs = Math.max(1, parse(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)));
            int cnt = parse(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT));
            if (cnt > 0) srcFps = Math.max(5, Math.min(480, cnt * 1000f / durMs));
        } catch (Throwable t) { Log.w(TAG, "info", t); }
        finally { if (r != null) try { r.release(); } catch (Throwable ignored) { } }
        durMs = Math.max(1, durMs);
        if (vw == 0) { vw = 1920; vh = 1080; }
    }

    private static int parse(String s) { try { return s == null ? 0 : Integer.parseInt(s.trim()); } catch (Throwable t) { return 0; } }

    private void startPlayer(Surface s) {
        main.post(() -> {
            try {
                mp = new MediaPlayer();
                if (path != null && new File(path).canRead()) mp.setDataSource(path); else mp.setDataSource(a, uri);
                mp.setSurface(s);
                mp.setOnPreparedListener(m -> {
                    applyPlayer();
                    m.seekTo(p.seg.get(0)[0] / 1000, MediaPlayer.SEEK_CLOSEST);
                    m.start(); updatePlayBtn();
                    main.post(loop);
                });
                mp.setOnCompletionListener(m -> { m.seekTo(p.seg.get(0)[0] / 1000, MediaPlayer.SEEK_CLOSEST); m.start(); });
                mp.prepareAsync();
            } catch (Throwable t) { Log.w(TAG, "lettore", t); }
        });
    }

    private void applyPlayer() {
        if (mp == null) return;
        try {
            boolean playing = mp.isPlaying();
            float sp = Math.max(0.1f, Math.min(4f, p.speed));
            mp.setPlaybackParams(new PlaybackParams().setSpeed(sp).setPitch(p.keepPitch ? 1f : Math.max(0.5f, Math.min(2f, sp))));
            if (!playing) mp.pause();
            float v = p.mute ? 0 : Math.min(1f, p.volume);
            mp.setVolume(v, v);
        } catch (Throwable t) { Log.w(TAG, "velocita'", t); }
        updatePlayBtn();
    }

    private void updatePlayBtn() {
        boolean pl = false;
        try { pl = mp != null && mp.isPlaying(); } catch (Throwable ignored) { }
        playBtn.setText(pl ? "❚❚" : "▶");
    }

    private final Runnable loop = new Runnable() {
        @Override public void run() {
            if (mp == null) return;
            try {
                long t = mp.getCurrentPosition() * 1000L;
                if (mp.isPlaying() && tl.drag == 0) {
                    int in = -1;
                    for (int i = 0; i < p.seg.size(); i++) if (t >= p.seg.get(i)[0] - 40_000 && t < p.seg.get(i)[1]) { in = i; break; }
                    if (in < 0) {
                        long nx = -1;
                        for (long[] s : p.seg) if (s[0] > t) { nx = s[0]; break; }
                        if (nx < 0) nx = p.seg.get(0)[0];
                        mp.seekTo(nx / 1000, MediaPlayer.SEEK_CLOSEST);
                    }
                }
                tl.play = t / 1000f / durMs;
                tl.invalidate();
                if (prev != null) { prev.outTime = outTimeOf(t); if (p.fadeIn > 0 || p.fadeOut > 0 || p.textSecs > 0 || p.grain > 0) prev.request(); }
                updateTime();
            } catch (Throwable ignored) { }
            main.postDelayed(this, 33);
        }
    };

    private float outTimeOf(long t) {
        double acc = 0;
        for (long[] s : p.seg) {
            if (t >= s[0] && t <= s[1]) return (float) ((acc + (t - s[0])) / p.speed / 1e6);
            if (t > s[1]) acc += s[1] - s[0];
        }
        return (float) (acc / p.speed / 1e6);
    }

    private void togglePlay() {
        if (mp == null) return;
        try { if (mp.isPlaying()) mp.pause(); else mp.start(); } catch (Throwable ignored) { }
        updatePlayBtn();
    }

    private void stopAll() {
        main.removeCallbacks(loop);
        if (mp != null) { try { mp.release(); } catch (Throwable ignored) { } mp = null; }
        if (prev != null) { prev.quit(); prev = null; }
    }

    private void redraw() { if (prev != null) prev.request(); }

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        Q5qVideoEngine e = engine; if (e != null) e.cancel = true;
        stopAll();
        tl.recycle();
    }

    // ------------------------------------------------------------------ anteprima GPU (stessi shader dell'esportazione)

    private final class Anteprima {
        final HandlerThread th = new HandlerThread("q5q-vedit-gl");
        final Handler h;
        Q5qVideoGl gl; int oes; SurfaceTexture st; Surface sf; Q5qVideoGl.Fbo fbo;
        volatile int vwW, vwH; volatile float outTime;
        final float[] tm = new float[16];
        final Q5qVideoGl.Draw dr = new Q5qVideoGl.Draw();
        volatile boolean textDirty = true, pending;
        boolean hasText, haveFrame;

        Anteprima(SurfaceTexture window, int w, int hh) {
            vwW = w; vwH = hh;
            th.start();
            h = new Handler(th.getLooper());
            h.post(() -> {
                try {
                    gl = new Q5qVideoGl(window, false);
                    gl.init();
                    oes = Q5qVideoGl.oesTexture();
                    st = new SurfaceTexture(oes);
                    st.setOnFrameAvailableListener(t -> h.post(this::frame), h);
                    sf = new Surface(st);
                    int fw = Math.min(vw, 1920), fh = Math.max(2, Math.round(fw * vh / (float) vw) & ~1);
                    fbo = new Q5qVideoGl.Fbo(fw, fh);
                    startPlayer(sf);
                } catch (Throwable e) { Log.w(TAG, "anteprima GPU", e); }
            });
        }

        void size(int w, int hh) { vwW = w; vwH = hh; request(); }
        void textChanged() { textDirty = true; }
        void request() { if (pending) return; pending = true; h.post(() -> { pending = false; draw(); }); }

        private void frame() {
            if (st == null) return;
            try { st.updateTexImage(); st.getTransformMatrix(tm); gl.oesToFbo(oes, tm, fbo); haveFrame = true; }
            catch (Throwable e) { return; }
            draw();
        }

        private void draw() {
            if (gl == null || fbo == null || !haveFrame) return;
            try {
                Q5qVideoEngine.P q = p;
                int[] dd = Q5qVideoEngine.dims(q, vw, vh, srcRot);
                float ow = dd[2], oh = dd[3];
                float k = Math.min(vwW / ow, vwH / oh);
                int w = Math.max(2, Math.round(ow * k)), hh = Math.max(2, Math.round(oh * k));
                int x = (vwW - w) / 2, y = (vwH - hh) / 2;
                float[] extra = new float[3];
                Q5qVideoEngine.colore(q, dr.cm, dr.co, extra);
                dr.vib = extra[0]; dr.vig = extra[1]; dr.grain = extra[2];
                dr.sharp = q.sharp; dr.den = q.den;
                dr.texelX = 1f / fbo.w; dr.texelY = 1f / fbo.h;
                dr.a = fbo.tex; dr.b = fbo.tex; dr.alpha = 1f; dr.mode = 0;
                float z = q.stab ? 1.04f + 0.1f * q.stabAmt : 1f;
                Q5qVideoEngine.uvMatrix(q, srcRot, 0, 0, z, dr.m);
                float total = q.outUs() / 1e6f, t = outTime, fade = 1f;
                if (q.fadeIn > 0) fade = Math.min(fade, t / q.fadeIn);
                if (q.fadeOut > 0) fade = Math.min(fade, (total - t) / q.fadeOut);
                dr.fade = Math.max(0f, Math.min(1f, fade));
                if (textDirty) {
                    textDirty = false;
                    Bitmap b = q.text == null || q.text.trim().isEmpty() ? null : Q5qVideoEngine.testo(q, Math.round(ow), Math.round(oh), dr.textRect);
                    hasText = b != null;
                    if (b != null) { gl.uploadText(b); b.recycle(); }
                }
                dr.textA = hasText && (q.textSecs <= 0 || t < q.textSecs) ? 1f : 0f;
                dr.time = (System.nanoTime() / 1_000_000 % 1000) * 0.001f;
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
                GLES30.glViewport(0, 0, vwW, vwH);
                GLES30.glClearColor(0.02f, 0.016f, 0.04f, 1f);
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
                gl.main(dr, 0, x, y, w, hh);
                gl.swap();
            } catch (Throwable e) { Log.w(TAG, "disegno", e); }
        }

        void quit() {
            h.post(() -> {
                try {
                    if (fbo != null) fbo.release();
                    if (sf != null) sf.release();
                    if (st != null) st.release();
                    if (gl != null) gl.release();
                } catch (Throwable ignored) { }
                gl = null;
                th.quitSafely();
            });
        }
    }

    // ------------------------------------------------------------------ timeline

    private final class Timeline extends View {
        final Bitmap[] frames = new Bitmap[16];
        final Paint p0 = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        final Paint shade = new Paint(), handle = new Paint(Paint.ANTI_ALIAS_FLAG), ph = new Paint(Paint.ANTI_ALIAS_FLAG),
                frame = new Paint(Paint.ANTI_ALIAS_FLAG), frameSel = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Matrix mx = new Matrix();
        final RectF rr = new RectF();
        volatile boolean dead;
        float play;
        int drag;                         // 1 inizio parte, 2 fine parte, 3 testina

        Timeline() {
            super(a);
            shade.setColor(0xb3000000);
            handle.setColor(0xffe9e1ff);
            ph.setColor(Color.WHITE);
            frame.setStyle(Paint.Style.STROKE); frame.setColor(0x99e9e1ff); frame.setStrokeWidth(d(1.5f));
            frameSel.setStyle(Paint.Style.STROKE); frameSel.setColor(0xffe9e1ff); frameSel.setStrokeWidth(d(2.5f));
        }

        void recycle() { dead = true; }

        void loadFrames() {
            new Thread(() -> {
                MediaMetadataRetriever r = null;
                try {
                    r = retr();
                    for (int i = 0; i < frames.length && !dead; i++) {
                        long t = (long) ((i + 0.5) / frames.length * durMs * 1000);
                        Bitmap b = r.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, d(80), d(80));
                        if (b == null) continue;
                        final int k = i;
                        main.post(() -> { frames[k] = b; invalidate(); });
                    }
                } catch (Throwable t) { Log.w(TAG, "fotogrammi", t); }
                finally { if (r != null) try { r.release(); } catch (Throwable ignored) { } }
            }, "q5q-vedit-frames").start();
        }

        float x0() { return d(14); }
        float x1() { return getWidth() - d(14); }
        float xOf(double us) { return (float) (x0() + (x1() - x0()) * (us / 1000.0 / durMs)); }
        long usOf(float x) { return (long) (Math.max(0, Math.min(1, (x - x0()) / (x1() - x0()))) * durMs * 1000); }

        @Override protected void onDraw(Canvas c) {
            float l = x0(), r = x1(), t = d(6), b = getHeight() - d(6);
            int n = frames.length;
            float cw = (r - l) / n;
            for (int i = 0; i < n; i++) {
                Bitmap bm = frames[i];
                if (bm == null) continue;
                float sc = Math.max(cw / bm.getWidth(), (b - t) / bm.getHeight());
                c.save();
                c.clipRect(l + i * cw, t, l + (i + 1) * cw, b);
                mx.setScale(sc, sc);
                mx.postTranslate(l + i * cw + (cw - bm.getWidth() * sc) / 2f, t + ((b - t) - bm.getHeight() * sc) / 2f);
                c.drawBitmap(bm, mx, p0);
                c.restore();
            }
            float last = l;
            for (long[] s : p.seg) { float sx = xOf(s[0]); if (sx > last) c.drawRect(last, t, sx, b, shade); last = xOf(s[1]); }
            if (last < r) c.drawRect(last, t, r, b, shade);
            for (int i = 0; i < p.seg.size(); i++) {
                long[] s = p.seg.get(i);
                rr.set(xOf(s[0]), t, xOf(s[1]), b);
                c.drawRoundRect(rr, d(6), d(6), i == selSeg ? frameSel : frame);
                if (i == selSeg) {
                    float L = rr.left, R = rr.right;
                    rr.set(L - d(11), t, L + d(2), b); c.drawRoundRect(rr, d(6), d(6), handle);
                    rr.set(R - d(2), t, R + d(11), b); c.drawRoundRect(rr, d(6), d(6), handle);
                }
            }
            float px = l + (r - l) * Math.max(0, Math.min(1, play));
            rr.set(px - d(1.5f), 0, px + d(1.5f), getHeight());
            c.drawRoundRect(rr, d(2), d(2), ph);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX();
            int si = Math.max(0, Math.min(selSeg, p.seg.size() - 1));
            long[] s = p.seg.get(si);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    float ds = Math.abs(x - xOf(s[0])), de = Math.abs(x - xOf(s[1]));
                    drag = ds < d(26) && ds <= de ? 1 : de < d(26) ? 2 : 3;
                    if (drag == 3) {
                        long u = usOf(x);
                        for (int i = 0; i < p.seg.size(); i++) if (u >= p.seg.get(i)[0] && u <= p.seg.get(i)[1]) { selSeg = i; break; }
                    }
                    getParent().requestDisallowInterceptTouchEvent(true);
                    if (mp != null) try { mp.pause(); } catch (Throwable ignored) { }
                    updatePlayBtn();
                    move(x);
                    return true;
                }
                case MotionEvent.ACTION_MOVE:
                    move(x);
                    return true;
                case MotionEvent.ACTION_UP: case MotionEvent.ACTION_CANCEL:
                    if (drag == 1 || drag == 2) commit();
                    drag = 0;
                    return true;
            }
            return true;
        }

        private void move(float x) {
            int si = Math.max(0, Math.min(selSeg, p.seg.size() - 1));
            long[] s = p.seg.get(si);
            long u = usOf(x), min = 300_000;
            long lo = si > 0 ? p.seg.get(si - 1)[1] : 0, hiB = si < p.seg.size() - 1 ? p.seg.get(si + 1)[0] : durMs * 1000;
            if (drag == 1) { s[0] = Math.max(lo, Math.min(u, s[1] - min)); seek(s[0]); }
            else if (drag == 2) { s[1] = Math.min(hiB, Math.max(u, s[0] + min)); seek(s[1]); }
            else seek(u);
            updateTime(); invalidate();
        }

        void seek(long us) {
            play = us / 1000f / durMs;
            if (mp != null) try { mp.seekTo(us / 1000, MediaPlayer.SEEK_CLOSEST); } catch (Throwable ignored) { }
        }
    }

    // ------------------------------------------------------------------ foto dal fotogramma

    private void grabFrame() {
        final long t = posUs();
        final Q5qVideoEngine.P q = p.copy();
        setBusy("Estraggo il fotogramma a piena risoluzione...", -1);
        new Thread(() -> {
            Uri out = null;
            MediaMetadataRetriever r = null;
            try {
                r = retr();
                Bitmap b = r.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST);
                if (b != null) {
                    if (q.rot != 0 || q.flip) {
                        Matrix m = new Matrix(); if (q.flip) m.postScale(-1, 1); m.postRotate(q.rot);
                        b = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
                    }
                    int cl = Math.round(q.cl * b.getWidth()), ct = Math.round(q.ct * b.getHeight());
                    int cw = Math.max(2, Math.min(b.getWidth() - cl, Math.round((q.cr - q.cl) * b.getWidth())));
                    int ch = Math.max(2, Math.min(b.getHeight() - ct, Math.round((q.cb - q.ct) * b.getHeight())));
                    if (cw < b.getWidth() || ch < b.getHeight()) b = Bitmap.createBitmap(b, cl, ct, cw, ch);
                    float[] cm = new float[16], co = new float[4], ex = new float[3];
                    Q5qVideoEngine.colore(q, cm, co, ex);
                    float[] a5 = new float[20];
                    for (int rr = 0; rr < 4; rr++) { for (int c = 0; c < 4; c++) a5[rr * 5 + c] = cm[c * 4 + rr]; a5[rr * 5 + 4] = co[rr] * 255f; }
                    Bitmap o = Bitmap.createBitmap(b.getWidth(), b.getHeight(), Bitmap.Config.ARGB_8888);
                    Paint pp = new Paint(Paint.FILTER_BITMAP_FLAG);
                    pp.setColorFilter(new android.graphics.ColorMatrixColorFilter(a5));
                    new Canvas(o).drawBitmap(b, 0, 0, pp);
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, "Q5Q_fotogramma_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date()) + ".jpg");
                    v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Q5Q");
                    v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    out = a.getContentResolver().insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
                    if (out != null) {
                        try (OutputStream os = a.getContentResolver().openOutputStream(out)) { o.compress(Bitmap.CompressFormat.JPEG, 97, os); }
                        ContentValues dn = new ContentValues(); dn.put(MediaStore.MediaColumns.IS_PENDING, 0);
                        a.getContentResolver().update(out, dn, null, null);
                    }
                }
            } catch (Throwable e) { Log.w(TAG, "fotogramma", e); out = null; }
            finally { if (r != null) try { r.release(); } catch (Throwable ignored) { } }
            final Uri fo = out;
            main.post(() -> {
                setBusy(null, 0);
                Toast.makeText(a, fo != null ? "Foto salvata in Immagini/Q5Q" : "Estrazione non riuscita", Toast.LENGTH_SHORT).show();
            });
        }, "q5q-vedit-frame").start();
    }

    // ------------------------------------------------------------------ esportazione

    private void setBusy(String t, float f) {
        busy.setVisibility(t != null ? VISIBLE : GONE);
        if (t != null) busyTxt.setText(t);
        busyBar.setVisibility(f >= 0 ? VISIBLE : INVISIBLE);
        if (f >= 0) busyBar.setProgress(Math.round(f * 1000));
    }

    private void close(Uri saved) {
        Q5qVideoEngine e = engine; if (e != null) e.cancel = true;
        stopAll();
        host.onClose(saved);
    }

    private TextView small(String t) {
        TextView l = new TextView(a);
        l.setText(t); l.setTextColor(0xffa79fb6); l.setTextSize(12.5f); l.setPadding(0, d(6), 0, 0);
        return l;
    }

    private void exportSheet() {
        if (mp != null) try { mp.pause(); } catch (Throwable ignored) { }
        updatePlayBtn();
        LinearLayout sh = new LinearLayout(a);
        sh.setOrientation(LinearLayout.VERTICAL);
        sh.setPadding(d(20), d(16), d(20), d(14));
        sh.setBackground(glass(0xf51a1624, 26));
        sh.setClickable(true);
        TextView t = new TextView(a);
        t.setText("Esporta una copia"); t.setTextColor(Color.WHITE); t.setTextSize(18);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        sh.addView(t);
        TextView est = new TextView(a);
        est.setTextColor(0xffbab1c6); est.setTextSize(13); est.setPadding(0, d(4), 0, d(6));
        Runnable upd = () -> {
            int[] dd = Q5qVideoEngine.dims(p, vw, vh, srcRot);
            int ow = dd[2], oh = dd[3];
            if (p.outShort > 0) { float k = p.outShort / (float) Math.min(ow, oh); ow = Math.round(ow * k) & ~1; oh = Math.round(oh * k) & ~1; }
            float f = p.outFps > 0 ? p.outFps : Math.round(srcFps);
            float bpp = new float[]{0.06f, 0.10f, 0.16f, 0.26f}[p.quality];
            double mb = ow * (double) oh * f * bpp * (p.outUs() / 1e6) / 8 / 1048576 + (p.mute ? 0 : p.outUs() / 1e6 * 24000 / 1048576);
            est.setText(ow + " × " + oh + "  ·  " + Math.round(f) + " fps  ·  " + "H.264" + "  ·  " + fmt(p.outUs() / 1000)
                    + "  ·  circa " + (mb < 10 ? String.format(Locale.ITALY, "%.1f", mb) : String.valueOf(Math.round(mb))) + " MB");
        };
        upd.run();
        sh.addView(est);
        final int[] rs = risoluzioni();
        int rsel = 0; for (int i = 0; i < rs.length; i++) if (rs[i] == p.outShort) rsel = i;
        sh.addView(small("Risoluzione"));
        sh.addView(chips(etichette(rs), rsel, k -> { p.outShort = rs[k]; upd.run(); }));
        final int[] fs = {0, 24, 30, 60, 120};
        int fsel = -1; for (int i = 0; i < fs.length; i++) if (fs[i] == p.outFps) fsel = i;
        sh.addView(small("Fotogrammi al secondo"));
        sh.addView(chips(new String[]{"Originale", "24", "30", "60", "120"}, fsel, k -> { p.outFps = fs[k]; upd.run(); }));
        sh.addView(small("Qualità"));
        sh.addView(chips(new String[]{"Compatta", "Bilanciata", "Alta", "Massima"}, p.quality, k -> { p.quality = k; upd.run(); }));
        FrameLayout dim = new FrameLayout(a);
        dim.setBackgroundColor(0x99000000);
        dim.setClickable(true);
        LinearLayout br = new LinearLayout(a);
        br.setGravity(Gravity.END);
        br.setPadding(0, d(10), 0, 0);
        br.addView(btn("Annulla", v -> removeView(dim), false));
        TextView go = btn("Esporta", v -> { removeView(dim); commit(); export(); }, true);
        LinearLayout.LayoutParams gl = new LinearLayout.LayoutParams(-2, -2); gl.leftMargin = d(8);
        br.addView(go, gl);
        sh.addView(br);
        LayoutParams sl = new LayoutParams(-1, -2, Gravity.CENTER);
        sl.leftMargin = d(14); sl.rightMargin = d(14);
        dim.addView(sh, sl);
        dim.setOnClickListener(v -> removeView(dim));
        addView(dim, new LayoutParams(-1, -1));
    }

    private void export() {
        final Q5qVideoEngine.P q = p.copy();
        final Q5qVideoEngine e = new Q5qVideoEngine();
        engine = e;
        if (mp != null) try { mp.pause(); } catch (Throwable ignored) { }
        setBusy("Preparazione...", 0);
        new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
            Uri dst = null; String msg;
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, "Q5Q_video_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date()) + ".mp4");
                v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/Q5Q");
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                dst = a.getContentResolver().insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
                if (dst == null) throw new IllegalStateException("impossibile creare il file");
                String info;
                final long[] last = {0};
                try (ParcelFileDescriptor pfd = a.getContentResolver().openFileDescriptor(dst, "rw")) {
                    info = e.export(a, uri, path, q, pfd.getFileDescriptor(), (fase, f) -> {
                        long now = System.currentTimeMillis();
                        if (now - last[0] < 120 && f < 1f) return;
                        last[0] = now;
                        main.post(() -> setBusy(fase + "  " + Math.round(f * 100) + "%", f));
                    });
                }
                ContentValues dn = new ContentValues(); dn.put(MediaStore.MediaColumns.IS_PENDING, 0);
                a.getContentResolver().update(dst, dn, null, null);
                msg = "Video salvato in Film/Q5Q · " + info;
                Log.i(TAG, msg);
            } catch (Throwable t) {
                Log.w(TAG, "esporta", t);
                if (dst != null) try { a.getContentResolver().delete(dst, null, null); } catch (Throwable ignored) { }
                dst = null;
                msg = e.cancel ? "Esportazione annullata" : "Esportazione non riuscita: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
            }
            engine = null;
            final Uri fd = dst; final String fm = msg;
            main.post(() -> {
                setBusy(null, 0);
                Toast.makeText(a, fm, Toast.LENGTH_LONG).show();
                if (fd != null) close(fd);
            });
        }, "q5q-vedit-export").start();
    }
}
