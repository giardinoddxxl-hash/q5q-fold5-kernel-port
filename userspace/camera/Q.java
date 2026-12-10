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

    public static void attach(Activity a) {
        try {
            if (prefs == null) {
                prefs = a.getSharedPreferences("q5q_camera_pro", Context.MODE_PRIVATE);
                dett = prefs.getInt("dett", 100); prof = prefs.getInt("prof", 100); fuoco = -1;
            }
            ViewGroup dec = (ViewGroup) a.getWindow().getDecorView();
            if (dec.findViewWithTag("q5q_pro") != null) return;
            new Handler(Looper.getMainLooper()).postDelayed(() -> monta(a, dec), 600);
        } catch (Throwable t) { Log.w(T, "attach: " + t); }
    }

    private static int dp(Context c, float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    private static GradientDrawable fondo(Context c, int col, float r) {
        GradientDrawable g = new GradientDrawable(); g.setColor(col); g.setCornerRadius(dp(c, r)); return g;
    }

    private static void monta(Activity a, ViewGroup dec) {
        if (dec.findViewWithTag("q5q_pro") != null) return;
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

        LinearLayout pan = new LinearLayout(c);
        pan.setOrientation(LinearLayout.VERTICAL);
        pan.setBackground(fondo(c, 0xD9121418, 22));
        pan.setPadding(dp(c, 18), dp(c, 14), dp(c, 18), dp(c, 12));
        pan.setVisibility(View.GONE);
        pan.setElevation(dp(c, 8));
        pan.setOnTouchListener((v, e) -> true);   // il tocco sul pannello non mette a fuoco la scena

        TextView tit = new TextView(c);
        tit.setText("Fold Camera Pro");
        tit.setTextColor(Color.WHITE); tit.setTextSize(15);
        tit.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        pan.addView(tit);

        cursore(c, pan, "Dettagli", 0, 200, dett, v -> v + "%", v -> { dett = v; salva("dett", v); aggiornaPill(pill); ripresenta(); });
        cursore(c, pan, "Profondità ritratto", 0, 200, prof, v -> v + "%", v -> { prof = v; salva("prof", v); aggiornaPill(pill); ripresenta(); });
        cursore(c, pan, "Messa a fuoco", -1, 100, fuoco,
                v -> v < 0 ? "Auto" : (v == 0 ? "∞" : (v >= 95 ? "Macro" : v + "%")),
                v -> { fuoco = v; aggiornaPill(pill); ripresenta(); });

        TextView reset = new TextView(c);
        reset.setText("Ripristina");
        reset.setTextColor(0xFF8AB4FF); reset.setTextSize(13);
        reset.setPadding(0, dp(c, 8), 0, dp(c, 2));
        reset.setOnClickListener(v -> {
            dett = 100; prof = 100; fuoco = -1; salva("dett", 100); salva("prof", 100);
            radice.removeAllViews(); dec.removeView(radice); monta(a, dec); ripresenta();
        });
        pan.addView(reset);

        pill.setOnClickListener(v -> {
            boolean apri = pan.getVisibility() != View.VISIBLE;
            pan.setVisibility(apri ? View.VISIBLE : View.GONE);
            pan.setAlpha(apri ? 0f : 1f);
            if (apri) pan.animate().alpha(1f).setDuration(140).start();
        });

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        lp.leftMargin = dp(c, 16); lp.topMargin = dp(c, 64);
        radice.addView(pill, lp);
        FrameLayout.LayoutParams lp2 = new FrameLayout.LayoutParams(dp(c, 300), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        lp2.leftMargin = dp(c, 16); lp2.topMargin = dp(c, 104);
        radice.addView(pan, lp2);

        dec.addView(radice, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private static void aggiornaPill(TextView p) {
        boolean mod = dett != 100 || prof != 100 || fuoco >= 0;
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
