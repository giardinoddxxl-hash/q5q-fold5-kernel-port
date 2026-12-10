package org.q5q.gallery;

import android.animation.ValueAnimator;
import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.util.Size;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.OverScroller;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * M499: visore della Galleria. Scorrimento tra le foto con le vicine gia' pronte, anteprima a misura di schermo in
 * pochi millisecondi, poi tasselli a piena risoluzione (BitmapRegionDecoder) quando si ingrandisce: anche una foto da
 * 200 MP resta nitida al pixel senza caricarla tutta in memoria. Doppio tocco con animazione, pizzico, inerzia,
 * trascina giu' per chiudere, su per le informazioni. Confronto Prima/Dopo a tendina (trascinabile) e filtro colore
 * dal vivo sulla GPU per le regolazioni.
 */
public final class Q5qPhotoView extends View {
    private static final String TAG = "Q5qPhotoView";

    public interface Host {
        int count();
        String key(int i);
        Uri uri(int i);
        String path(int i);
        boolean video(int i);
        Bitmap placeholder(int i);
        void onPage(int i);
        void onTap();
        void onSwipeUp();
        void onDismissProgress(float f);
        void onDismiss();
        void onPlay(int i);
        void onPreview(int i, Bitmap preview);
    }

    static final class Page {
        int index; String key;
        volatile Bitmap thumb, preview;
        volatile int fw, fh, rot; int ofw, ofh;
        volatile BitmapRegionDecoder dec;
        ParcelFileDescriptor pfd;
        Future<?> job;
        boolean video, failed;
        final LinkedHashMap<Long, Bitmap> tiles = new LinkedHashMap<>(64, 0.75f, true);
        final java.util.HashSet<Long> pending = new java.util.HashSet<>();
        void close() {
            if (job != null) job.cancel(true);
            BitmapRegionDecoder d = dec; dec = null;
            if (d != null) try { d.recycle(); } catch (Throwable ignored) { }
            if (pfd != null) try { pfd.close(); } catch (Throwable ignored) { }
            pfd = null;
            synchronized (tiles) { tiles.clear(); pending.clear(); }
        }
    }

    private final Host host;
    private final float dp;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService previewExec = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(() -> { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY); r.run(); }, "q5q-view-prev");
        return t;
    });
    private final ExecutorService tileExec = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY); r.run(); }, "q5q-view-tile"));
    private final HashMap<Integer, Page> pages = new HashMap<>();
    private int pos = -1;
    private int maxPreview = 2560;

    // trasformazione della pagina corrente (pixel di schermo per pixel della foto piena)
    private float scale = 1f, tx, ty;
    private float pageDx, dismissDy;
    private int mode;               // 0 niente, 1 pan, 2 pagina, 3 chiudi, 4 tendina
    private boolean scaling, zoomedAtDown;
    private final OverScroller fling;
    private final GestureDetector gd;
    private final ScaleGestureDetector sg;
    private ValueAnimator anim;

    // confronto e filtro
    private Bitmap cmpBefore, cmpAfter;
    private float split = 0.5f;
    private ColorFilter filter;
    private String cmpLeft = "Prima", cmpRight = "Dopo";

    // animazione di apertura/chiusura dalla miniatura
    private RectF enterFrom;
    private float enterT = 1f;

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint fpaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint pill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint play = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint playRing = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix mx = new Matrix();
    private final RectF rf = new RectF();
    private final Rect rr = new Rect();
    private final Path clip = new Path();

    public Q5qPhotoView(Context c, Host h) {
        super(c);
        host = h;
        dp = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1, c.getResources().getDisplayMetrics());
        fling = new OverScroller(c);
        pill.setColor(0x8c0d0b14);
        pillText.setColor(Color.WHITE); pillText.setTextSize(12.5f * dp);
        pillText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        line.setColor(Color.WHITE); line.setStrokeWidth(2f * dp);
        play.setColor(0x66000000);
        playRing.setColor(Color.WHITE); playRing.setStyle(Paint.Style.STROKE); playRing.setStrokeWidth(2f * dp);
        sg = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                if (mode == 2 || mode == 3 || mode == 4) return false;
                scaling = true; stopAnim(); fling.forceFinished(true);
                return true;
            }
            @Override public boolean onScale(ScaleGestureDetector d) {
                Page p = cur(); if (p == null || p.fw == 0) return false;
                float fit = fitScale(p);
                float ns = Math.max(fit * 0.6f, Math.min(maxScale(p), scale * d.getScaleFactor()));
                float k = ns / scale;
                tx = d.getFocusX() - (d.getFocusX() - tx) * k;
                ty = d.getFocusY() - (d.getFocusY() - ty) * k;
                scale = ns;
                invalidate();
                return true;
            }
            @Override public void onScaleEnd(ScaleGestureDetector d) { scaling = false; settle(); }
        });
        gd = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) {
                fling.forceFinished(true);
                Page p = cur();
                zoomedAtDown = p != null && p.fw > 0 && scale > fitScale(p) * 1.02f;
                if (cmpAfter != null && Math.abs(e.getX() - splitX()) < 30 * dp) mode = 4;
                return true;
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                Page p = cur();
                if (p != null && p.video && Math.hypot(e.getX() - getWidth() / 2f, e.getY() - getHeight() / 2f) < 56 * dp) {
                    host.onPlay(pos); return true;
                }
                host.onTap();
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                Page p = cur(); if (p == null || p.fw == 0 || p.video) return true;
                float fit = fitScale(p);
                float target = scale > fit * 1.05f ? fit : Math.min(maxScale(p), Math.max(fit * 2.6f, Math.min(1f, fit * 5f)));
                animateTo(target, e.getX(), e.getY());
                return true;
            }
            @Override public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                if (scaling || a == null) return true;
                Page p = cur();
                if (mode == 4) { split = Math.max(0.02f, Math.min(0.98f, (b.getX() - imgLeft()) / Math.max(1, imgWidth()))); invalidate(); return true; }
                if (mode == 0) {
                    float tdx = b.getX() - a.getX(), tdy = b.getY() - a.getY();
                    if (zoomedAtDown) mode = 1;
                    else if (Math.abs(tdx) > Math.abs(tdy)) mode = cmpAfter != null ? 1 : 2;
                    else if (tdy > 0 && cmpAfter == null) mode = 3;
                    else { mode = 5; host.onSwipeUp(); }
                }
                if (mode == 1 && p != null) {
                    float ox = tx, oy = ty;
                    tx -= dx; ty -= dy;
                    clamp(p);
                    float rest = -dx - (tx - ox);
                    if (Math.abs(rest) > 0.5f && Math.abs(dx) > Math.abs(dy) && cmpAfter == null) { mode = 2; pageDx += rest; }
                } else if (mode == 2) {
                    pageDx -= dx;
                    if ((pos == 0 && pageDx > 0) || (pos == host.count() - 1 && pageDx < 0)) pageDx += dx * 0.65f;
                } else if (mode == 3) {
                    dismissDy = Math.max(0, dismissDy - dy);
                    host.onDismissProgress(1f - Math.min(1f, dismissDy / (getHeight() * 0.45f)));
                }
                invalidate();
                return true;
            }
            @Override public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                Page p = cur();
                if (mode == 1 && p != null) {
                    float fw = p.fw * scale, fh = p.fh * scale;
                    int minX = Math.round(Math.min(getWidth() - fw, (getWidth() - fw) / 2f)), maxX = Math.round(Math.max(0, (getWidth() - fw) / 2f));
                    int minY = Math.round(Math.min(getHeight() - fh, (getHeight() - fh) / 2f)), maxY = Math.round(Math.max(0, (getHeight() - fh) / 2f));
                    fling.fling(Math.round(tx), Math.round(ty), Math.round(vx), Math.round(vy), minX, maxX, minY, maxY);
                    postInvalidateOnAnimation();
                    flingMode = 1;
                } else if (mode == 2) {
                    flingV = vx;
                } else if (mode == 3) {
                    flingV = vy;
                }
                return true;
            }
        });
        gd.setIsLongpressEnabled(false);
    }

    private float flingV; private int flingMode;

    // ======================================================================== API

    public void setMaxPreview(int px) { maxPreview = px; }

    /** nuovo elenco o nuova posizione: si riparte da zero */
    public void open(int index, RectF from) {
        for (Page p : pages.values()) p.close();
        pages.clear();
        pos = index;
        pageDx = 0; dismissDy = 0; mode = 0;
        clearCompare();
        enterFrom = from;
        ensurePages();
        Page p = cur();
        if (p != null && p.fw > 0) fitNow(p);
        if (from != null) {
            enterT = 0f;
            stopAnim();
            anim = ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(300);
            anim.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
            anim.addUpdateListener(v -> { enterT = (float) v.getAnimatedValue(); host.onDismissProgress(enterT); invalidate(); });
            anim.start();
        } else { enterT = 1f; host.onDismissProgress(1f); }
        invalidate();
    }

    /** l'elenco e' cambiato ma la foto mostrata e' la stessa (es. libreria caricata dopo l'apertura veloce) */
    public void moved(int newIndex) {
        Page keep = cur();
        for (Page p : pages.values()) if (p != keep) p.close();
        pages.clear();
        pos = newIndex;
        if (keep != null) { keep.index = newIndex; pages.put(newIndex, keep); }
        ensurePages();
        invalidate();
    }

    public void closeAll() {
        stopAnim();
        for (Page p : pages.values()) p.close();
        pages.clear();
        pos = -1;
        clearCompare();
    }

    public void animateExit(RectF to, Runnable end) {
        Page p = cur();
        if (p == null || p.fw == 0 || to == null) { if (end != null) end.run(); return; }
        stopAnim();
        final float s0 = scale, x0 = tx, y0 = ty + dismissDy, d0 = 1f - Math.min(1f, dismissDy / (getHeight() * 0.45f));
        float cs = Math.max(to.width() / p.fw, to.height() / p.fh);
        final float s1 = cs, x1 = to.centerX() - p.fw * cs / 2f, y1 = to.centerY() - p.fh * cs / 2f;
        exitClip = new RectF(to); exitT = 0f;
        dismissDy = 0;
        anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(260);
        anim.setInterpolator(new PathInterpolator(0.3f, 0f, 0.1f, 1f));
        anim.addUpdateListener(v -> {
            float t = (float) v.getAnimatedValue();
            exitT = t;
            scale = s0 + (s1 - s0) * t; tx = x0 + (x1 - x0) * t; ty = y0 + (y1 - y0) * t;
            host.onDismissProgress(d0 * (1f - t));
            invalidate();
        });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) { exitClip = null; if (end != null) end.run(); }
        });
        anim.start();
    }
    private RectF exitClip; private float exitT;

    public void setCompare(Bitmap before, Bitmap after, String left, String right) {
        boolean hadCompare = cmpAfter != null;
        cmpBefore = before; cmpAfter = after; split = 0.5f;
        cmpLeft = left; cmpRight = right;
        Page p = cur();
        if (p != null && after != null) {
            if (!hadCompare) { p.ofw = p.fw; p.ofh = p.fh; }
            p.fw = after.getWidth(); p.fh = after.getHeight();
            fitNow(p);
        }
        invalidate();
    }

    public void clearCompare() {
        boolean had = cmpAfter != null;
        cmpBefore = null; cmpAfter = null; filter = null;
        Page p = cur();
        if (had && p != null && p.ofw > 0) { p.fw = p.ofw; p.fh = p.ofh; fitNow(p); }
        invalidate();
    }

    /** filtro dal vivo (regolazioni): se c'e' il confronto vale solo per la parte "Dopo" */
    public void setFilter(ColorFilter f) { filter = f; invalidate(); }

    public boolean comparing() { return cmpAfter != null; }

    public Bitmap currentPreview() { Page p = cur(); return p != null ? p.preview : null; }

    public boolean zoomed() { Page p = cur(); return p != null && p.fw > 0 && scale > fitScale(p) * 1.05f; }

    /** zona visibile in frazioni della foto (per l'upscaling della sola zona ingrandita) */
    public RectF visibleFraction() {
        Page p = cur();
        if (p == null || p.fw == 0) return null;
        float l = (0 - tx) / scale / p.fw, t = (0 - ty) / scale / p.fh;
        float r = (getWidth() - tx) / scale / p.fw, b = (getHeight() - ty) / scale / p.fh;
        RectF f = new RectF(Math.max(0, l), Math.max(0, t), Math.min(1, r), Math.min(1, b));
        return f.width() > 0 && f.height() > 0 ? f : null;
    }

    public int position() { return pos; }

    // ======================================================================== pagine

    private Page cur() { return pages.get(pos); }

    private void ensurePages() {
        int n = host.count();
        if (pos < 0 || pos >= n) return;
        Iterator<Map.Entry<Integer, Page>> it = pages.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, Page> e = it.next();
            if (Math.abs(e.getKey() - pos) > 1) { e.getValue().close(); it.remove(); }
        }
        int[] order = {pos, pos + 1, pos - 1};
        for (int i : order) {
            if (i < 0 || i >= n || pages.containsKey(i)) continue;
            Page p = new Page();
            p.index = i; p.key = host.key(i); p.video = host.video(i);
            p.thumb = host.placeholder(i);
            pages.put(i, p);
            reloadPage(p);
        }
    }

    private void reloadPage(Page p) {
        if (p.job != null) p.job.cancel(true);
        final Uri u = host.uri(p.index);
        final String path = host.path(p.index);
        final boolean video = p.video;
        final ContentResolver cr = getContext().getContentResolver();
        final int maxSide = maxPreview;
        p.job = previewExec.submit(() -> {
            long t0 = System.nanoTime();
            try {
                if (video) {
                    Bitmap b = null;
                    try { b = cr.loadThumbnail(u, new Size(1600, 1600), null); } catch (Throwable ignored) { }
                    if (b == null && path != null) try {
                        android.media.MediaMetadataRetriever mr = new android.media.MediaMetadataRetriever();
                        mr.setDataSource(path); b = mr.getFrameAtTime(0); mr.release();
                    } catch (Throwable ignored) { }
                    final Bitmap fb = b;
                    main.post(() -> { if (fb != null) { p.preview = fb; if (p.fw == 0) { p.fw = fb.getWidth(); p.fh = fb.getHeight(); if (p.index == pos) fitNow(p); } } invalidate(); });
                    return;
                }
                // 1) orientamento e misure vere
                int rot = 0;
                try (InputStream in = open(cr, u, path)) {
                    if (in != null) {
                        ExifInterface ex = new ExifInterface(in);
                        switch (ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                            case ExifInterface.ORIENTATION_ROTATE_90: rot = 90; break;
                            case ExifInterface.ORIENTATION_ROTATE_180: rot = 180; break;
                            case ExifInterface.ORIENTATION_ROTATE_270: rot = 270; break;
                            default: break;
                        }
                        // miniatura EXIF: compare subito se non c'e' gia' quella della griglia
                        if (p.thumb == null && ex.hasThumbnail()) {
                            Bitmap tb = ex.getThumbnailBitmap();
                            if (tb != null) {
                                if (rot != 0) { Matrix m = new Matrix(); m.postRotate(rot); tb = Bitmap.createBitmap(tb, 0, 0, tb.getWidth(), tb.getHeight(), m, true); }
                                final Bitmap ft = tb;
                                main.post(() -> { if (p.thumb == null) p.thumb = ft; invalidate(); });
                            }
                        }
                    }
                } catch (Throwable ignored) { }
                if (Thread.currentThread().isInterrupted()) return;
                // 2) anteprima a misura di schermo (orientamento gia' applicato)
                final int[] full = new int[2];
                ImageDecoder.Source src = path != null && new File(path).canRead()
                        ? ImageDecoder.createSource(new File(path)) : ImageDecoder.createSource(cr, u);
                Bitmap pv = ImageDecoder.decodeBitmap(src, (dec, info, s) -> {
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                    full[0] = w; full[1] = h;
                    dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    // campionamento a potenze di 2 (riduzione nel decodificatore JPEG: molto piu' veloce)
                    int ss = 1;
                    while (Math.max(w, h) / (ss * 2) >= maxSide * 0.72f) ss *= 2;
                    if (ss > 1) dec.setTargetSampleSize(ss);
                });
                if (Thread.currentThread().isInterrupted()) return;
                pv.prepareToDraw();                          // caricamento in memoria video prima del primo fotogramma
                final int frot = rot;
                long t1 = System.nanoTime();
                main.post(() -> {
                    if (pages.get(p.index) != p) return;
                    boolean first = p.fw == 0;
                    p.preview = pv; p.fw = full[0]; p.fh = full[1]; p.rot = frot;
                    if (p.index == pos) {
                        if (first) fitNow(p);
                        host.onPreview(p.index, pv);
                    }
                    invalidate();
                });
                Log.i(TAG, "anteprima " + pv.getWidth() + "x" + pv.getHeight() + " di " + full[0] + "x" + full[1]
                        + " in " + (t1 - t0) / 1000000 + " ms");
                // 3) decodificatore a tasselli (solo se la foto e' piu' grande dell'anteprima)
                if (Math.max(full[0], full[1]) > pv.getWidth() * 1.15f || Math.max(full[0], full[1]) > Math.max(pv.getWidth(), pv.getHeight()) * 1.15f) {
                    try {
                        ParcelFileDescriptor fd = path != null && new File(path).canRead()
                                ? ParcelFileDescriptor.open(new File(path), ParcelFileDescriptor.MODE_READ_ONLY)
                                : cr.openFileDescriptor(u, "r");
                        BitmapRegionDecoder d = BitmapRegionDecoder.newInstance(fd);
                        main.post(() -> {
                            if (pages.get(p.index) != p) { d.recycle(); try { fd.close(); } catch (Throwable ignored) { } return; }
                            p.dec = d; p.pfd = fd;
                            invalidate();
                        });
                    } catch (Throwable e) { Log.i(TAG, "tasselli non disponibili: " + e); }
                }
            } catch (Throwable e) {
                Log.w(TAG, "anteprima", e);
                main.post(() -> { p.failed = true; invalidate(); });
            }
        });
    }

    private static InputStream open(ContentResolver cr, Uri u, String path) throws Exception {
        if (path != null && new File(path).canRead()) return new java.io.FileInputStream(path);
        return cr.openInputStream(u);
    }

    private float fitScale(Page p) {
        if (p.fw == 0 || getWidth() == 0) return 1f;
        return Math.min(getWidth() / (float) p.fw, getHeight() / (float) p.fh);
    }

    private float maxScale(Page p) { return Math.max(fitScale(p) * 10f, 3f); }

    private void fitNow(Page p) {
        scale = fitScale(p);
        tx = (getWidth() - p.fw * scale) / 2f;
        ty = (getHeight() - p.fh * scale) / 2f;
    }

    private void clamp(Page p) {
        float w = p.fw * scale, h = p.fh * scale;
        if (w <= getWidth()) tx = (getWidth() - w) / 2f; else tx = Math.max(getWidth() - w, Math.min(0, tx));
        if (h <= getHeight()) ty = (getHeight() - h) / 2f; else ty = Math.max(getHeight() - h, Math.min(0, ty));
    }

    private float imgLeft() { Page p = cur(); return p == null ? 0 : Math.max(0, tx); }
    private float imgWidth() { Page p = cur(); return p == null ? getWidth() : Math.min(getWidth(), tx + p.fw * scale) - Math.max(0, tx); }
    private float splitX() { return imgLeft() + imgWidth() * split; }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        glassDirty = true;
        Page p = cur();
        if (p != null && p.fw > 0) fitNow(p);
    }

    // ======================================================================== gesti

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (anim != null && anim.isRunning() && enterT < 1f) return true;
        sg.onTouchEvent(e);
        gd.onTouchEvent(e);
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) { flingV = 0; flingMode = 0; }
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            int m = mode; mode = 0;
            if (m == 2) settlePage();
            else if (m == 3) {
                if (dismissDy > getHeight() * 0.16f || flingV > 1800) host.onDismiss();
                else animateDismissBack();
            } else if (!scaling && flingMode == 0) settle();
        }
        return true;
    }

    private void settle() {
        Page p = cur(); if (p == null || p.fw == 0) return;
        float fit = fitScale(p);
        if (scale < fit * 0.999f) { animateTo(fit, getWidth() / 2f, getHeight() / 2f); return; }
        float ox = tx, oy = ty; clamp(p);
        if (ox != tx || oy != ty) {
            float nx = tx, ny = ty; tx = ox; ty = oy;
            stopAnim();
            anim = ValueAnimator.ofFloat(0, 1); anim.setDuration(220); anim.setInterpolator(new DecelerateInterpolator());
            anim.addUpdateListener(v -> { float t = (float) v.getAnimatedValue(); tx = ox + (nx - ox) * t; ty = oy + (ny - oy) * t; invalidate(); });
            anim.start();
        }
        invalidate();
    }

    private void settlePage() {
        int w = getWidth();
        int target = 0;
        if ((pageDx < -w * 0.22f || flingV < -900) && pos < host.count() - 1) target = -1;
        else if ((pageDx > w * 0.22f || flingV > 900) && pos > 0) target = 1;
        final float from = pageDx, to = target * (w + 24 * dp);
        final int dir = -target;
        stopAnim();
        anim = ValueAnimator.ofFloat(0, 1);
        anim.setDuration(dir == 0 ? 220 : Math.max(140, Math.round(280 * Math.abs(to - from) / Math.max(1f, w))));
        anim.setInterpolator(new DecelerateInterpolator(1.6f));
        anim.addUpdateListener(v -> { pageDx = from + (to - from) * (float) v.getAnimatedValue(); invalidate(); });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator an) {
                pageDx = 0;
                if (dir != 0) {
                    Page old = cur();
                    if (old != null) synchronized (old.tiles) { old.tiles.clear(); old.pending.clear(); }
                    pos += dir;
                    ensurePages();
                    Page p = cur();
                    if (p != null && p.fw > 0) fitNow(p);
                    host.onPage(pos);
                    if (p != null && p.preview != null) host.onPreview(pos, p.preview);
                }
                invalidate();
            }
        });
        anim.start();
    }

    private void animateDismissBack() {
        final float from = dismissDy;
        stopAnim();
        anim = ValueAnimator.ofFloat(0, 1); anim.setDuration(220); anim.setInterpolator(new DecelerateInterpolator());
        anim.addUpdateListener(v -> {
            dismissDy = from * (1 - (float) v.getAnimatedValue());
            host.onDismissProgress(1f - Math.min(1f, dismissDy / (getHeight() * 0.45f)));
            invalidate();
        });
        anim.start();
    }

    private void animateTo(float target, float fx, float fy) {
        Page p = cur(); if (p == null) return;
        final float s0 = scale, x0 = tx, y0 = ty;
        // punto della foto sotto il dito resta fermo (poi si limita ai bordi)
        float k = target / scale;
        float tx1 = fx - (fx - tx) * k, ty1 = fy - (fy - ty) * k;
        float saveS = scale, saveX = tx, saveY = ty;
        scale = target; tx = tx1; ty = ty1; clamp(p);
        final float s1 = scale, x1 = tx, y1 = ty;
        scale = saveS; tx = saveX; ty = saveY;
        stopAnim();
        anim = ValueAnimator.ofFloat(0, 1);
        anim.setDuration(260);
        anim.setInterpolator(new PathInterpolator(0.25f, 0.1f, 0.1f, 1f));
        anim.addUpdateListener(v -> {
            float t = (float) v.getAnimatedValue();
            // interpolazione logaritmica della scala: movimento uniforme a ogni livello di zoom
            scale = (float) (s0 * Math.pow(s1 / s0, t));
            float f = (scale - s0) / (s1 - s0 == 0 ? 1 : (s1 - s0));
            tx = x0 + (x1 - x0) * f; ty = y0 + (y1 - y0) * f;
            invalidate();
        });
        anim.start();
    }

    private void stopAnim() { if (anim != null && anim.isRunning()) anim.cancel(); }

    @Override public void computeScroll() {
        if (fling.computeScrollOffset()) {
            tx = fling.getCurrX(); ty = fling.getCurrY();
            postInvalidateOnAnimation();
        } else if (flingMode == 1) { flingMode = 0; }
    }

    // ======================================================================== disegno

    private final android.graphics.RenderNode content = new android.graphics.RenderNode("q5q-photo");
    private final android.graphics.RenderNode glassT = new android.graphics.RenderNode("q5q-pglass-t");
    private final android.graphics.RenderNode glassB = new android.graphics.RenderNode("q5q-pglass-b");
    private float gTop, gBottom; private boolean glassDirty = true;

    /** altezze delle barre di vetro (0 = barre nascoste) */
    public void setGlass(float top, float bottom) {
        if (top != gTop || bottom != gBottom) { gTop = top; gBottom = bottom; glassDirty = true; invalidate(); }
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (!c.isHardwareAccelerated()) { drawInner(c); return; }
        content.setPosition(0, 0, w, h);
        android.graphics.RecordingCanvas rc = content.beginRecording(w, h);
        drawInner(rc);
        content.endRecording();
        c.drawRenderNode(content);
        if (glassDirty) {
            android.graphics.RenderEffect fx = android.graphics.RenderEffect.createBlurEffect(40 * dp, 40 * dp, android.graphics.Shader.TileMode.DECAL);
            int gt = Math.max(1, Math.round(gTop)), gb = Math.max(1, Math.round(gBottom));
            glassT.setPosition(0, 0, w, gt); glassT.setRenderEffect(fx);
            android.graphics.RecordingCanvas t = glassT.beginRecording(w, gt); t.drawRenderNode(content); glassT.endRecording();
            glassB.setPosition(0, h - gb, w, h); glassB.setRenderEffect(fx);
            android.graphics.RecordingCanvas b = glassB.beginRecording(w, gb); b.translate(0, -(h - gb)); b.drawRenderNode(content); glassB.endRecording();
            glassDirty = false;
        }
        if (gTop > 0 && enterT >= 1f) c.drawRenderNode(glassT);
        if (gBottom > 0 && enterT >= 1f) c.drawRenderNode(glassB);
    }

    private void drawInner(Canvas c) {
        int w = getWidth(), h = getHeight();
        Page p = cur();
        if (p == null) return;
        float progress = 1f - Math.min(1f, dismissDy / (h * 0.45f));
        int save = c.save();
        if (dismissDy > 0) {
            float s = 0.75f + 0.25f * progress;
            c.translate(0, dismissDy);
            c.scale(s, s, w / 2f, h / 2f - dismissDy);
        }
        if (enterT < 1f && enterFrom != null && p.fw > 0) {
            // dalla miniatura alla foto intera
            float fit = fitScale(p);
            float cs = Math.max(enterFrom.width() / p.fw, enterFrom.height() / p.fh);
            float s = cs + (fit - cs) * enterT;
            float cx = enterFrom.centerX() + (w / 2f - enterFrom.centerX()) * enterT;
            float cy = enterFrom.centerY() + (h / 2f - enterFrom.centerY()) * enterT;
            float l = enterFrom.left * (1 - enterT), t = enterFrom.top * (1 - enterT);
            float r = enterFrom.right + (w - enterFrom.right) * enterT, b = enterFrom.bottom + (h - enterFrom.bottom) * enterT;
            clip.reset(); clip.addRoundRect(l, t, r, b, 8 * dp * (1 - enterT), 8 * dp * (1 - enterT), Path.Direction.CW);
            c.clipPath(clip);
            drawPage(c, p, s, cx - p.fw * s / 2f, cy - p.fh * s / 2f, true);
        } else if (exitClip != null && p.fw > 0) {
            float l = exitClip.left * exitT, t = exitClip.top * exitT;
            float r = w + (exitClip.right - w) * exitT, b = h + (exitClip.bottom - h) * exitT;
            clip.reset(); clip.addRoundRect(l, t, r, b, 8 * dp * exitT, 8 * dp * exitT, Path.Direction.CW);
            c.clipPath(clip);
            drawPage(c, p, scale, tx, ty, true);
        } else {
            drawPage(c, p, scale, tx + pageDx, ty, true);
            if (pageDx != 0 || mode == 2) {
                Page n = pages.get(pos + 1), q = pages.get(pos - 1);
                float gap = 24 * dp;
                if (n != null && pageDx < 0 && n.fw > 0) { float s = fitScale(n); drawPage(c, n, s, pageDx + w + gap + (w - n.fw * s) / 2f, (h - n.fh * s) / 2f, false); }
                if (q != null && pageDx > 0 && q.fw > 0) { float s = fitScale(q); drawPage(c, q, s, pageDx - w - gap + (w - q.fw * s) / 2f, (h - q.fh * s) / 2f, false); }
            }
        }
        c.restoreToCount(save);
        if (cmpAfter != null && enterT >= 1f) drawCompareUi(c);
    }

    private void drawPage(Canvas c, Page p, float s, float x, float y, boolean current) {
        if (p.fw == 0) {
            Bitmap t = p.thumb;
            if (t != null) {
                float k = Math.min(getWidth() / (float) t.getWidth(), getHeight() / (float) t.getHeight());
                mx.setScale(k, k);
                mx.postTranslate((getWidth() - t.getWidth() * k) / 2f + (current ? pageDx : 0), (getHeight() - t.getHeight() * k) / 2f);
                c.drawBitmap(t, mx, paint);
            }
            return;
        }
        rf.set(x, y, x + p.fw * s, y + p.fh * s);
        boolean cmp = current && cmpAfter != null;
        if (cmp) {
            // Dopo a destra della tendina (con il filtro dal vivo), Prima a sinistra
            float sx = rf.left + rf.width() * split;
            int sv = c.save();
            c.clipRect(sx, rf.top, rf.right, rf.bottom);
            fpaint.setColorFilter(filter);
            drawBitmapIn(c, cmpAfter, rf, fpaint);
            c.restoreToCount(sv);
            sv = c.save();
            c.clipRect(rf.left, rf.top, sx, rf.bottom);
            drawBitmapIn(c, cmpBefore != null ? cmpBefore : cmpAfter, rf, paint);
            c.restoreToCount(sv);
            return;
        }
        Paint pp = paint;
        if (current && filter != null) { fpaint.setColorFilter(filter); pp = fpaint; }
        Bitmap base = p.preview != null ? p.preview : p.thumb;
        if (base != null) drawBitmapIn(c, base, rf, pp);
        if (p.video) {
            float cx = rf.centerX(), cy = rf.centerY(), r = 34 * dp;
            c.drawCircle(cx, cy, r, play);
            c.drawCircle(cx, cy, r, playRing);
            Path tri = new Path();
            tri.moveTo(cx - 10 * dp, cy - 15 * dp); tri.lineTo(cx + 16 * dp, cy); tri.lineTo(cx - 10 * dp, cy + 15 * dp); tri.close();
            Paint wp = new Paint(Paint.ANTI_ALIAS_FLAG); wp.setColor(Color.WHITE);
            c.drawPath(tri, wp);
            return;
        }
        if (current && p.dec != null && p.preview != null) drawTiles(c, p, s, x, y, pp);
    }

    private void drawBitmapIn(Canvas c, Bitmap b, RectF dst, Paint pp) {
        mx.setRectToRect(new RectF(0, 0, b.getWidth(), b.getHeight()), dst, Matrix.ScaleToFit.FILL);
        c.drawBitmap(b, mx, pp);
    }

    // ------------------------------------------------------------------ tasselli a piena risoluzione

    private static final int TILE = 512;

    private void drawTiles(Canvas c, Page p, float s, float x, float y, Paint pp) {
        float pvScale = p.preview.getWidth() / (float) p.fw;     // pixel dell'anteprima per pixel pieno
        if (s <= pvScale * 1.12f) return;                        // l'anteprima basta
        int sample = 1;
        while (sample * 2 <= 1f / s) sample *= 2;
        int ts = TILE * sample;
        float vl = Math.max(0, -x / s), vt = Math.max(0, -y / s);
        float vr = Math.min(p.fw, (getWidth() - x) / s), vb = Math.min(p.fh, (getHeight() - y) / s);
        if (vr <= vl || vb <= vt) return;
        int c0 = (int) (vl / ts), c1 = (int) ((vr - 1) / ts), r0 = (int) (vt / ts), r1 = (int) ((vb - 1) / ts);
        ArrayList<long[]> missing = new ArrayList<>();
        float cxs = (vl + vr) / 2f, cys = (vt + vb) / 2f;
        synchronized (p.tiles) {
            for (int ry = r0; ry <= r1; ry++) for (int cx = c0; cx <= c1; cx++) {
                long key = ((long) sample << 40) | ((long) ry << 20) | cx;
                Bitmap t = p.tiles.get(key);
                int ox = cx * ts, oy = ry * ts;
                int ow = Math.min(ts, p.fw - ox), oh = Math.min(ts, p.fh - oy);
                if (t != null && !t.isRecycled()) {
                    rf.set(x + ox * s, y + oy * s, x + (ox + ow) * s, y + (oy + oh) * s);
                    drawBitmapIn(c, t, rf, pp);
                } else if (!p.pending.contains(key)) {
                    float d = (ox + ow / 2f - cxs) * (ox + ow / 2f - cxs) + (oy + oh / 2f - cys) * (oy + oh / 2f - cys);
                    missing.add(new long[]{key, ox, oy, ow, oh, (long) d});
                }
            }
            // tasselli di altre scale: tenuti al massimo ~96 MB in tutto
            while (p.tiles.size() > 90) {
                Iterator<Map.Entry<Long, Bitmap>> it = p.tiles.entrySet().iterator();
                it.next(); it.remove();
            }
        }
        missing.sort((a, b) -> Long.compare(a[5], b[5]));
        for (long[] m : missing) requestTile(p, m[0], (int) m[1], (int) m[2], (int) m[3], (int) m[4], sample);
    }

    private void requestTile(Page p, long key, int ox, int oy, int ow, int oh, int sample) {
        synchronized (p.tiles) { p.pending.add(key); }
        final int gen = tileGen;
        tileExec.execute(() -> {
            BitmapRegionDecoder d = p.dec;
            if (d == null || pages.get(p.index) != p || gen != tileGen || p.index != pos) {
                synchronized (p.tiles) { p.pending.remove(key); }
                return;
            }
            try {
                int rw = (p.rot == 90 || p.rot == 270) ? p.fh : p.fw, rh = (p.rot == 90 || p.rot == 270) ? p.fw : p.fh;
                Rect raw;
                switch (p.rot) {
                    case 90: raw = new Rect(oy, rh - (ox + ow), oy + oh, rh - ox); break;
                    case 180: raw = new Rect(rw - (ox + ow), rh - (oy + oh), rw - ox, rh - oy); break;
                    case 270: raw = new Rect(rw - (oy + oh), ox, rw - oy, ox + ow); break;
                    default: raw = new Rect(ox, oy, ox + ow, oy + oh);
                }
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = sample;
                o.inPreferredConfig = Bitmap.Config.ARGB_8888;
                Bitmap b = d.decodeRegion(raw, o);
                if (b != null && p.rot != 0) {
                    Matrix m = new Matrix(); m.postRotate(p.rot);
                    Bitmap r2 = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
                    if (r2 != b) b.recycle();
                    b = r2;
                }
                if (b != null) {
                    Bitmap hw = b.copy(Bitmap.Config.HARDWARE, false);   // gia' in memoria video: disegno immediato
                    if (hw != null) { b.recycle(); b = hw; }
                }
                final Bitmap fb = b;
                main.post(() -> {
                    synchronized (p.tiles) { p.pending.remove(key); if (fb != null) p.tiles.put(key, fb); }
                    invalidate();
                });
            } catch (Throwable e) {
                synchronized (p.tiles) { p.pending.remove(key); }
                Log.w(TAG, "tassello", e);
            }
        });
    }
    private volatile int tileGen;

    // ------------------------------------------------------------------ tendina Prima/Dopo

    private void drawCompareUi(Canvas c) {
        float sx = splitX();
        Page p = cur(); if (p == null) return;
        float top = Math.max(0, ty), bot = Math.min(getHeight(), ty + p.fh * scale);
        line.setShadowLayer(6 * dp, 0, 0, 0x88000000);
        c.drawLine(sx, top, sx, bot, line);
        float cy = (top + bot) / 2f;
        Paint knob = new Paint(Paint.ANTI_ALIAS_FLAG); knob.setColor(0xd9ffffff); knob.setShadowLayer(8 * dp, 0, 2 * dp, 0x66000000);
        c.drawCircle(sx, cy, 17 * dp, knob);
        Paint ar = new Paint(Paint.ANTI_ALIAS_FLAG); ar.setColor(0xff1b1626); ar.setStrokeWidth(2.2f * dp); ar.setStrokeCap(Paint.Cap.ROUND);
        c.drawLine(sx - 4 * dp, cy, sx - 9 * dp, cy - 5 * dp, ar); c.drawLine(sx - 4 * dp, cy, sx - 9 * dp, cy + 5 * dp, ar);
        c.drawLine(sx + 4 * dp, cy, sx + 9 * dp, cy - 5 * dp, ar); c.drawLine(sx + 4 * dp, cy, sx + 9 * dp, cy + 5 * dp, ar);
        float ly = Math.max(top, 0) + 96 * dp;
        label(c, cmpLeft, Math.max(imgLeft() + 12 * dp, 12 * dp), ly, false);
        label(c, cmpRight, Math.min(imgLeft() + imgWidth(), getWidth()) - 12 * dp, ly, true);
    }

    private void label(Canvas c, String t, float x, float y, boolean right) {
        float tw = pillText.measureText(t);
        float l = right ? x - tw - 22 * dp : x;
        rf.set(l, y, l + tw + 22 * dp, y + 28 * dp);
        c.drawRoundRect(rf, 14 * dp, 14 * dp, pill);
        c.drawText(t, l + 11 * dp, y + 19 * dp, pillText);
    }

    public void shutdown() {
        closeAll();
        previewExec.shutdownNow();
        tileExec.shutdownNow();
    }
}
