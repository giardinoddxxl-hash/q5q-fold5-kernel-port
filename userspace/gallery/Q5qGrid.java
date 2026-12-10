package org.q5q.gallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RecordingCanvas;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.EdgeEffect;
import android.widget.OverScroller;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Locale;
import java.util.WeakHashMap;

/**
 * M499: griglia della Galleria disegnata direttamente sulla GPU (niente View per cella): sezioni per giorno o mese,
 * pizzico per cambiare colonne, scorrimento con inerzia e bordo elastico, barra di scorrimento rapido con la data,
 * selezione trascinando il dito. Sotto le barre in alto e in basso il contenuto viene sfocato dal vivo (vetro vero:
 * RenderEffect sul RenderNode della griglia, a ogni fotogramma).
 */
public final class Q5qGrid extends View {

    public interface Host {
        int count();
        long id(int i);
        long date(int i);
        boolean video(int i);
        long dur(int i);
        boolean raw(int i);
        boolean fav(int i);
        boolean selected(int i);
        boolean selecting();
        Bitmap thumb(int i, int edge);
        void request(int first, int last, int edge, int dir);
        void onTap(int i, RectF onScreen);
        void onLongPress(int i);
        void onDragSelect(int i, boolean select);
        void onColumns(int cols);
        void onScrolled(float y);
    }

    private final Host host;
    private final float dp;
    private int cols = 4, gap;
    private float topInset, bottomInset, sideInset;
    private float glassTop, glassBottom;
    private float scrollY, maxScroll;
    private final OverScroller scroller;
    private final EdgeEffect edgeTop, edgeBottom;
    private final GestureDetector gd;
    private final ScaleGestureDetector sg;
    private final RenderNode content = new RenderNode("q5q-grid");
    private final RenderNode glassT = new RenderNode("q5q-glass-top");
    private final RenderNode glassB = new RenderNode("q5q-glass-bottom");
    private boolean glassDirty = true;

    // layout: righe (intestazione o fila di celle)
    private int[] rowStart = new int[0], rowCount = new int[0];
    private float[] rowTop = new float[0];
    private boolean[] rowHeader = new boolean[0];
    private String[] rowLabel = new String[0];
    private int rows;
    private float cell, headerH;
    private int[] posRow = new int[0];

    private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint ph = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint head = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint headSub = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgeText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint selTint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbBar = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix mx = new Matrix();
    private final RectF r = new RectF(), cr = new RectF();
    private final WeakHashMap<Bitmap, BitmapShader> shaders = new WeakHashMap<>();
    private final HashMap<Long, Long> appear = new HashMap<>();
    private int edge = 256, lastDir = 1;
    private float radius;

    public Q5qGrid(Context c, Host h) {
        super(c);
        host = h;
        dp = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1, c.getResources().getDisplayMetrics());
        gap = Math.max(2, Math.round(2.5f * dp));
        radius = 7 * dp;
        headerH = 52 * dp;
        scroller = new OverScroller(c);
        scroller.setFriction(0.012f);
        edgeTop = new EdgeEffect(c); edgeBottom = new EdgeEffect(c);
        ph.setColor(0xff17141d);
        head.setColor(0xfff5f1ff); head.setTextSize(19 * dp); head.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        headSub.setColor(0xff9d95ab); headSub.setTextSize(13 * dp);
        badge.setColor(0x7a0b0912);
        badgeText.setColor(Color.WHITE); badgeText.setTextSize(11.5f * dp); badgeText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        selTint.setColor(0x553a2a66);
        ring.setStyle(Paint.Style.STROKE); ring.setStrokeWidth(2.2f * dp);
        thumbBar.setColor(0xccffffff);
        setWillNotDraw(false);
        gd = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) {
                if (!scroller.isFinished()) { scroller.forceFinished(true); flingStopped = true; } else flingStopped = false;
                return true;
            }
            @Override public boolean onSingleTapUp(MotionEvent e) {
                if (flingStopped) return true;
                int i = hit(e.getX(), e.getY());
                if (i >= 0) { RectF s = cellRect(i); host.onTap(i, s); }
                return true;
            }
            @Override public void onLongPress(MotionEvent e) {
                int i = hit(e.getX(), e.getY());
                if (i < 0) return;
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                dragSel = true; dragAnchor = i; dragLast = i; dragValue = !host.selected(i) || !host.selecting();
                dragOrig.clear();
                host.onLongPress(i);
                dragOrig.put(i, !dragValue);
            }
            @Override public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                if (dragSel || scaling) return true;
                scrollBy(dy);
                return true;
            }
            @Override public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                if (dragSel || scaling) return true;
                scroller.fling(0, Math.round(scrollY), 0, Math.round(-vy), 0, 0, 0, Math.round(maxScroll));
                lastDir = vy < 0 ? 1 : -1;
                postInvalidateOnAnimation();
                return true;
            }
        });
        sg = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            float acc;
            @Override public boolean onScaleBegin(ScaleGestureDetector d) { scaling = true; acc = 1f; return true; }
            @Override public boolean onScale(ScaleGestureDetector d) {
                acc *= d.getScaleFactor();
                if (acc > 1.32f && cols > 2) { setColumnsAnchored(cols - 1, d.getFocusY()); acc = 1f; }
                else if (acc < 0.76f && cols < 9) { setColumnsAnchored(cols + 1, d.getFocusY()); acc = 1f; }
                return true;
            }
            @Override public void onScaleEnd(ScaleGestureDetector d) { scaling = false; host.onColumns(cols); }
        });
    }

    private boolean flingStopped, scaling, dragSel, dragValue, fastDrag;
    private int dragAnchor = -1, dragLast = -1;
    private final HashMap<Integer, Boolean> dragOrig = new HashMap<>();
    private long fastShownUntil;

    public void setInsets(float top, float bottom, float side, float gTop, float gBottom) {
        topInset = top; bottomInset = bottom; sideInset = side; glassTop = gTop; glassBottom = gBottom;
        glassDirty = true;
        relayout();
    }

    public int columns() { return cols; }
    public void setColumns(int c) { cols = Math.max(2, Math.min(9, c)); relayout(); }

    private void setColumnsAnchored(int c, float focusY) {
        int anchor = hit(getWidth() / 2f, focusY);
        if (anchor < 0) anchor = firstVisible();
        float off = anchor >= 0 ? cellRect(anchor).top - focusY : 0;
        cols = c;
        relayout();
        if (anchor >= 0 && anchor < posRow.length) {
            scrollY = rowTop[posRow[anchor]] - (focusY + off) + 0;
            clampScroll();
        }
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        invalidate();
    }

    public void dataChanged() { relayout(); invalidate(); }

    public void scrollToItem(int i) {
        if (i < 0 || i >= posRow.length) return;
        float top = rowTop[posRow[i]];
        float vis0 = scrollY + topInset, vis1 = scrollY + getHeight() - bottomInset;
        if (top < vis0 || top + cell > vis1) scrollY = top - topInset - (getHeight() - topInset - bottomInset - cell) / 2f;
        clampScroll();
        invalidate();
    }

    public void scrollToTop() { scroller.forceFinished(true); scrollY = 0; invalidate(); }
    public void smoothToTop() { scroller.startScroll(0, Math.round(scrollY), 0, -Math.round(scrollY), 420); postInvalidateOnAnimation(); }

    public RectF cellRect(int i) {
        if (i < 0 || i >= posRow.length) return null;
        int rw = posRow[i];
        int col = i - rowStart[rw];
        float x = sideInset + gap + col * (cell + gap);
        float y = rowTop[rw] - scrollY;
        return new RectF(x, y, x + cell, y + cell);
    }

    private void relayout() {
        int w = getWidth();
        if (w == 0) return;
        int n = host.count();
        cell = (w - 2 * sideInset - (cols + 1) * gap) / (float) cols;
        int newEdge = Math.min(640, Math.max(192, ((Math.round(cell) + 63) / 64) * 64));
        edge = newEdge;
        boolean byMonth = cols >= 6;
        ArrayList<int[]> rs = new ArrayList<>();
        ArrayList<String> labels = new ArrayList<>();
        Calendar cal = Calendar.getInstance(), now = Calendar.getInstance();
        int i = 0;
        long prevKey = Long.MIN_VALUE;
        while (i < n) {
            long d = host.date(i);
            cal.setTimeInMillis(d);
            long key = byMonth ? cal.get(Calendar.YEAR) * 100L + cal.get(Calendar.MONTH)
                    : cal.get(Calendar.YEAR) * 1000L + cal.get(Calendar.DAY_OF_YEAR);
            if (d <= 0) key = -1;
            if (key != prevKey) {
                rs.add(new int[]{i, 0});
                labels.add(label(cal, now, d, byMonth));
                prevKey = key;
            }
            int start = i, cnt = 0;
            while (i < n && cnt < cols) {
                long dd = host.date(i);
                cal.setTimeInMillis(dd);
                long k2 = byMonth ? cal.get(Calendar.YEAR) * 100L + cal.get(Calendar.MONTH)
                        : cal.get(Calendar.YEAR) * 1000L + cal.get(Calendar.DAY_OF_YEAR);
                if (dd <= 0) k2 = -1;
                if (k2 != prevKey) break;
                cnt++; i++;
            }
            rs.add(new int[]{start, cnt});
            labels.add(null);
        }
        rows = rs.size();
        rowStart = new int[rows]; rowCount = new int[rows]; rowTop = new float[rows];
        rowHeader = new boolean[rows]; rowLabel = new String[rows];
        posRow = new int[n];
        float y = topInset + 4 * dp;
        for (int k = 0; k < rows; k++) {
            int[] e = rs.get(k);
            rowStart[k] = e[0]; rowCount[k] = e[1];
            rowLabel[k] = labels.get(k);
            rowHeader[k] = labels.get(k) != null;
            rowTop[k] = y;
            if (rowHeader[k]) y += headerH;
            else {
                for (int j = 0; j < e[1]; j++) posRow[e[0] + j] = k;
                y += cell + gap;
            }
        }
        float total = y + bottomInset + 12 * dp;
        maxScroll = Math.max(0, total - getHeight());
        clampScroll();
    }

    private static final String[] MESI = {"gennaio", "febbraio", "marzo", "aprile", "maggio", "giugno", "luglio",
            "agosto", "settembre", "ottobre", "novembre", "dicembre"};
    private static final String[] GIORNI = {"domenica", "lunedì", "martedì", "mercoledì", "giovedì", "venerdì", "sabato"};

    private static String label(Calendar c, Calendar now, long d, boolean byMonth) {
        if (d <= 0) return "Senza data";
        int y = c.get(Calendar.YEAR);
        if (byMonth) {
            String m = MESI[c.get(Calendar.MONTH)];
            m = Character.toUpperCase(m.charAt(0)) + m.substring(1);
            return y == now.get(Calendar.YEAR) ? m : m + " " + y;
        }
        int diff = (now.get(Calendar.YEAR) - y) * 366 + now.get(Calendar.DAY_OF_YEAR) - c.get(Calendar.DAY_OF_YEAR);
        if (diff == 0) return "Oggi";
        if (diff == 1) return "Ieri";
        String g = GIORNI[c.get(Calendar.DAY_OF_WEEK) - 1];
        String s = (diff < 7 ? Character.toUpperCase(g.charAt(0)) + g.substring(1) + " " : "")
                + c.get(Calendar.DAY_OF_MONTH) + " " + MESI[c.get(Calendar.MONTH)];
        return y == now.get(Calendar.YEAR) ? s : s + " " + y;
    }

    private void clampScroll() {
        if (scrollY > maxScroll) scrollY = maxScroll;
        if (scrollY < 0) scrollY = 0;
    }

    private void scrollBy(float dy) {
        float ny = scrollY + dy;
        if (ny < 0) ny = 0;
        else if (ny > maxScroll) ny = maxScroll;
        if (dy != 0) lastDir = dy > 0 ? 1 : -1;
        scrollY = ny;
        fastShownUntil = SystemClock.uptimeMillis() + 1300;
        host.onScrolled(scrollY);
        invalidate();
    }

    private int firstVisible() {
        int k = rowAt(scrollY + topInset);
        for (; k < rows; k++) if (!rowHeader[k] && rowCount[k] > 0) return rowStart[k];
        return -1;
    }

    private int rowAt(float y) {
        int lo = 0, hi = rows - 1, ans = 0;
        while (lo <= hi) {
            int m = (lo + hi) >>> 1;
            if (rowTop[m] <= y) { ans = m; lo = m + 1; } else hi = m - 1;
        }
        return ans;
    }

    public int hit(float x, float y) {
        if (rows == 0) return -1;
        float cy = y + scrollY;
        int k = rowAt(cy);
        if (rowHeader[k]) return -1;
        if (cy > rowTop[k] + cell) return -1;
        float cx = x - sideInset - gap;
        if (cx < 0) return -1;
        int col = (int) (cx / (cell + gap));
        if (col >= rowCount[k] || cx - col * (cell + gap) > cell) return -1;
        return rowStart[k] + col;
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        glassDirty = true;
        edgeTop.setSize(w, h); edgeBottom.setSize(w, h);
        relayout();
    }

    // ------------------------------------------------------------------ scorrimento rapido (bordo destro)

    private float fastX() { return getWidth() - sideInset - 26 * dp; }

    private boolean onFastBar(MotionEvent e) {
        return maxScroll > getHeight() * 2 && e.getX() > getWidth() - sideInset - 44 * dp
                && SystemClock.uptimeMillis() < fastShownUntil;
    }

    private void fastTo(float y) {
        float t0 = topInset + 10 * dp, t1 = getHeight() - bottomInset - 60 * dp;
        float f = Math.max(0, Math.min(1, (y - t0) / Math.max(1, t1 - t0)));
        scrollY = f * maxScroll;
        fastShownUntil = SystemClock.uptimeMillis() + 1300;
        host.onScrolled(scrollY);
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN && onFastBar(e)) {
            fastDrag = true; scroller.forceFinished(true);
            getParent().requestDisallowInterceptTouchEvent(true);
        }
        if (fastDrag) {
            fastTo(e.getY());
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) fastDrag = false;
            return true;
        }
        sg.onTouchEvent(e);
        if (dragSel && a == MotionEvent.ACTION_MOVE) {
            int i = hit(e.getX(), e.getY());
            if (i >= 0 && i != dragLast) {
                int lo = Math.min(dragAnchor, i), hi = Math.max(dragAnchor, i);
                int plo = Math.min(dragAnchor, dragLast), phi = Math.max(dragAnchor, dragLast);
                // celle uscite dall'intervallo: tornano come prima del trascinamento
                for (int j = plo; j <= phi; j++) if (j < lo || j > hi) {
                    Boolean o = dragOrig.get(j);
                    if (o != null) host.onDragSelect(j, o);
                }
                for (int j = lo; j <= hi; j++) {
                    if (!dragOrig.containsKey(j)) dragOrig.put(j, host.selected(j));
                    host.onDragSelect(j, dragValue);
                }
                if (Math.abs(i - dragLast) >= 1) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                dragLast = i;
                invalidate();
            }
            // scorrimento automatico vicino ai bordi
            if (e.getY() < topInset + 40 * dp) scrollBy(-14 * dp);
            else if (e.getY() > getHeight() - bottomInset - 40 * dp) scrollBy(14 * dp);
        }
        if (!sg.isInProgress()) gd.onTouchEvent(e);
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            dragSel = false;
            postInvalidateOnAnimation();
        }
        return true;
    }

    // ------------------------------------------------------------------ disegno

    @Override public void computeScroll() {
        if (scroller.computeScrollOffset()) {
            float ny = scroller.getCurrY();
            if (ny < 0 || ny > maxScroll) {
                scroller.forceFinished(true);
                ny = Math.max(0, Math.min(maxScroll, ny));
            }
            scrollY = ny;
            fastShownUntil = SystemClock.uptimeMillis() + 1300;
            host.onScrolled(scrollY);
            postInvalidateOnAnimation();
        }
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (!c.isHardwareAccelerated()) { drawContent(c); return; }
        content.setPosition(0, 0, w, h);
        RecordingCanvas rc = content.beginRecording(w, h);
        drawContent(rc);
        content.endRecording();
        c.drawRenderNode(content);
        if (glassDirty) {
            float blur = 34 * dp;
            RenderEffect fx = RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.DECAL);
            glassT.setPosition(0, 0, w, Math.max(1, Math.round(glassTop)));
            glassT.setRenderEffect(fx);
            RecordingCanvas t = glassT.beginRecording(w, Math.max(1, Math.round(glassTop)));
            t.drawRenderNode(content);
            glassT.endRecording();
            int gb = Math.max(1, Math.round(glassBottom));
            glassB.setPosition(0, h - gb, w, h);
            glassB.setRenderEffect(fx);
            RecordingCanvas b = glassB.beginRecording(w, gb);
            b.translate(0, -(h - gb));
            b.drawRenderNode(content);
            glassB.endRecording();
            glassDirty = false;
        }
        if (glassTop > 0) c.drawRenderNode(glassT);
        if (glassBottom > 0) c.drawRenderNode(glassB);
        // barra di scorrimento rapido
        long now = SystemClock.uptimeMillis();
        if (maxScroll > h * 2 && (now < fastShownUntil || fastDrag)) {
            float t0 = topInset + 10 * dp, t1 = h - bottomInset - 60 * dp;
            float y = t0 + (t1 - t0) * (scrollY / maxScroll);
            float x = fastX();
            r.set(x, y, x + 6 * dp, y + 48 * dp);
            c.drawRoundRect(r, 3 * dp, 3 * dp, thumbBar);
            if (fastDrag) {
                int k = rowAt(scrollY + topInset + 1);
                String lab = null;
                for (int j = k; j >= 0; j--) if (rowHeader[j]) { lab = rowLabel[j]; break; }
                if (lab != null) {
                    float tw = badgeText.measureText(lab) * 1.25f;
                    r.set(x - tw - 34 * dp, y + 4 * dp, x - 12 * dp, y + 44 * dp);
                    Paint p = new Paint(Paint.ANTI_ALIAS_FLAG); p.setColor(0xe6221c2e);
                    c.drawRoundRect(r, 20 * dp, 20 * dp, p);
                    Paint tp = new Paint(badgeText); tp.setTextSize(14 * dp);
                    c.drawText(lab, r.left + 11 * dp, r.centerY() + 5 * dp, tp);
                }
            }
            postInvalidateDelayed(120);
        }
    }

    private void drawContent(Canvas c) {
        int h = getHeight();
        if (rows == 0) return;
        float y0 = scrollY, y1 = scrollY + h;
        int k0 = rowAt(y0);
        int first = -1, last = -1;
        long now = SystemClock.uptimeMillis();
        boolean fading = false;
        boolean selecting = host.selecting();
        for (int k = k0; k < rows && rowTop[k] < y1; k++) {
            float top = rowTop[k] - scrollY;
            if (rowHeader[k]) {
                c.drawText(rowLabel[k], sideInset + gap + 6 * dp, top + headerH - 16 * dp, head);
                continue;
            }
            for (int j = 0; j < rowCount[k]; j++) {
                int i = rowStart[k] + j;
                if (first < 0) first = i;
                last = i;
                float x = sideInset + gap + j * (cell + gap);
                cr.set(x, top, x + cell, top + cell);
                Bitmap b = host.thumb(i, edge);
                if (b == null || b.isRecycled()) {
                    c.drawRoundRect(cr, radius, radius, ph);
                } else {
                    long id = host.id(i);
                    Long t0 = appear.get(id);
                    if (t0 == null) { t0 = now; appear.put(id, t0); }
                    float al = Math.min(1f, (now - t0) / 140f);
                    if (al < 1f) { fading = true; c.drawRoundRect(cr, radius, radius, ph); }
                    BitmapShader s = shaders.get(b);
                    if (s == null) { s = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); shaders.put(b, s); }
                    float sc = Math.max(cell / b.getWidth(), cell / b.getHeight());
                    mx.setScale(sc, sc);
                    mx.postTranslate(x + (cell - b.getWidth() * sc) / 2f, top + (cell - b.getHeight() * sc) / 2f);
                    s.setLocalMatrix(mx);
                    bmpPaint.setShader(s);
                    bmpPaint.setAlpha(Math.round(al * 255));
                    c.drawRoundRect(cr, radius, radius, bmpPaint);
                    bmpPaint.setShader(null);
                }
                // badge
                float bx = cr.left + 6 * dp, by = cr.bottom - 6 * dp;
                if (host.video(i)) bx = pill(c, "▶ " + dur(host.dur(i)), bx, by);
                if (host.raw(i)) bx = pill(c, "RAW", bx, by);
                if (host.fav(i)) pill(c, "♥", cr.right - 6 * dp - badgeText.measureText("♥") - 12 * dp, cr.top + 6 * dp + 20 * dp);
                if (selecting) {
                    boolean on = host.selected(i);
                    if (on) c.drawRoundRect(cr, radius, radius, selTint);
                    float cx = cr.left + 16 * dp, cy = cr.top + 16 * dp, rr = 9.5f * dp;
                    ring.setColor(on ? 0xffffffff : 0xddffffff);
                    if (on) {
                        Paint f = new Paint(Paint.ANTI_ALIAS_FLAG); f.setColor(0xff8b5cf6);
                        c.drawCircle(cx, cy, rr, f);
                        Paint ck = new Paint(Paint.ANTI_ALIAS_FLAG); ck.setColor(Color.WHITE); ck.setStyle(Paint.Style.STROKE);
                        ck.setStrokeWidth(2.2f * dp); ck.setStrokeCap(Paint.Cap.ROUND);
                        c.drawLine(cx - 4 * dp, cy, cx - 1 * dp, cy + 3.5f * dp, ck);
                        c.drawLine(cx - 1 * dp, cy + 3.5f * dp, cx + 4.5f * dp, cy - 3.5f * dp, ck);
                    }
                    c.drawCircle(cx, cy, rr, ring);
                }
            }
        }
        if (first >= 0) host.request(first, last, edge, lastDir);
        if (fading) postInvalidateOnAnimation();
    }

    private float pill(Canvas c, String t, float x, float by) {
        float tw = badgeText.measureText(t);
        r.set(x, by - 20 * dp, x + tw + 12 * dp, by);
        RectF save = new RectF(r);
        c.drawRoundRect(save, 10 * dp, 10 * dp, badge);
        c.drawText(t, x + 6 * dp, by - 6 * dp, badgeText);
        return save.right + 4 * dp;
    }

    static String dur(long ms) {
        long s = ms / 1000;
        return s >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                : String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }
}
