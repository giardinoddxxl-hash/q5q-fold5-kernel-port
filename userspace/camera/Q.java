package q5q.cam;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CaptureRequest;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Q5Q M492 - Fold Camera Pro: regolazioni in tempo reale dentro la Fotocamera Samsung.
 *  - Dettagli 0-200% (forza di nitidezza del processore d'immagine Qualcomm, 100% = come di fabbrica)
 *  - Profondita' 0-200% (moltiplica la sfocatura dello sfondo scelta in Ritratto)
 *  - Messa a fuoco manuale su qualunque obiettivo con autofocus, in qualunque modalita'
 *  - JPEG sempre alla qualita' massima
 * Ogni richiesta alla fotocamera passa da build(); l'anteprima viene ripresentata subito a ogni modifica.
 */
public final class Q {
    private static final String T = "Q5QCam";
    static volatile int dett = 100, prof = 100, fuoco = -1;   // fuoco: -1 automatico, 0..100 (0 = infinito)
    // M495: esposizione. ev in passi da 1/6 EV (-12..12); iso e tempo: -1 automatico, altrimenti indice nelle tabelle
    static volatile int ev = 0, iso = -1, tempo = -1;
    static volatile boolean griglia = false, livella = false;
    static final int[] ISO = { 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200 };
    static final long[] TEMPO = { 125000L, 250000L, 500000L, 1000000L, 2000000L, 4000000L, 8000000L, 16666667L, 33333333L, 66666667L, 125000000L, 250000000L };
    static final String[] TEMPO_T = { "1/8000", "1/4000", "1/2000", "1/1000", "1/500", "1/250", "1/125", "1/60", "1/30", "1/15", "1/8", "1/4" };

    private static CaptureRequest.Key<Integer> kSharp, kBokeh;
    private static boolean chiavi;
    private static final Map<CaptureRequest, CaptureRequest.Builder> origine = new WeakHashMap<>();
    // superfici di ogni builder (l'app le toglie dopo build(): servono per ripresentare l'anteprima)
    private static final Map<CaptureRequest.Builder, java.util.Set<android.view.Surface>> bersagli = new WeakHashMap<>();
    private static final Map<CaptureRequest, java.util.Set<android.view.Surface>> bersagliReq = new WeakHashMap<>();

    public static void addTarget(CaptureRequest.Builder b, android.view.Surface s) {
        b.addTarget(s);
        synchronized (origine) { java.util.Set<android.view.Surface> t = bersagli.get(b); if (t == null) { t = new java.util.HashSet<>(); bersagli.put(b, t); } t.add(s); }
    }

    public static void removeTarget(CaptureRequest.Builder b, android.view.Surface s) {
        b.removeTarget(s);
        synchronized (origine) { java.util.Set<android.view.Surface> t = bersagli.get(b); if (t != null) t.remove(s); }
    }

    // ultima anteprima ripetuta inviata dall'app
    private static WeakReference<CameraCaptureSession> sess;
    private static List<CaptureRequest> ultime;
    private static CameraCaptureSession.CaptureCallback cbUlt;
    private static Handler hUlt;

    private static void preparaChiavi() {
        if (chiavi) return;
        chiavi = true;
        try { kSharp = new CaptureRequest.Key<>("org.codeaurora.qcamera3.sharpness.strength", Integer.class); } catch (Throwable t) { }
        try { kBokeh = new CaptureRequest.Key<>("samsung.android.control.bokehBlurStrength", Integer.class); } catch (Throwable t) { }
    }

    // valori originali dell'app per ogni chiave che tocchiamo: tornando a 100% / Auto si rimettono
    private static final Map<CaptureRequest.Builder, Map<CaptureRequest.Key<?>, Object>> orig = new WeakHashMap<>();
    private static final Object NULLO = new Object();

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <V> void metti(CaptureRequest.Builder b, CaptureRequest.Key<V> k, V v) {
        try {
            synchronized (orig) {
                Map<CaptureRequest.Key<?>, Object> m = orig.get(b);
                if (m == null) { m = new java.util.HashMap<>(); orig.put(b, m); }
                if (!m.containsKey(k)) { Object o = b.get(k); m.put(k, o == null ? NULLO : o); }
            }
            b.set(k, v);
        } catch (Throwable t) { }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void rimetti(CaptureRequest.Builder b, CaptureRequest.Key k) {
        try {
            Object o;
            synchronized (orig) { Map<CaptureRequest.Key<?>, Object> m = orig.get(b); if (m == null || !m.containsKey(k)) return; o = m.remove(k); }
            b.set(k, o == NULLO ? null : o);
        } catch (Throwable t) { }
    }

    private static void applica(CaptureRequest.Builder b) {
        preparaChiavi();
        try { b.set(CaptureRequest.JPEG_QUALITY, (byte) 100); } catch (Throwable t) { }
        // dettagli
        if (dett != 100 && kSharp != null) {
            int s = dett <= 100 ? Math.round(2f * dett / 100f) : 2 + Math.round(4f * (dett - 100) / 100f);
            metti(b, kSharp, Math.max(0, Math.min(6, s)));
            if (dett == 0) metti(b, CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF);
            else if (dett > 100) metti(b, CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY);
            else rimetti(b, CaptureRequest.EDGE_MODE);
        } else { if (kSharp != null) rimetti(b, kSharp); rimetti(b, CaptureRequest.EDGE_MODE); }
        // profondita': si scala il valore scelto dall'app (che puo' cambiarlo in ogni momento)
        if (kBokeh != null) {
            try {
                Integer appV;
                synchronized (orig) { Map<CaptureRequest.Key<?>, Object> m = orig.get(b); Object o = m != null ? m.get(kBokeh) : null; appV = (o instanceof Integer) ? (Integer) o : null; }
                Integer cur = b.get(kBokeh);
                // se l'app ha scritto un valore nuovo dopo il nostro, quello e' il suo valore
                if (appV == null || (cur != null && !cur.equals(scalato(appV)))) appV = cur;
                if (prof != 100 && appV != null && appV > 0) {
                    synchronized (orig) { Map<CaptureRequest.Key<?>, Object> m = orig.get(b); if (m == null) { m = new java.util.HashMap<>(); orig.put(b, m); } m.put(kBokeh, appV); }
                    b.set(kBokeh, scalato(appV));
                } else if (appV != null) { rimetti(b, kBokeh); }
            } catch (Throwable t) { }
        }
        // esposizione: compensazione con l'automatico, oppure ISO/tempo manuali
        if (iso >= 0 || tempo >= 0) {
            long t = TEMPO[tempo >= 0 ? tempo : 7];
            metti(b, CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            metti(b, CaptureRequest.SENSOR_SENSITIVITY, ISO[iso >= 0 ? iso : 6]);
            metti(b, CaptureRequest.SENSOR_EXPOSURE_TIME, t);
            metti(b, CaptureRequest.SENSOR_FRAME_DURATION, Math.max(t, 33333333L));
            rimetti(b, CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION);
        } else {
            rimetti(b, CaptureRequest.CONTROL_AE_MODE); rimetti(b, CaptureRequest.SENSOR_SENSITIVITY);
            rimetti(b, CaptureRequest.SENSOR_EXPOSURE_TIME); rimetti(b, CaptureRequest.SENSOR_FRAME_DURATION);
            if (ev != 0) metti(b, CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev);
            else rimetti(b, CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION);
        }
        // messa a fuoco manuale
        if (fuoco >= 0) {
            metti(b, CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            try { b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE); } catch (Throwable t) { }
            metti(b, CaptureRequest.LENS_FOCUS_DISTANCE, 10f * fuoco / 100f);   // diottrie: 0 = infinito
        } else {
            rimetti(b, CaptureRequest.CONTROL_AF_MODE); rimetti(b, CaptureRequest.LENS_FOCUS_DISTANCE);
        }
    }

    private static int scalato(int v) { return Math.max(0, Math.round(v * prof / 100f)); }

    /** sostituisce Builder.build() in tutta l'app */
    public static CaptureRequest build(CaptureRequest.Builder b) {
        applica(b);
        CaptureRequest r = b.build();
        synchronized (origine) {
            origine.put(r, b);
            java.util.Set<android.view.Surface> t = bersagli.get(b);
            if (t != null) bersagliReq.put(r, new java.util.HashSet<>(t));
        }
        return r;
    }

    public static int setRepeatingBurst(CameraCaptureSession s, List<CaptureRequest> l,
                                        CameraCaptureSession.CaptureCallback cb, Handler h) throws android.hardware.camera2.CameraAccessException {
        int id = s.setRepeatingBurst(l, cb, h);
        synchronized (origine) { sess = new WeakReference<>(s); ultime = new ArrayList<>(l); cbUlt = cb; hUlt = h; }
        return id;
    }

    public static int setRepeatingRequest(CameraCaptureSession s, CaptureRequest r,
                                          CameraCaptureSession.CaptureCallback cb, Handler h) throws android.hardware.camera2.CameraAccessException {
        int id = s.setRepeatingRequest(r, cb, h);
        synchronized (origine) { sess = new WeakReference<>(s); ultime = new ArrayList<>(); ultime.add(r); cbUlt = cb; hUlt = h; }
        return id;
    }

    /** ripresenta l'anteprima con i valori nuovi (tempo reale) */
    private static void ripresenta() {
        Runnable r = () -> {
            try {
                CameraCaptureSession s; List<CaptureRequest> l; CameraCaptureSession.CaptureCallback cb; Handler h;
                synchronized (origine) { s = sess != null ? sess.get() : null; l = ultime; cb = cbUlt; h = hUlt; }
                if (s == null || l == null || l.isEmpty()) return;
                List<CaptureRequest> nuove = new ArrayList<>();
                for (CaptureRequest q : l) {
                    CaptureRequest.Builder b; java.util.Set<android.view.Surface> tq, ora;
                    synchronized (origine) { b = origine.get(q); tq = bersagliReq.get(q); ora = bersagli.get(b); }
                    if (b == null || tq == null || tq.isEmpty()) return;
                    java.util.List<android.view.Surface> aggiunte = new java.util.ArrayList<>();
                    for (android.view.Surface sf : tq) if (ora == null || !ora.contains(sf)) { b.addTarget(sf); aggiunte.add(sf); }
                    java.util.List<android.view.Surface> tolte = new java.util.ArrayList<>();
                    if (ora != null) for (android.view.Surface sf : ora) if (!tq.contains(sf)) { b.removeTarget(sf); tolte.add(sf); }
                    applica(b);
                    CaptureRequest n;
                    try { n = b.build(); }
                    finally { for (android.view.Surface sf : aggiunte) b.removeTarget(sf); for (android.view.Surface sf : tolte) b.addTarget(sf); }
                    synchronized (origine) { origine.put(n, b); bersagliReq.put(n, new java.util.HashSet<>(tq)); }
                    nuove.add(n);
                }
                s.setRepeatingBurst(nuove, cb, h);
                synchronized (origine) { ultime = nuove; }
            } catch (Throwable t) { Log.w(T, "ripresenta: " + t); }
        };
        Handler h; synchronized (origine) { h = hUlt; }
        if (h != null) h.post(r); else r.run();
    }

    // ------------------------------------------------------------------ interfaccia

    private static SharedPreferences prefs;

    private static Context appCtx;

    /** M499: il tasto anteprima apre direttamente la Galleria Q5Q (senza passare dal collegamento gallery3d) */
    public static android.content.Intent galleria(android.content.Intent i, String pkg, String cls) {
        try {
            if ("com.sec.android.gallery3d".equals(pkg) && cls != null && cls.endsWith(".ImageQuickViewActivity")
                    && appCtx != null && !new java.io.File("/data/misc/q5q/camgal499.off").exists()) {
                android.content.ComponentName cn = new android.content.ComponentName("org.q5q.gallery", "org.q5q.gallery.Q5qGalleryActivity");
                android.content.Intent t = new android.content.Intent().setComponent(cn);
                if (appCtx.getPackageManager().resolveActivity(t, 0) != null) {
                    i.setComponent(cn);
                    i.putExtra("from-Camera", true);
                    i.addFlags(android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION);
                    return i;
                }
            }
        } catch (Throwable t) { Log.w(T, "galleria: " + t); }
        return i.setClassName(pkg, cls);
    }

    public static void attach(Activity a) {
        try {
            if (appCtx == null) appCtx = a.getApplicationContext();
            if (prefs == null) {
                prefs = a.getSharedPreferences("q5q_camera_pro", Context.MODE_PRIVATE);
                dett = prefs.getInt("dett", 100); prof = prefs.getInt("prof", 100); fuoco = -1;
                ev = prefs.getInt("ev", 0); iso = -1; tempo = -1;
                griglia = prefs.getBoolean("griglia", false); livella = prefs.getBoolean("livella", false);
            }
            ViewGroup dec = (ViewGroup) a.getWindow().getDecorView();
            new Handler(Looper.getMainLooper()).postDelayed(() -> Striscia.attach(a), 700);   // M500: ultime foto a lato
            if (dec.findViewWithTag("q5q_pro") != null) return;
            new Handler(Looper.getMainLooper()).postDelayed(() -> monta(a, dec, false), 600);
        } catch (Throwable t) { Log.w(T, "attach: " + t); }
    }

    private static int dp(Context c, float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    private static GradientDrawable fondo(Context c, int col, float r) {
        GradientDrawable g = new GradientDrawable(); g.setColor(col); g.setCornerRadius(dp(c, r)); return g;
    }

    private static void monta(Activity a, ViewGroup dec, boolean aperto) {
        if (dec.findViewWithTag("q5q_pro") != null) return;
        View vecchio = dec.findViewWithTag("q5q_sov"); if (vecchio != null) dec.removeView(vecchio);
        Context c = a;
        FrameLayout radice = new FrameLayout(c);
        radice.setTag("q5q_pro");
        radice.setClipChildren(false);

        TextView pill = new TextView(c);
        pill.setText("PRO");
        pill.setTextColor(Color.WHITE);
        pill.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        pill.setTextSize(12);
        pill.setLetterSpacing(0.12f);
        pill.setGravity(Gravity.CENTER);
        pill.setBackground(fondo(c, 0x66000000, 14));
        pill.setPadding(dp(c, 12), dp(c, 6), dp(c, 12), dp(c, 6));
        aggiornaPill(pill);

        // contenitore con sfondo + contenuto scorrevole (lo schermo esterno e' stretto)
        // altezza massima: dal bordo del pannello fino a 16 dp dal fondo, su qualunque schermo e orientamento
        final int maxH = Math.max(dp(a, 160), a.getWindow().getDecorView().getHeight() - dp(a, 96) - dp(a, 16));
        LinearLayout pan = new LinearLayout(c);
        pan.setOrientation(LinearLayout.VERTICAL);
        pan.setBackground(fondo(c, 0xD9121418, 22));
        pan.setVisibility(View.GONE);
        pan.setElevation(dp(c, 8));
        pan.setOnTouchListener((v, e) -> true);   // il tocco sul pannello non mette a fuoco la scena
        android.widget.ScrollView sc = new android.widget.ScrollView(c) {
            @Override protected void onMeasure(int w, int h) {
                super.onMeasure(w, maxH > 0 ? View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST) : h);
            }
        };
        sc.setVerticalScrollBarEnabled(false);
        LinearLayout cont = new LinearLayout(c);
        cont.setOrientation(LinearLayout.VERTICAL);
        cont.setPadding(dp(c, 18), dp(c, 14), dp(c, 18), dp(c, 12));
        sc.addView(cont);
        pan.addView(sc);

        TextView tit = new TextView(c);
        tit.setText("Fold Camera Pro");
        tit.setTextColor(Color.WHITE); tit.setTextSize(15);
        tit.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        cont.addView(tit);

        Sovrapposto sov = new Sovrapposto(c);
        sezione(c, cont, "Immagine");
        cursore(c, cont, "Dettagli", 0, 200, dett, v -> v + "%", v -> { dett = v; salva("dett", v); aggiornaPill(pill); ripresenta(); });
        cursore(c, cont, "Profondità ritratto", 0, 200, prof, v -> v + "%", v -> { prof = v; salva("prof", v); aggiornaPill(pill); ripresenta(); });
        sezione(c, cont, "Esposizione");
        cursore(c, cont, "Compensazione", -12, 12, ev,
                v -> v == 0 ? "0 EV" : String.format(java.util.Locale.ITALY, "%+.1f EV", v / 6f),
                v -> { ev = v; salva("ev", v); aggiornaPill(pill); ripresenta(); });
        cursore(c, cont, "ISO", -1, ISO.length - 1, iso, v -> v < 0 ? "Auto" : String.valueOf(ISO[v]),
                v -> { iso = v; aggiornaPill(pill); ripresenta(); });
        cursore(c, cont, "Tempo di scatto", -1, TEMPO.length - 1, tempo, v -> v < 0 ? "Auto" : TEMPO_T[v] + " s",
                v -> { tempo = v; aggiornaPill(pill); ripresenta(); });
        sezione(c, cont, "Messa a fuoco");
        cursore(c, cont, "Distanza", -1, 100, fuoco,
                v -> v < 0 ? "Auto" : (v == 0 ? "∞" : (v >= 95 ? "Macro" : v + "%")),
                v -> { fuoco = v; aggiornaPill(pill); ripresenta(); });
        sezione(c, cont, "Composizione");
        LinearLayout tog = new LinearLayout(c); tog.setOrientation(LinearLayout.HORIZONTAL);
        tog.addView(chip(c, "Griglia", griglia, on -> { griglia = on; prefs.edit().putBoolean("griglia", on).apply(); sov.aggiorna(); }));
        tog.addView(chip(c, "Livella", livella, on -> { livella = on; prefs.edit().putBoolean("livella", on).apply(); sov.aggiorna(); }));
        tog.addView(chip(c, "Ultime foto", Striscia.attiva(c), on -> Striscia.imposta(a, on)));
        cont.addView(tog);
        sezione(c, cont, "Preset (tocca per usare, tieni premuto per salvare)");
        LinearLayout pre = new LinearLayout(c); pre.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 1; i <= 3; i++) {
            final String k = "preset" + i;
            TextView p = chipTesto(c, "P" + i, prefs.contains(k));
            p.setOnClickListener(v -> {
                String val = prefs.getString(k, null);
                if (val == null) { avviso(c, "P" + k.charAt(6) + " vuoto: tienilo premuto per salvare"); return; }
                String[] x = val.split(",");
                try { dett = Integer.parseInt(x[0]); prof = Integer.parseInt(x[1]); ev = Integer.parseInt(x[2]);
                      iso = Integer.parseInt(x[3]); tempo = Integer.parseInt(x[4]); fuoco = Integer.parseInt(x[5]); } catch (Throwable t) { return; }
                salva("dett", dett); salva("prof", prof); salva("ev", ev);
                radice.removeAllViews(); dec.removeView(radice); monta(a, dec, true); ripresenta();
            });
            p.setOnLongClickListener(v -> {
                prefs.edit().putString(k, dett + "," + prof + "," + ev + "," + iso + "," + tempo + "," + fuoco).apply();
                ((TextView) v).setTextColor(Color.WHITE); avviso(c, "Salvato in P" + k.charAt(6)); return true;
            });
            pre.addView(p);
        }
        cont.addView(pre);

        TextView reset = new TextView(c);
        reset.setText("Ripristina tutto");
        reset.setTextColor(0xFF8AB4FF); reset.setTextSize(13);
        reset.setPadding(0, dp(c, 12), 0, dp(c, 2));
        reset.setOnClickListener(v -> {
            dett = 100; prof = 100; fuoco = -1; ev = 0; iso = -1; tempo = -1; salva("dett", 100); salva("prof", 100); salva("ev", 0);
            radice.removeAllViews(); dec.removeView(radice); monta(a, dec, true); ripresenta();
        });
        cont.addView(reset);

        pill.setOnClickListener(v -> {
            boolean apri = pan.getVisibility() != View.VISIBLE;
            pan.setVisibility(apri ? View.VISIBLE : View.GONE);
            pan.setAlpha(apri ? 0f : 1f);
            if (apri) pan.animate().alpha(1f).setDuration(140).start();
        });

        // PRO al centro in alto: non copre le icone di flash/risoluzione in nessun orientamento
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = dp(c, 56);
        radice.addView(pill, lp);
        FrameLayout.LayoutParams lp2 = new FrameLayout.LayoutParams(dp(c, 300), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp2.topMargin = dp(c, 96);
        radice.addView(pan, lp2);
        if (aperto) pan.setVisibility(View.VISIBLE);
        dec.addView(sov, 0 < dec.getChildCount() ? dec.getChildCount() : 0, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        dec.addView(radice, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }


    private static void sezione(Context c, LinearLayout pan, String t) {
        TextView v = new TextView(c); v.setText(t.toUpperCase(java.util.Locale.ITALY));
        v.setTextColor(0x99FFFFFF); v.setTextSize(10); v.setLetterSpacing(0.1f);
        v.setPadding(0, dp(c, 14), 0, 0); pan.addView(v);
    }

    interface Bool { void on(boolean b); }

    private static TextView chipTesto(Context c, String t, boolean attivo) {
        TextView v = new TextView(c); v.setText(t); v.setTextSize(13); v.setGravity(Gravity.CENTER);
        v.setTextColor(attivo ? Color.WHITE : 0x88FFFFFF);
        v.setBackground(fondo(c, 0x33FFFFFF, 16));
        v.setPadding(dp(c, 14), dp(c, 7), dp(c, 14), dp(c, 7));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(c, 8); lp.topMargin = dp(c, 8); v.setLayoutParams(lp);
        return v;
    }

    private static TextView chip(Context c, String t, boolean on, Bool su) {
        TextView v = chipTesto(c, t, true);
        final boolean[] st = { on };
        Runnable stile = () -> { v.setBackground(fondo(c, st[0] ? 0xFF3D7BFF : 0x33FFFFFF, 16)); };
        stile.run();
        v.setOnClickListener(x -> { st[0] = !st[0]; stile.run(); su.on(st[0]); });
        return v;
    }

    private static void avviso(Context c, String t) { android.widget.Toast.makeText(c, t, android.widget.Toast.LENGTH_SHORT).show(); }

    /** griglia dei terzi e livella sopra l'anteprima (non intercetta i tocchi) */
    static final class Sovrapposto extends View implements android.hardware.SensorEventListener {
        private final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private float rollio; private boolean ascolta;
        Sovrapposto(Context c) { super(c); setTag("q5q_sov"); setWillNotDraw(false); setClickable(false); setFocusable(false); }
        @Override public boolean onTouchEvent(MotionEvent e) { return false; }
        void aggiorna() { senso(livella && isAttachedToWindow()); invalidate(); }
        private void senso(boolean on) {
            android.hardware.SensorManager sm = (android.hardware.SensorManager) getContext().getSystemService(Context.SENSOR_SERVICE);
            if (sm == null) return;
            if (on && !ascolta) {
                android.hardware.Sensor g = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GRAVITY);
                if (g == null) g = sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER);
                if (g != null) ascolta = sm.registerListener(this, g, android.hardware.SensorManager.SENSOR_DELAY_UI);
            } else if (!on && ascolta) { sm.unregisterListener(this); ascolta = false; }
        }
        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); senso(livella); }
        @Override protected void onDetachedFromWindow() { senso(false); super.onDetachedFromWindow(); }
        @Override protected void onWindowVisibilityChanged(int v) { super.onWindowVisibilityChanged(v); senso(livella && v == VISIBLE); }
        @Override public void onSensorChanged(android.hardware.SensorEvent e) {
            int rot = getDisplay() != null ? getDisplay().getRotation() : 0;
            float x = e.values[0], y = e.values[1];
            float ang = (float) Math.toDegrees(Math.atan2(x, y));            // 0 = telefono dritto in verticale
            ang -= rot * 90f;
            while (ang > 45f) ang -= 90f; while (ang < -45f) ang += 90f;      // vale anche in orizzontale
            if (Math.abs(ang - rollio) > 0.2f) { rollio = ang; invalidate(); }
        }
        @Override public void onAccuracyChanged(android.hardware.Sensor s, int a) { }
        @Override protected void onDraw(android.graphics.Canvas cv) {
            int w = getWidth(), h = getHeight();
            if (griglia) {
                p.setColor(0x66FFFFFF); p.setStrokeWidth(Math.max(1f, getResources().getDisplayMetrics().density));
                for (int i = 1; i < 3; i++) { cv.drawLine(w * i / 3f, 0, w * i / 3f, h, p); cv.drawLine(0, h * i / 3f, w, h * i / 3f, p); }
            }
            if (livella) {
                boolean dritto = Math.abs(rollio) < 1.0f;
                float d = getResources().getDisplayMetrics().density, L = Math.min(w, h) * 0.18f, cx = w / 2f, cy = h / 2f;
                p.setStrokeWidth(2.5f * d); p.setColor(dritto ? 0xFF4CD964 : 0xCCFFFFFF);
                cv.save(); cv.rotate(-rollio, cx, cy); cv.drawLine(cx - L, cy, cx - L * 0.25f, cy, p); cv.drawLine(cx + L * 0.25f, cy, cx + L, cy, p); cv.restore();
                p.setColor(0x88FFFFFF); p.setStrokeWidth(1.2f * d);
                cv.drawLine(cx - L * 1.15f, cy, cx - L * 1.05f, cy, p); cv.drawLine(cx + L * 1.05f, cy, cx + L * 1.15f, cy, p);
            }
        }
    }

    private static void aggiornaPill(TextView p) {
        boolean mod = dett != 100 || prof != 100 || fuoco >= 0 || ev != 0 || iso >= 0 || tempo >= 0;
        p.setTextColor(mod ? 0xFFFFD54F : Color.WHITE);
    }

    private static void salva(String k, int v) { if (prefs != null) prefs.edit().putInt(k, v).apply(); }

    interface Fmt { String f(int v); }
    interface Su { void on(int v); }

    private static void cursore(Context c, LinearLayout pan, String nome, int min, int max, int val, Fmt fmt, Su su) {
        LinearLayout riga = new LinearLayout(c);
        riga.setOrientation(LinearLayout.HORIZONTAL);
        riga.setPadding(0, dp(c, 10), 0, 0);
        TextView n = new TextView(c); n.setText(nome); n.setTextColor(0xCCFFFFFF); n.setTextSize(13);
        TextView v = new TextView(c); v.setText(fmt.f(val)); v.setTextColor(Color.WHITE); v.setTextSize(13);
        v.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD)); v.setGravity(Gravity.END);
        riga.addView(n, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        riga.addView(v);
        pan.addView(riga);
        SeekBar sb = new SeekBar(c);
        sb.setMax(max - min); sb.setProgress(val - min);
        sb.setPadding(dp(c, 4), dp(c, 6), dp(c, 4), dp(c, 2));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            int ult = val; long tUlt;
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                int x = p + min;
                // aggancio morbido al valore di fabbrica
                if (max == 200 && Math.abs(x - 100) <= 3) x = 100;
                v.setText(fmt.f(x));
                long t = android.os.SystemClock.uptimeMillis();
                if (x != ult && t - tUlt > 33) { ult = x; tUlt = t; su.on(x); }
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) {
                int x = s.getProgress() + min; if (max == 200 && Math.abs(x - 100) <= 3) x = 100;
                if (x != ult) { ult = x; su.on(x); }
            }
        });
        pan.addView(sb, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }
}
