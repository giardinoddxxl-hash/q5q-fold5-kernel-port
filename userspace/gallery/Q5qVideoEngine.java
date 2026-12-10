package org.q5q.gallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.GLES30;
import android.os.Handler;
import android.os.HandlerThread;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * M500: motore di esportazione dell'editor video. Tutto su GPU e senza copie: decodificatore -> SurfaceTexture ->
 * shader -> superficie d'ingresso del codificatore (la via che i codec Qualcomm gestiscono bene; la lettura dei
 * fotogrammi in memoria poteva bloccare il codec). Parti multiple (taglia/dividi), velocita' con audio a intonazione
 * invariata (WSOLA), cambio fotogrammi al secondo (scelta, fusione o interpolazione con flusso ottico), stabilizzazione
 * (moto globale levigato + ritaglio), risoluzione fino a 4K, HEVC o H.264, testo, dissolvenze, volume.
 */
final class Q5qVideoEngine {
    /** M501: codificatore scelto per nome (prove), null = automatico */
    static volatile String sEncoderName;

    static final String ENCODER = "c2.android.avc.encoder";

    /** M501: la dimensione piu' grande (stesse proporzioni, multipli di 16) che il codificatore accetta davvero */
    static int[] adatta(int w, int h) {
        try {
            MediaCodecInfo.VideoCapabilities vc = null;
            for (MediaCodecInfo ci : new android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).getCodecInfos())
                if (ci.isEncoder() && ci.getName().equals(sEncoderName != null ? sEncoderName : ENCODER))
                    vc = ci.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).getVideoCapabilities();
            if (vc == null || vc.isSizeSupported(w, h)) return new int[]{w, h};
            // lato lungo dal massimo verso il basso, passo 2 px: la dimensione valida piu' grande con le stesse proporzioni
            boolean wl = w >= h; int big = wl ? w : h, sml = wl ? h : w;
            for (int L = big & ~1; L >= 64; L -= 2) {
                int S = Math.max(2, Math.round(L * (float) sml / big) & ~1);
                int ww = wl ? L : S, hh = wl ? S : L;
                if (vc.isSizeSupported(ww, hh)) return new int[]{ww, hh};
            }
        } catch (Throwable t) { Log.w(TAG, "capacita' del codificatore", t); }
        return new int[]{w, h};
    }

    /** lato corto massimo che si puo' esportare con queste proporzioni (per mostrare solo le risoluzioni valide) */
    static int latoCortoMassimo(int w, int h) {
        int big = Math.max(w, h) * 4, sml = Math.min(w, h) * 4;
        int[] f = adatta(w >= h ? big : sml, w >= h ? sml : big);
        return Math.min(f[0], f[1]);
    }

    private static final String TAG = "Q5qVideoEngine";

    // ================================================================== parametri del progetto

    static final String[] FILTRI = {"Nessuno", "Vivido", "Cinema", "Caldo", "Freddo", "Bianco e nero", "Vintage", "Notte", "Pastello", "Teal & Orange"};
    // esposizione, contrasto, saturazione, calore, tinta, vignetta, grana, vividezza
    private static final float[][] PRESET = {
            {0, 0, 0, 0, 0, 0, 0, 0},
            {0.05f, 0.15f, 0.20f, 0.05f, 0, 0, 0, 0.35f},
            {-0.05f, 0.22f, -0.12f, 0.08f, -0.04f, 0.35f, 0.25f, 0.1f},
            {0.03f, 0.05f, 0.05f, 0.35f, 0.05f, 0.1f, 0, 0.1f},
            {0, 0.05f, 0, -0.35f, 0, 0.1f, 0, 0.05f},
            {0, 0.18f, -1f, 0, 0, 0.25f, 0.2f, 0},
            {0.05f, -0.12f, -0.3f, 0.25f, 0.06f, 0.45f, 0.45f, 0},
            {0.25f, 0.1f, -0.15f, -0.15f, 0, 0.2f, 0, 0},
            {0.1f, -0.25f, -0.2f, 0.1f, 0.08f, 0, 0, 0.2f},
            {0, 0.2f, 0.1f, 0.15f, -0.15f, 0.2f, 0, 0.35f},
    };

    static final class P {
        ArrayList<long[]> seg = new ArrayList<>();      // parti tenute [inizio, fine] in microsecondi della sorgente
        float speed = 1f; boolean keepPitch = true;
        int rot; boolean flip;
        float cl = 0, ct = 0, cr = 1, cb = 1;           // ritaglio (frazioni dell'immagine gia' ruotata)
        float expo, bright, contrast, sat, vib, warm, tint, vig, grain; int filter;
        float sharp, den;
        int outShort;                                    // 0 originale, altrimenti lato corto (720, 1080, 1440, 2160)
        int outFps;                                      // 0 originale
        int fpsMode = 2;                                 // 0 scelta, 1 fusione, 2 interpolazione col flusso
        boolean stab; float stabAmt = 0.6f;
        String text = ""; float textY = 0.84f, textSize = 1f; int textColor = Color.WHITE; float textSecs;
        boolean mute; float volume = 1f; float fadeIn, fadeOut;
        boolean hevc = false; int quality = 2;            // 0 compatta, 1 bilanciata, 2 alta, 3 massima

        P copy() {
            P p = new P();
            for (long[] s : seg) p.seg.add(new long[]{s[0], s[1]});
            p.speed = speed; p.keepPitch = keepPitch; p.rot = rot; p.flip = flip;
            p.cl = cl; p.ct = ct; p.cr = cr; p.cb = cb;
            p.expo = expo; p.bright = bright; p.contrast = contrast; p.sat = sat; p.vib = vib; p.warm = warm; p.tint = tint;
            p.vig = vig; p.grain = grain; p.filter = filter; p.sharp = sharp; p.den = den;
            p.outShort = outShort; p.outFps = outFps; p.fpsMode = fpsMode; p.stab = stab; p.stabAmt = stabAmt;
            p.text = text; p.textY = textY; p.textSize = textSize; p.textColor = textColor; p.textSecs = textSecs;
            p.mute = mute; p.volume = volume; p.fadeIn = fadeIn; p.fadeOut = fadeOut; p.hevc = hevc; p.quality = quality;
            return p;
        }

        long keptUs() { long t = 0; for (long[] s : seg) t += s[1] - s[0]; return t; }
        long outUs() { return (long) (keptUs() / speed); }
    }

    // ================================================================== matrici condivise con l'anteprima

    /** colore: esposizione, luminosita', contrasto, saturazione, calore, tinta (piu' il filtro scelto) */
    static void colore(P p, float[] cm, float[] co, float[] extra) {
        float[] f = PRESET[Math.max(0, Math.min(PRESET.length - 1, p.filter))];
        float expo = p.expo + f[0], ct = p.contrast + f[1], sat = p.sat + f[2], warm = p.warm + f[3], tint = p.tint + f[4];
        ColorMatrix m = new ColorMatrix();
        float ev = (float) Math.pow(2, expo * 1.5f);
        m.setScale(ev, ev, ev, 1f);
        float br = p.bright * 60f;
        m.postConcat(new ColorMatrix(new float[]{1, 0, 0, 0, br, 0, 1, 0, 0, br, 0, 0, 1, 0, br, 0, 0, 0, 1, 0}));
        float k = 1f + ct * 0.7f, off = 128f * (1f - k);
        m.postConcat(new ColorMatrix(new float[]{k, 0, 0, 0, off, 0, k, 0, 0, off, 0, 0, k, 0, off, 0, 0, 0, 1, 0}));
        ColorMatrix s = new ColorMatrix(); s.setSaturation(Math.max(0f, 1f + sat)); m.postConcat(s);
        m.postConcat(new ColorMatrix(new float[]{1 + 0.14f * warm, 0, 0, 0, 0, 0, 1 - 0.12f * tint + 0.02f * warm, 0, 0, 0,
                0, 0, 1 - 0.16f * warm, 0, 0, 0, 0, 0, 1, 0}));
        float[] a = m.getArray();
        for (int r = 0; r < 4; r++) {
            for (int c = 0; c < 4; c++) cm[c * 4 + r] = a[r * 5 + c];
            co[r] = a[r * 5 + 4] / 255f;
        }
        extra[0] = p.vib + f[7];
        extra[1] = Math.min(1f, p.vig + f[5]);
        extra[2] = Math.min(1f, p.grain + f[6]);
    }

    /** misure dell'immagine come appare (rotazione del file + scelta) e dopo il ritaglio */
    static int[] dims(P p, int srcW, int srcH, int srcRot) {
        int r = (srcRot + p.rot) % 360;
        int dw = r % 180 == 0 ? srcW : srcH, dh = r % 180 == 0 ? srcH : srcW;
        return new int[]{dw, dh, Math.max(2, Math.round(dw * (p.cr - p.cl))), Math.max(2, Math.round(dh * (p.cb - p.ct)))};
    }

    /** uv di uscita (GL) -> uv della sorgente (GL), per righe; sx, sy, z: stabilizzazione (uv della sorgente) */
    static void uvMatrix(P p, int srcRot, float sx, float sy, float z, float[] out) {
        int r = (srcRot + p.rot) % 360;
        // uscita GL -> immagine (y in giu')
        float[] m = {1, 0, 0, 0, -1, 1, 0, 0, 1};
        // ritaglio
        m = mul(new float[]{p.cr - p.cl, 0, p.cl, 0, p.cb - p.ct, p.ct, 0, 0, 1}, m);
        // specchio
        if (p.flip) m = mul(new float[]{-1, 0, 1, 0, 1, 0, 0, 0, 1}, m);
        // rotazione inversa (immagine mostrata -> immagine del file)
        float[] ri;
        switch (r) {
            case 90: ri = new float[]{0, 1, 0, -1, 0, 1, 0, 0, 1}; break;
            case 180: ri = new float[]{-1, 0, 1, 0, -1, 1, 0, 0, 1}; break;
            case 270: ri = new float[]{0, -1, 1, 1, 0, 0, 0, 0, 1}; break;
            default: ri = new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        }
        m = mul(ri, m);
        // immagine -> GL
        m = mul(new float[]{1, 0, 0, 0, -1, 1, 0, 0, 1}, m);
        // stabilizzazione (ingrandimento al centro + spostamento)
        float iz = 1f / z;
        m = mul(new float[]{iz, 0, 0.5f - 0.5f * iz + sx, 0, iz, 0.5f - 0.5f * iz + sy, 0, 0, 1}, m);
        System.arraycopy(m, 0, out, 0, 9);
    }

    private static float[] mul(float[] a, float[] b) {
        float[] c = new float[9];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) {
            float s = 0; for (int k = 0; k < 3; k++) s += a[i * 3 + k] * b[k * 3 + j];
            c[i * 3 + j] = s;
        }
        return c;
    }

    /** testo come bitmap con ombra; rect in uv di uscita (GL) */
    static Bitmap testo(P p, int outW, int outH, float[] rect) {
        if (p.text == null || p.text.trim().isEmpty()) return null;
        float sz = Math.min(outW, outH) * 0.065f * p.textSize;
        TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        tp.setTextSize(sz); tp.setColor(p.textColor);
        tp.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tp.setShadowLayer(sz * 0.12f, 0, sz * 0.05f, 0xcc000000);
        int maxW = Math.round(outW * 0.9f);
        StaticLayout sl = StaticLayout.Builder.obtain(p.text, 0, p.text.length(), tp, maxW).setAlignment(Layout.Alignment.ALIGN_CENTER).build();
        int bw = maxW, bh = Math.max(1, sl.getHeight() + Math.round(sz * 0.4f));
        Bitmap b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.translate(0, sz * 0.2f);
        sl.draw(c);
        float w = bw / (float) outW, h = bh / (float) outH;
        float cy = 1f - p.textY;
        rect[0] = 0.5f - w / 2; rect[2] = 0.5f + w / 2;
        rect[1] = Math.max(0, cy - h / 2); rect[3] = Math.min(1, rect[1] + h);
        return b;
    }

    // ================================================================== esportazione

    interface Progress { void on(String fase, float f); }

    volatile boolean cancel;

    String export(Context ctx, Uri uri, String path, P p, FileDescriptor out, Progress prog) throws Exception {
        long t0 = System.currentTimeMillis();
        MediaExtractor probe = extractor(ctx, uri, path);
        int vt = -1, at = -1;
        for (int i = 0; i < probe.getTrackCount(); i++) {
            String m = probe.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (m == null) continue;
            if (m.startsWith("video/") && vt < 0) vt = i; else if (m.startsWith("audio/") && at < 0) at = i;
        }
        if (vt < 0) { probe.release(); throw new IllegalStateException("nessuna traccia video"); }
        MediaFormat vf = probe.getTrackFormat(vt);
        int srcW = vf.getInteger(MediaFormat.KEY_WIDTH), srcH = vf.getInteger(MediaFormat.KEY_HEIGHT);
        int srcRot = vf.containsKey(MediaFormat.KEY_ROTATION) ? vf.getInteger(MediaFormat.KEY_ROTATION) : 0;
        float srcFps = vf.containsKey(MediaFormat.KEY_FRAME_RATE) ? vf.getInteger(MediaFormat.KEY_FRAME_RATE) : 30f;
        probe.release();
        if (srcFps < 5 || srcFps > 480) srcFps = 30;

        // 1) audio (prima, in memoria: pochi MB)
        List<Object[]> audio = new ArrayList<>();
        MediaFormat[] audioFmt = new MediaFormat[1];
        if (at >= 0 && !p.mute && p.volume > 0.001f) {
            try { audio(ctx, uri, path, at, p, audio, audioFmt, prog); }
            catch (Throwable e) { Log.w(TAG, "audio escluso", e); audio.clear(); audioFmt[0] = null; }
        }
        if (cancel) throw new InterruptedException("annullato");

        // 2) stabilizzazione: moto globale fotogramma per fotogramma
        float[][] stab = null;
        if (p.stab) stab = analizza(ctx, uri, path, vt, p, srcW, srcH, prog);
        if (cancel) throw new InterruptedException("annullato");

        // 3) video
        int[] d = dims(p, srcW, srcH, srcRot);
        int ow = d[2], oh = d[3];
        if (p.outShort > 0) {
            float k = p.outShort / (float) Math.min(ow, oh);
            ow = Math.round(ow * k); oh = Math.round(oh * k);
        }
        float cap = Math.max(ow, oh) > 3840 ? 3840f / Math.max(ow, oh) : 1f;
        ow = Math.max(16, Math.round(ow * cap) & ~1); oh = Math.max(16, Math.round(oh * cap) & ~1);
        int[] fit = adatta(ow, oh);
        if (fit[0] != ow || fit[1] != oh) Log.i(TAG, "dimensione " + ow + "x" + oh + " oltre il codificatore: " + fit[0] + "x" + fit[1]);
        ow = fit[0]; oh = fit[1];
        float tfps = p.outFps > 0 ? p.outFps : Math.round(srcFps);
        String info = video(ctx, uri, path, vt, p, srcW, srcH, srcRot, ow, oh, tfps, stab, audio, audioFmt[0], out, prog);
        return String.format(Locale.ITALY, "%s in %.1f s", info, (System.currentTimeMillis() - t0) / 1000f);
    }

    private static MediaExtractor extractor(Context ctx, Uri uri, String path) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        if (path != null && new File(path).canRead()) ex.setDataSource(path); else ex.setDataSource(ctx, uri, null);
        return ex;
    }

    // ------------------------------------------------------------------ decodifica su texture (condivisa)

    private interface FrameSink { void frame(int seg, long ptsUs, boolean first) throws Exception; }

    private final Object frameLock = new Object();
    private boolean frameReady;

    /** decodifica le parti scelte sulla SurfaceTexture; per ogni fotogramma tenuto chiama sink (texture aggiornata) */
    private void decodifica(Context ctx, Uri uri, String path, int vt, P p, SurfaceTexture st, Surface surface, FrameSink sink, Progress prog, String fase) throws Exception {
        MediaExtractor ex = extractor(ctx, uri, path);
        ex.selectTrack(vt);
        MediaFormat f = ex.getTrackFormat(vt);
        MediaCodec dec = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
        dec.configure(f, surface, null, 0);
        dec.start();
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        long total = Math.max(1, p.keptUs()), doneBefore = 0;
        float[] tm = new float[16];
        try {
            for (int si = 0; si < p.seg.size(); si++) {
                long s = p.seg.get(si)[0], e = p.seg.get(si)[1];
                ex.seekTo(s, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                if (si > 0) dec.flush();
                boolean inEos = false, outEos = false, first = true;
                while (!outEos) {
                    if (cancel) throw new InterruptedException("annullato");
                    if (!inEos) {
                        int ii = dec.dequeueInputBuffer(4000);
                        if (ii >= 0) {
                            int n = ex.readSampleData(dec.getInputBuffer(ii), 0);
                            long t = ex.getSampleTime();
                            if (n < 0 || t > e + 200_000) { dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true; }
                            else { dec.queueInputBuffer(ii, 0, n, t, 0); ex.advance(); }
                        }
                    }
                    int oi = dec.dequeueOutputBuffer(bi, 4000);
                    if (oi >= 0) {
                        boolean keep = bi.size > 0 && bi.presentationTimeUs >= s && bi.presentationTimeUs <= e;
                        if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEos = true;
                        synchronized (frameLock) { frameReady = false; }
                        dec.releaseOutputBuffer(oi, keep);
                        if (keep) {
                            synchronized (frameLock) {
                                long until = System.currentTimeMillis() + 2500;
                                while (!frameReady && System.currentTimeMillis() < until) frameLock.wait(50);
                                if (!frameReady) throw new IllegalStateException("fotogramma non arrivato dal decodificatore");
                            }
                            st.updateTexImage();
                            sink.frame(si, bi.presentationTimeUs, first);
                            first = false;
                            if (prog != null) prog.on(fase, Math.min(1f, (doneBefore + bi.presentationTimeUs - s) / (float) total));
                        }
                    }
                }
                doneBefore += e - s;
            }
        } finally {
            try { dec.stop(); } catch (Throwable ignored) { }
            dec.release(); ex.release();
        }
    }

    private SurfaceTexture superficie(int oes, HandlerThread ht) {
        SurfaceTexture st = new SurfaceTexture(oes);
        st.setOnFrameAvailableListener(t -> { synchronized (frameLock) { frameReady = true; frameLock.notifyAll(); } }, new Handler(ht.getLooper()));
        return st;
    }

    // ------------------------------------------------------------------ stabilizzazione

    private float[][] analizza(Context ctx, Uri uri, String path, int vt, P p, int srcW, int srcH, Progress prog) throws Exception {
        HandlerThread ht = new HandlerThread("q5q-vstab"); ht.start();
        Q5qVideoGl gl = new Q5qVideoGl(null, false);
        gl.init();
        int oes = Q5qVideoGl.oesTexture();
        SurfaceTexture st = superficie(oes, ht);
        Surface sf = new Surface(st);
        int fw = 256, fh = Math.max(16, Math.round(256f * srcH / srcW)) & ~7;
        Q5qVideoGl.Fbo full = new Q5qVideoGl.Fbo(Math.min(srcW, 1280), Math.round(Math.min(srcW, 1280) * srcH / (float) srcW));
        Q5qVideoGl.Fbo small = new Q5qVideoGl.Fbo(fw, fh);
        ByteBuffer tmp = ByteBuffer.allocateDirect(fw * fh * 4).order(ByteOrder.nativeOrder());
        final byte[][] luma = {new byte[fw * fh], new byte[fw * fh]};
        final List<float[]> mot = new ArrayList<>();
        final List<Integer> cuts = new ArrayList<>();
        float[] tm = new float[16];
        try {
            decodifica(ctx, uri, path, vt, p, st, sf, (seg, pts, first) -> {
                st.getTransformMatrix(tm);
                gl.oesToFbo(oes, tm, full);
                gl.copy(full.tex, small);
                byte[] t = luma[0]; luma[0] = luma[1]; luma[1] = t;
                gl.readLuma(small, tmp, luma[1]);
                float[] g = new float[2];
                if (!first) Q5qVideoGl.flow(luma[0], luma[1], fw, fh, g);
                else cuts.add(mot.size());
                mot.add(new float[]{g[0] / fw, g[1] / fh});
            }, prog, "Stabilizzazione: analisi del movimento");
        } finally {
            full.release(); small.release();
            sf.release(); st.release(); gl.release(); ht.quitSafely();
        }
        int n = mot.size();
        float[] tx = new float[n], ty = new float[n];
        for (int i = 1; i < n; i++) {
            boolean cut = cuts.contains(i);
            tx[i] = cut ? tx[i - 1] : tx[i - 1] + mot.get(i)[0];
            ty[i] = cut ? ty[i - 1] : ty[i - 1] + mot.get(i)[1];
        }
        int R = Math.round(8 + 40 * p.stabAmt);
        float[][] c = new float[3][n];
        float mx = 0;
        for (int i = 0; i < n; i++) {
            float sx = 0, sy = 0; int k = 0;
            for (int j = Math.max(0, i - R); j <= Math.min(n - 1, i + R); j++) { sx += tx[j]; sy += ty[j]; k++; }
            c[0][i] = tx[i] - sx / k; c[1][i] = ty[i] - sy / k;
            mx = Math.max(mx, Math.max(Math.abs(c[0][i]), Math.abs(c[1][i])));
        }
        float z = Math.min(1.22f, 1f + 2f * Math.min(mx, 0.11f) + 0.02f);
        float lim = (1f - 1f / z) / 2f;
        for (int i = 0; i < n; i++) {
            c[0][i] = Math.max(-lim, Math.min(lim, c[0][i]));
            c[1][i] = Math.max(-lim, Math.min(lim, c[1][i]));
            c[2][i] = z;
        }
        Log.i(TAG, "stabilizzazione: " + n + " fotogrammi, ingrandimento " + z);
        return c;
    }

    // ------------------------------------------------------------------ video

    private String video(Context ctx, Uri uri, String path, int vt, P p, int srcW, int srcH, int srcRot, int ow, int oh, float tfps,
                         float[][] stab, List<Object[]> audio, MediaFormat audioFmt, FileDescriptor out, Progress prog) throws Exception {
        String mime = p.hevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        float bpp = new float[]{0.06f, 0.10f, 0.16f, 0.26f}[Math.max(0, Math.min(3, p.quality))] * (p.hevc ? 0.7f : 1f);
        int br = (int) Math.min(200_000_000L, Math.max(2_000_000L, (long) (ow * (long) oh * tfps * bpp)));
        MediaFormat ef = MediaFormat.createVideoFormat(mime, ow, oh);
        ef.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        ef.setInteger(MediaFormat.KEY_BIT_RATE, br);
        ef.setInteger(MediaFormat.KEY_FRAME_RATE, Math.round(tfps));
        ef.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        if (p.quality >= 2) ef.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        // M501: i codificatori hardware v4l2 (iris) non restituiscono dati con ingresso da superficie (si blocca al
        // primo fotogramma); il codificatore software H.264 e' affidabile e piu' veloce del tempo reale in 1080p.
        String encName = sEncoderName;
        if (encName == null) {
            mime = MediaFormat.MIMETYPE_VIDEO_AVC;
            ef.setString(MediaFormat.KEY_MIME, mime);
            encName = ENCODER;
        }
        MediaCodec enc;
        try { enc = MediaCodec.createByCodecName(encName); }
        catch (Throwable e) { Log.w(TAG, encName + " assente: " + e); enc = MediaCodec.createEncoderByType(mime); }
        try { enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); }
        catch (Throwable e) {
            enc.release();
            Log.w(TAG, mime + " " + ow + "x" + oh + " rifiutato, ripiego H.264: " + e);
            mime = MediaFormat.MIMETYPE_VIDEO_AVC;
            ef.setString(MediaFormat.KEY_MIME, mime);
            enc = MediaCodec.createEncoderByType(mime);
            enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        Surface encIn = enc.createInputSurface();
        enc.start();
        Log.i(TAG, "codificatore " + enc.getName() + " " + ow + "x" + oh + " " + tfps + " fps " + br / 1000 + " kbit/s");
        MediaMuxer mux = new MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        HandlerThread ht = new HandlerThread("q5q-vexp"); ht.start();
        Q5qVideoGl gl = new Q5qVideoGl(encIn, true);
        gl.init();
        int oes = Q5qVideoGl.oesTexture();
        SurfaceTexture st = superficie(oes, ht);
        Surface sf = new Surface(st);
        int fw = Math.min(srcW, 3840), fh = Math.round(fw * srcH / (float) srcW) & ~1;
        final Q5qVideoGl.Fbo[] fr = {new Q5qVideoGl.Fbo(fw, fh), new Q5qVideoGl.Fbo(fw, fh)};
        int sw = 256, sh = Math.max(16, Math.round(256f * srcH / srcW)) & ~7;
        Q5qVideoGl.Fbo small = new Q5qVideoGl.Fbo(sw, sh);
        ByteBuffer tmp = ByteBuffer.allocateDirect(sw * sh * 4).order(ByteOrder.nativeOrder());
        final byte[][] luma = {new byte[sw * sh], new byte[sw * sh]};

        final Q5qVideoGl.Draw dr = new Q5qVideoGl.Draw();
        float[] extra = new float[3];
        colore(p, dr.cm, dr.co, extra);
        dr.vib = extra[0]; dr.vig = extra[1]; dr.grain = extra[2];
        dr.sharp = p.sharp; dr.den = p.den;
        float scaleUp = Math.max(ow / (float) (srcRot % 180 == 0 ? srcW : srcH), 1f);
        dr.texelX = 1f / fw * Math.max(1f, 1f / scaleUp); dr.texelY = 1f / fh * Math.max(1f, 1f / scaleUp);
        dr.flowMaxX = Q5qVideoGl.RAD / (float) sw; dr.flowMaxY = Q5qVideoGl.RAD / (float) sh;
        Bitmap tb = testo(p, ow, oh, dr.textRect);
        if (tb != null) gl.uploadText(tb);
        final long outTotal = p.outUs();
        final long[] segOff = new long[p.seg.size()];
        for (int i = 1; i < segOff.length; i++) segOff[i] = segOff[i - 1] + (long) ((p.seg.get(i - 1)[1] - p.seg.get(i - 1)[0]) / p.speed);
        final double step = 1_000_000.0 / tfps;
        final double[] next = {0};
        final long[] prevOut = {-1};
        final int[] frames = {0}, idx = {-1};
        final boolean[] flowOk = {false};
        final MediaCodec fenc = enc;
        final Object[] muxState = {mux, -1, -1, false};     // mux, traccia video, traccia audio, avviato
        float[] tm = new float[16];
        String outMime = mime;
        try {
            final FrameSink sink = (seg, pts, first) -> {
                idx[0]++;
                st.getTransformMatrix(tm);
                Q5qVideoGl.Fbo t = fr[0]; fr[0] = fr[1]; fr[1] = t;      // fr[1] = corrente, fr[0] = precedente
                gl.oesToFbo(oes, tm, fr[1]);
                long tc = segOff[seg] + (long) ((pts - p.seg.get(seg)[0]) / p.speed);
                long tp = first ? -1 : prevOut[0];
                flowOk[0] = false;
                while (next[0] <= tc && next[0] < outTotal - step * 0.5) {
                    double T = next[0];
                    float alpha = (tp < 0 || tc <= tp) ? 1f : (float) ((T - tp) / (tc - tp));
                    int mode = tp < 0 ? 0 : p.fpsMode;
                    if (mode == 2 && alpha > 0.02f && alpha < 0.98f && !flowOk[0]) {
                        gl.copy(fr[0].tex, small); gl.readLuma(small, tmp, luma[0]);
                        gl.copy(fr[1].tex, small); gl.readLuma(small, tmp, luma[1]);
                        byte[] fl = Q5qVideoGl.flow(luma[0], luma[1], sw, sh, null);
                        gl.uploadFlow(fl, sw / Q5qVideoGl.BLK, sh / Q5qVideoGl.BLK);
                        flowOk[0] = true;
                    }
                    if (mode == 2 && (alpha <= 0.02f || alpha >= 0.98f)) mode = 0;
                    dr.a = tp < 0 ? fr[1].tex : fr[0].tex; dr.b = fr[1].tex; dr.alpha = alpha; dr.mode = mode;
                    int si = Math.max(0, Math.min(idx[0], stab != null ? stab[0].length - 1 : 0));
                    uvMatrix(p, srcRot, stab != null ? stab[0][si] : 0, stab != null ? stab[1][si] : 0, stab != null ? stab[2][si] : 1f, dr.m);
                    float ts = (float) (T / 1e6);
                    float fade = 1f;
                    if (p.fadeIn > 0) fade = Math.min(fade, ts / p.fadeIn);
                    if (p.fadeOut > 0) fade = Math.min(fade, (outTotal / 1e6f - ts) / p.fadeOut);
                    dr.fade = Math.max(0f, Math.min(1f, fade));
                    dr.time = (frames[0] % 97) * 0.37f;
                    dr.textA = tb == null ? 0 : (p.textSecs > 0 ? Math.max(0f, Math.min(1f, Math.min(ts / 0.35f, (p.textSecs - ts) / 0.35f))) : Math.min(1f, ts / 0.35f + (p.fadeIn > 0 ? 0 : 1)));
                    gl.main(dr, 0, 0, 0, ow, oh);
                    gl.time((long) (T * 1000));
                    gl.swap();
                    frames[0]++;
                    drena(fenc, muxState, audio, audioFmt, false);
                    next[0] += step;
                }
                prevOut[0] = tc;
            };
            decodifica(ctx, uri, path, vt, p, st, sf, sink, prog, "Esportazione");
            // M501: dopo l'ultimo fotogramma decodificato completa fino alla durata esatta (rallentatori, fps piu' alti)
            if (frames[0] > 0 && next[0] < outTotal - step * 0.5) {
                int ls = p.seg.size() - 1;
                sink.frame(ls, p.seg.get(ls)[1], false);
            }
            enc.signalEndOfInputStream();
            drena(enc, muxState, audio, audioFmt, true);
        } finally {
            fr[0].release(); fr[1].release(); small.release();
            sf.release(); st.release(); gl.release(); ht.quitSafely();
            try { enc.stop(); } catch (Throwable ignored) { }
            enc.release();
            encIn.release();
            try { if ((boolean) muxState[3]) mux.stop(); } catch (Throwable e) { Log.w(TAG, "mux", e); }
            mux.release();
        }
        if (frames[0] == 0) throw new IllegalStateException("nessun fotogramma prodotto");
        return String.format(Locale.ITALY, "%d fotogrammi %dx%d %.0f fps %s", frames[0], ow, oh, tfps,
                outMime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC) ? "HEVC" : "H.264");
    }

    private void drena(MediaCodec enc, Object[] ms, List<Object[]> audio, MediaFormat audioFmt, boolean end) throws Exception {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        MediaMuxer mux = (MediaMuxer) ms[0];
        while (true) {
            int oi = enc.dequeueOutputBuffer(bi, end ? 10_000 : 0);
            if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) { if (!end) return; else continue; }
            if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                ms[1] = mux.addTrack(enc.getOutputFormat());
                if (audioFmt != null) ms[2] = mux.addTrack(audioFmt);
                mux.start(); ms[3] = true;
                if (audioFmt != null) {
                    MediaCodec.BufferInfo ai = new MediaCodec.BufferInfo();
                    for (Object[] s : audio) {
                        byte[] data = (byte[]) s[0];
                        ai.set(0, data.length, (long) s[1], (int) s[2]);
                        mux.writeSampleData((int) ms[2], ByteBuffer.wrap(data), ai);
                    }
                }
                continue;
            }
            if (oi < 0) continue;
            ByteBuffer b = enc.getOutputBuffer(oi);
            if (bi.size > 0 && (boolean) ms[3] && (bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0)
                mux.writeSampleData((int) ms[1], b, bi);
            enc.releaseOutputBuffer(oi, false);
            if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
        }
    }

    // ------------------------------------------------------------------ audio

    private void audio(Context ctx, Uri uri, String path, int at, P p, List<Object[]> outSamples, MediaFormat[] outFmt, Progress prog) throws Exception {
        MediaExtractor ex = extractor(ctx, uri, path);
        ex.selectTrack(at);
        MediaFormat f = ex.getTrackFormat(at);
        int sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE), ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        MediaCodec dec = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
        dec.configure(f, null, null, 0);
        dec.start();
        MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, ch);
        af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        af.setInteger(MediaFormat.KEY_BIT_RATE, ch >= 2 ? 192_000 : 128_000);
        af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 << 16);
        MediaCodec enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        enc.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        enc.start();
        Wsola ws = p.speed != 1f ? new Wsola(ch, p.speed, sr, p.keepPitch) : null;
        final long totalOutFrames = (long) (p.outUs() / 1e6 * sr);
        long[] outFrames = {0};
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        try {
            for (int si = 0; si < p.seg.size(); si++) {
                long s = p.seg.get(si)[0], e = p.seg.get(si)[1];
                ex.seekTo(s, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                if (si > 0) dec.flush();
                boolean inEos = false, outEos = false;
                while (!outEos) {
                    if (cancel) throw new InterruptedException("annullato");
                    if (!inEos) {
                        int ii = dec.dequeueInputBuffer(4000);
                        if (ii >= 0) {
                            int n = ex.readSampleData(dec.getInputBuffer(ii), 0);
                            long t = ex.getSampleTime();
                            if (n < 0 || t > e) { dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true; }
                            else { dec.queueInputBuffer(ii, 0, n, t, 0); ex.advance(); }
                        }
                    }
                    int oi = dec.dequeueOutputBuffer(bi, 4000);
                    if (oi >= 0) {
                        if (bi.size > 0) {
                            ByteBuffer b = dec.getOutputBuffer(oi);
                            b.position(bi.offset); b.limit(bi.offset + bi.size);
                            short[] pcm = new short[bi.size / 2];
                            b.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm);
                            // taglio preciso al campione
                            int fr = pcm.length / ch;
                            long t0 = bi.presentationTimeUs;
                            int from = (int) Math.max(0, Math.min(fr, (s - t0) * sr / 1_000_000L));
                            int to = (int) Math.max(0, Math.min(fr, (e - t0) * sr / 1_000_000L));
                            if (to > from) {
                                float[] fl = new float[(to - from) * ch];
                                for (int i = 0; i < fl.length; i++) fl[i] = pcm[from * ch + i] / 32768f;
                                float[] o = ws != null ? ws.put(fl) : fl;
                                emetti(o, ch, sr, p, totalOutFrames, outFrames, enc, outSamples, outFmt);
                            }
                        }
                        dec.releaseOutputBuffer(oi, false);
                        if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEos = true;
                    }
                }
                if (prog != null) prog.on("Audio", (si + 1f) / p.seg.size());
            }
            if (ws != null) emetti(ws.flush(), ch, sr, p, totalOutFrames, outFrames, enc, outSamples, outFmt);
            // fine del flusso
            while (true) {
                int ii = enc.dequeueInputBuffer(10_000);
                if (ii >= 0) { enc.queueInputBuffer(ii, 0, 0, (long) (outFrames[0] * 1e6 / sr), MediaCodec.BUFFER_FLAG_END_OF_STREAM); break; }
                raccogli(enc, outSamples, outFmt, false);
            }
            raccogli(enc, outSamples, outFmt, true);
        } finally {
            try { dec.stop(); } catch (Throwable ignored) { }
            dec.release();
            try { enc.stop(); } catch (Throwable ignored) { }
            enc.release();
            ex.release();
        }
    }

    private void emetti(float[] o, int ch, int sr, P p, long total, long[] done, MediaCodec enc, List<Object[]> outS, MediaFormat[] outFmt) throws Exception {
        if (o == null || o.length == 0) return;
        int fr = o.length / ch;
        short[] pcm = new short[fr * ch];
        for (int i = 0; i < fr; i++) {
            long k = done[0] + i;
            float g = p.volume;
            float ts = k / (float) sr, te = (total - k) / (float) sr;
            if (p.fadeIn > 0) g *= Math.min(1f, ts / p.fadeIn);
            if (p.fadeOut > 0) g *= Math.max(0f, Math.min(1f, te / p.fadeOut));
            for (int c = 0; c < ch; c++) {
                float v = o[i * ch + c] * g;
                pcm[i * ch + c] = (short) Math.max(-32768, Math.min(32767, Math.round(v * 32767f)));
            }
        }
        int pos = 0;
        while (pos < pcm.length) {
            int ii = enc.dequeueInputBuffer(10_000);
            if (ii < 0) { raccogli(enc, outS, outFmt, false); continue; }
            ByteBuffer b = enc.getInputBuffer(ii);
            b.clear(); b.order(ByteOrder.LITTLE_ENDIAN);
            int n = Math.min(pcm.length - pos, b.remaining() / 2);
            n -= n % ch;
            b.asShortBuffer().put(pcm, pos, n);
            long pts = (long) ((done[0] + pos / ch) * 1e6 / sr);
            enc.queueInputBuffer(ii, 0, n * 2, pts, 0);
            pos += n;
            raccogli(enc, outS, outFmt, false);
        }
        done[0] += fr;
    }

    private void raccogli(MediaCodec enc, List<Object[]> outS, MediaFormat[] outFmt, boolean end) {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        while (true) {
            int oi = enc.dequeueOutputBuffer(bi, end ? 10_000 : 0);
            if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) { if (end) continue; return; }
            if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { outFmt[0] = enc.getOutputFormat(); continue; }
            if (oi < 0) continue;
            ByteBuffer b = enc.getOutputBuffer(oi);
            if (bi.size > 0 && (bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                byte[] d = new byte[bi.size];
                b.position(bi.offset); b.get(d);
                outS.add(new Object[]{d, bi.presentationTimeUs, bi.flags & ~MediaCodec.BUFFER_FLAG_END_OF_STREAM});
            }
            enc.releaseOutputBuffer(oi, false);
            if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
        }
    }

    /** cambio di velocita' dell'audio: WSOLA (intonazione invariata) oppure ricampionamento (voce piu' acuta/grave) */
    static final class Wsola {
        final int ch, N, Ha, D; final float speed; final boolean pitch;
        final float[] win;
        float[] in = new float[0]; int inFr;                // campioni in ingresso ancora utili
        double nominal;                                     // posizione nominale (fotogrammi audio, relativa a in)
        int prev = -1;
        float[] acc;
        double rpos;                                        // per il ricampionamento

        Wsola(int ch, float speed, int sr, boolean pitch) {
            this.ch = ch; this.speed = speed; this.pitch = pitch;
            int n = 1; while (n < sr / 24) n <<= 1;         // ~40 ms
            N = n; Ha = N / 2; D = N / 4;
            win = new float[N];
            for (int i = 0; i < N; i++) win[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / N));
            acc = new float[(N + Ha) * ch];
        }

        float[] put(float[] x) {
            float[] nb = new float[(inFr * ch) + x.length];
            System.arraycopy(in, 0, nb, 0, inFr * ch);
            System.arraycopy(x, 0, nb, inFr * ch, x.length);
            in = nb; inFr = nb.length / ch;
            return pitch ? run(false) : resample(false);
        }

        float[] flush() { return pitch ? run(true) : resample(true); }

        private float[] resample(boolean end) {
            ArrayList<Float> o = new ArrayList<>();
            float[] out = new float[(int) (inFr / speed + 2) * ch];
            int k = 0;
            while (rpos + 1 < inFr) {
                int i = (int) rpos; float f = (float) (rpos - i);
                for (int c = 0; c < ch; c++) out[k * ch + c] = in[i * ch + c] * (1 - f) + in[(i + 1) * ch + c] * f;
                k++; rpos += speed;
            }
            int drop = Math.max(0, (int) rpos - 1);
            if (drop > 0) { in = java.util.Arrays.copyOfRange(in, drop * ch, inFr * ch); inFr -= drop; rpos -= drop; }
            return java.util.Arrays.copyOf(out, k * ch);
        }

        private float[] run(boolean end) {
            float[] out = new float[0]; int outFr = 0;
            float[] buf = new float[Ha * ch * 8];
            while (true) {
                int nom = (int) Math.round(nominal);
                int natural = prev < 0 ? nom : prev + Ha;
                if (nom + D + N > inFr || natural + N > inFr) break;
                int best = 0;
                if (prev >= 0) {
                    double bc = -1e30;
                    for (int dd = -D; dd <= D; dd += 2) {
                        int c0 = nom + dd; if (c0 < 0) continue;
                        double sc = 0;
                        for (int i = 0; i < N; i += 4) {
                            float a = 0, b = 0;
                            for (int c = 0; c < ch; c++) { a += in[(natural + i) * ch + c]; b += in[(c0 + i) * ch + c]; }
                            sc += a * b;
                        }
                        if (sc > bc) { bc = sc; best = dd; }
                    }
                }
                int start = Math.max(0, nom + best);
                for (int i = 0; i < N; i++) for (int c = 0; c < ch; c++) acc[i * ch + c] += in[(start + i) * ch + c] * win[i];
                if ((outFr + Ha) * ch > buf.length) buf = java.util.Arrays.copyOf(buf, buf.length * 2);
                System.arraycopy(acc, 0, buf, outFr * ch, Ha * ch);
                outFr += Ha;
                System.arraycopy(acc, Ha * ch, acc, 0, (acc.length - Ha * ch));
                java.util.Arrays.fill(acc, acc.length - Ha * ch, acc.length, 0f);
                prev = start;
                nominal += Ha * speed;
                // scarta l'ingresso gia' usato
                int keep = Math.max(0, Math.min(prev, (int) nominal - D) - 1);
                if (keep > 4096) {
                    in = java.util.Arrays.copyOfRange(in, keep * ch, inFr * ch); inFr -= keep;
                    prev -= keep; nominal -= keep;
                }
            }
            if (end) {
                if ((outFr + Ha) * ch > buf.length) buf = java.util.Arrays.copyOf(buf, (outFr + Ha) * ch);
                System.arraycopy(acc, 0, buf, outFr * ch, Ha * ch);
                outFr += Ha;
            }
            out = java.util.Arrays.copyOf(buf, outFr * ch);
            return out;
        }
    }
}
