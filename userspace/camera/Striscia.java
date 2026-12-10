package q5q.cam;

import android.app.Activity;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Size;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Fold OS M500: a Fold aperto, accanto al mirino, le ultime foto e video scattati. Si aggiornano da soli appena
 * la fotocamera salva. Toccandone uno si apre un visore dentro la fotocamera (la fotocamera resta aperta):
 * pizzico e doppio tocco per ingrandire, scorri per le altre, giu' o Indietro per tornare a scattare,
 * "Apri in Galleria" per tutti gli strumenti. Si spegne dal pannello PRO ("Ultime foto").
 */
public final class Striscia {
    private static final String T = "Q5QStriscia", TAG = "q5q_striscia", TAGV = "q5q_visore";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int N = 6;

    static final class Voce { long id; Uri uri; String path; boolean video; Bitmap thumb; }

    private static int dp(Context c, float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    private static GradientDrawable vetro(Context c, int col, float r) {
        GradientDrawable g = new GradientDrawable(); g.setColor(col); g.setCornerRadius(dp(c, r));
        g.setStroke(Math.max(1, dp(c, 0.8f)), 0x33ffffff); return g;
    }

    public static boolean attiva(Context c) {
        return c.getSharedPreferences("q5q_camera_pro", Context.MODE_PRIVATE).getBoolean("striscia", true);
    }

    public static void imposta(Activity a, boolean on) {
        a.getSharedPreferences("q5q_camera_pro", Context.MODE_PRIVATE).edit().putBoolean("striscia", on).apply();
        attach(a);
    }

    public static void attach(Activity a) {
        try {
            ViewGroup dec = (ViewGroup) a.getWindow().getDecorView();
            View old = dec.findViewWithTag(TAG);
            boolean aperto = a.getResources().getConfiguration().smallestScreenWidthDp >= 600;
            if (!aperto || !attiva(a)) { if (old != null) dec.removeView(old); return; }
            if (old instanceof Barra) { ((Barra) old).ricarica(); return; }
            Barra b = new Barra(a);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.CENTER_VERTICAL);
            lp.rightMargin = dp(a, 112);
            dec.addView(b, lp);
        } catch (Throwable t) { Log.w(T, "attach: " + t); }
    }

    /** colonna di miniature di vetro */
    static final class Barra extends LinearLayout {
        final Activity a;
        final List<Voce> voci = new ArrayList<>();
        final ContentObserver obs;
        Barra(Activity act) {
            super(act);
            a = act;
            setTag(TAG);
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            setPadding(dp(a, 6), dp(a, 6), dp(a, 6), dp(a, 6));
            setBackground(vetro(a, 0x59101018, 18));
            setElevation(dp(a, 4));
            obs = new ContentObserver(MAIN) {
                @Override public void onChange(boolean self) { MAIN.removeCallbacks(rr); MAIN.postDelayed(rr, 350); }
            };
        }
        final Runnable rr = this::ricarica;

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            try {
                a.getContentResolver().registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, obs);
                a.getContentResolver().registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, obs);
            } catch (Throwable ignored) { }
            ricarica();
        }

        @Override protected void onDetachedFromWindow() {
            try { a.getContentResolver().unregisterContentObserver(obs); } catch (Throwable ignored) { }
            super.onDetachedFromWindow();
        }

        void ricarica() {
            final Context c = a.getApplicationContext();
            IO.execute(() -> {
                List<Voce> l = new ArrayList<>();
                Uri files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL);
                String[] proj = {MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.MediaColumns.DATA};
                String sel = MediaStore.Files.FileColumns.MEDIA_TYPE + " IN (1,3) AND " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE 'DCIM/%'";
                try (Cursor cu = c.getContentResolver().query(files, proj, sel, null, MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
                    while (cu != null && cu.moveToNext() && l.size() < N) {
                        Voce v = new Voce();
                        v.id = cu.getLong(0); v.video = cu.getInt(1) == 3; v.path = cu.getString(2);
                        if (v.path != null && v.path.toLowerCase(java.util.Locale.ROOT).endsWith(".dng")) continue;
                        v.uri = ContentUris.withAppendedId(v.video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v.id);
                        try { v.thumb = c.getContentResolver().loadThumbnail(v.uri, new Size(192, 192), null); } catch (Throwable ignored) { }
                        l.add(v);
                    }
                } catch (Throwable t) { Log.w(T, "query: " + t); }
                MAIN.post(() -> mostra(l));
            });
        }

        void mostra(List<Voce> l) {
            voci.clear(); voci.addAll(l);
            removeAllViews();
            setVisibility(l.isEmpty() ? GONE : VISIBLE);
            int s = dp(a, 54);
            for (int i = 0; i < l.size(); i++) {
                final int k = i;
                Voce v = l.get(i);
                FrameLayout cell = new FrameLayout(a);
                ImageView iv = new ImageView(a);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setImageBitmap(v.thumb);
                iv.setBackground(vetro(a, 0x33000000, 12));
                iv.setClipToOutline(true);
                cell.addView(iv, new FrameLayout.LayoutParams(s, s));
                if (v.video) {
                    TextView p = new TextView(a);
                    p.setText("▶"); p.setTextColor(Color.WHITE); p.setTextSize(13);
                    p.setShadowLayer(4, 0, 0, Color.BLACK);
                    FrameLayout.LayoutParams pl = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
                    pl.leftMargin = dp(a, 5); pl.bottomMargin = dp(a, 2);
                    cell.addView(p, pl);
                }
                cell.setOnClickListener(x -> apri(a, voci, k));
                cell.setContentDescription(v.video ? "Ultimo video" : "Ultima foto");
                LayoutParams lp = new LayoutParams(s, s);
                if (i > 0) lp.topMargin = dp(a, 7);
                addView(cell, lp);
                cell.setAlpha(0f); cell.animate().alpha(1f).setDuration(160).setStartDelay(i * 25L).start();
            }
        }
    }

    // ================================================================== visore dentro la fotocamera

    static void apri(Activity a, List<Voce> voci, int k) {
        ViewGroup dec = (ViewGroup) a.getWindow().getDecorView();
        if (dec.findViewWithTag(TAGV) != null) return;
        Visore v = new Visore(a, new ArrayList<>(voci), k);
        dec.addView(v, new FrameLayout.LayoutParams(-1, -1));
        v.setAlpha(0f); v.animate().alpha(1f).setDuration(160).start();
    }

    static final class Visore extends FrameLayout {
        final Activity a; final List<Voce> voci; int pos;
        final Foto foto; final TextView info;
        final OnBackInvokedCallback back = this::chiudi;
        Visore(Activity act, List<Voce> l, int k) {
            super(act);
            a = act; voci = l; pos = k;
            setTag(TAGV);
            setBackgroundColor(0xf2050508);
            setClickable(true);
            foto = new Foto(act, this);
            addView(foto, new LayoutParams(-1, -1));
            LinearLayout bar = new LinearLayout(act);
            bar.setGravity(Gravity.CENTER);
            bar.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
            bar.setBackground(vetro(act, 0x8c101018, 26));
            info = new TextView(act);
            info.setTextColor(0xffd8d2e6); info.setTextSize(13);
            info.setPadding(dp(act, 8), 0, dp(act, 14), 0);
            bar.addView(info);
            bar.addView(tasto("Apri in Galleria", x -> galleria()));
            bar.addView(tasto("Condividi", x -> condividi()));
            bar.addView(tasto("✕", x -> chiudi()));
            LayoutParams bl = new LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            bl.bottomMargin = dp(act, 28);
            addView(bar, bl);
            carica();
        }

        TextView tasto(String t, View.OnClickListener l) {
            TextView b = new TextView(a);
            b.setText(t); b.setTextColor(Color.WHITE); b.setTextSize(14);
            b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            b.setPadding(dp(a, 16), dp(a, 9), dp(a, 16), dp(a, 9));
            b.setBackground(vetro(a, 0x26ffffff, 20));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.leftMargin = dp(a, 6);
            b.setLayoutParams(lp);
            b.setOnClickListener(l);
            return b;
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            try { a.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, back); }
            catch (Throwable ignored) { }
        }

        @Override protected void onDetachedFromWindow() {
            try { a.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back); } catch (Throwable ignored) { }
            super.onDetachedFromWindow();
        }

        void chiudi() {
            animate().alpha(0f).setDuration(150).withEndAction(() -> {
                ViewGroup p = (ViewGroup) getParent(); if (p != null) p.removeView(this);
            }).start();
        }

        void sposta(int d) {
            int p = pos + d;
            if (p < 0 || p >= voci.size()) return;
            pos = p; carica();
        }

        void carica() {
            final Voce v = voci.get(pos);
            info.setText((pos + 1) + " / " + voci.size() + (v.video ? "  ·  video" : ""));
            foto.imposta(v.thumb);
            if (v.video) return;
            final int gen = ++foto.gen;
            final int max = Math.max(getWidth(), getHeight()) > 0 ? Math.max(getWidth(), getHeight()) : 2400;
            IO.execute(() -> {
                try {
                    ImageDecoder.Source s = v.path != null && new File(v.path).canRead()
                            ? ImageDecoder.createSource(new File(v.path)) : ImageDecoder.createSource(a.getContentResolver(), v.uri);
                    Bitmap b = ImageDecoder.decodeBitmap(s, (d, inf, src) -> {
                        int w = inf.getSize().getWidth(), h = inf.getSize().getHeight();
                        int ss = 1; while (Math.max(w, h) / (ss * 2) >= max) ss *= 2;
                        if (ss > 1) d.setTargetSampleSize(ss);
                    });
                    b.prepareToDraw();
                    MAIN.post(() -> { if (gen == foto.gen) foto.imposta(b); });
                } catch (Throwable t) { Log.w(T, "foto: " + t); }
            });
        }

        void galleria() {
            Voce v = voci.get(pos);
            try {
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setClassName("org.q5q.gallery", "org.q5q.gallery.Q5qGalleryActivity");
                if (v.path != null) i.putExtra("filepath", v.path);
                i.putExtra("from-Camera", true);
                a.startActivity(i);
                ViewGroup p = (ViewGroup) getParent(); if (p != null) p.removeView(this);
            } catch (Throwable t) { Log.w(T, "galleria: " + t); }
        }

        void condividi() {
            Voce v = voci.get(pos);
            try {
                Intent s = new Intent(Intent.ACTION_SEND);
                s.setType(v.video ? "video/*" : "image/*");
                s.putExtra(Intent.EXTRA_STREAM, v.uri);
                s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                a.startActivity(Intent.createChooser(s, "Condividi"));
            } catch (Throwable t) { Log.w(T, "condividi: " + t); }
        }
    }

    /** foto con pizzico, doppio tocco, trascinamento; scorri per cambiare, giu' per chiudere */
    static final class Foto extends View {
        final Visore vis; Bitmap bmp; int gen;
        final Matrix m = new Matrix(); final Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        float base = 1f;
        final ScaleGestureDetector sg; final GestureDetector gd;
        Foto(Context c, Visore v) {
            super(c);
            vis = v;
            sg = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector d) {
                    float s = scala() * d.getScaleFactor();
                    float k = Math.max(base, Math.min(base * 8f, s)) / scala();
                    m.postScale(k, k, d.getFocusX(), d.getFocusY()); limita(); invalidate(); return true;
                }
            });
            gd = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent e) { return true; }
                @Override public boolean onDoubleTap(MotionEvent e) {
                    if (scala() > base * 1.05f) adatta(); else { m.postScale(2.6f, 2.6f, e.getX(), e.getY()); limita(); }
                    invalidate(); return true;
                }
                @Override public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                    if (scala() > base * 1.02f) { m.postTranslate(-dx, -dy); limita(); invalidate(); }
                    return true;
                }
                @Override public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                    if (a == null || scala() > base * 1.05f) return false;
                    float dx = b.getX() - a.getX(), dy = b.getY() - a.getY();
                    if (Math.abs(dx) > Math.abs(dy) && Math.abs(vx) > 500) { vis.sposta(dx < 0 ? 1 : -1); return true; }
                    if (dy > 0 && Math.abs(vy) > 900) { vis.chiudi(); return true; }
                    return false;
                }
            });
        }
        void imposta(Bitmap b) {
            boolean stesso = bmp != null && b != null && Math.abs(bmp.getWidth() / (float) bmp.getHeight() - b.getWidth() / (float) b.getHeight()) < 0.02f;
            RectF keep = null;
            if (stesso && scala() > base * 1.05f) { keep = new RectF(0, 0, bmp.getWidth(), bmp.getHeight()); m.mapRect(keep); }
            bmp = b; adatta();
            if (keep != null && bmp != null) m.setRectToRect(new RectF(0, 0, bmp.getWidth(), bmp.getHeight()), keep, Matrix.ScaleToFit.FILL);
            invalidate();
        }
        float scala() { float[] v = new float[9]; m.getValues(v); return v[Matrix.MSCALE_X]; }
        void adatta() {
            m.reset();
            if (bmp == null || getWidth() == 0) return;
            base = Math.min(getWidth() / (float) bmp.getWidth(), getHeight() / (float) bmp.getHeight());
            m.postScale(base, base);
            m.postTranslate((getWidth() - bmp.getWidth() * base) / 2f, (getHeight() - bmp.getHeight() * base) / 2f);
        }
        void limita() {
            if (bmp == null) return;
            RectF r = new RectF(0, 0, bmp.getWidth(), bmp.getHeight()); m.mapRect(r);
            float dx = 0, dy = 0;
            if (r.width() <= getWidth()) dx = (getWidth() - r.width()) / 2f - r.left;
            else if (r.left > 0) dx = -r.left; else if (r.right < getWidth()) dx = getWidth() - r.right;
            if (r.height() <= getHeight()) dy = (getHeight() - r.height()) / 2f - r.top;
            else if (r.top > 0) dy = -r.top; else if (r.bottom < getHeight()) dy = getHeight() - r.bottom;
            m.postTranslate(dx, dy);
        }
        @Override protected void onSizeChanged(int w, int h, int ow, int oh) { adatta(); }
        @Override public boolean onTouchEvent(MotionEvent e) { sg.onTouchEvent(e); if (!sg.isInProgress()) gd.onTouchEvent(e); return true; }
        @Override protected void onDraw(Canvas c) { if (bmp != null && !bmp.isRecycled()) c.drawBitmap(bmp, m, p); }
    }
}
