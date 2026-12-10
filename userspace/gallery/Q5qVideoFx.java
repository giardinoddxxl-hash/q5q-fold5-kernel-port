package org.q5q.gallery;

import android.content.Context;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Fold5 (q5q_videofx, 31/10): elaborazione dei video della Galleria, fotogramma per fotogramma, con l'audio copiato
 * com'e'.
 *  - Video notturno pulito: per ogni fotogramma si cercano gli stessi punti nei 2 precedenti e nei 2 successivi
 *    (ricerca a blocchi sulla luminanza) e si fa la media solo dove combaciano: la grana sparisce, i movimenti
 *    restano nitidi (niente scie). Forza tarata sul rumore misurato in ogni fotogramma.
 *  - Ritratto video: la persona viene scontornata sulla NPU (MediaPipe Selfie) e lo sfondo sfocato, con il bordo
 *    ammorbidito e stabilizzato nel tempo (niente sfarfallio).
 * Lavoro in YUV 4:2:0 (come i fotogrammi del video), uscita H.264 con lo stesso bitrate, risoluzione e rotazione.
 */
public final class Q5qVideoFx {
    private static final String TAG = "Q5qVideoFx";
    private Q5qVideoFx() {}

    public interface Progress { void on(float f); }
    public static volatile boolean sCancel;
    /** M500: codificatore da usare (null = quello predefinito per AVC); l'editor usa quello software, affidabile */
    public static volatile String sEncoderName;

    /** fotogramma YUV 4:2:0 planare */
    static final class Yuv {
        final int w, h; final byte[] y, u, v; long pts;
        Yuv(int w, int h) { this.w = w; this.h = h; y = new byte[w * h]; u = new byte[(w / 2) * (h / 2)]; v = new byte[(w / 2) * (h / 2)]; }
    }

    // ================================================================================================ trasporto

    static void readImage(Image img, Yuv f) {
        Image.Plane[] p = img.getPlanes();
        copyPlane(p[0], f.y, f.w, f.h);
        copyPlane(p[1], f.u, f.w / 2, f.h / 2);
        copyPlane(p[2], f.v, f.w / 2, f.h / 2);
    }

    private static void copyPlane(Image.Plane p, byte[] dst, int w, int h) {
        ByteBuffer b = p.getBuffer();
        int rs = p.getRowStride(), ps = p.getPixelStride();
        if (ps == 1) {
            for (int y = 0; y < h; y++) { b.position(y * rs); b.get(dst, y * w, w); }
        } else {
            byte[] row = new byte[rs];
            for (int y = 0; y < h; y++) {
                b.position(y * rs);
                int len = Math.min(rs, b.remaining());
                b.get(row, 0, len);
                for (int x = 0; x < w; x++) dst[y * w + x] = row[x * ps];
            }
        }
    }

    static void writeImage(Image img, Yuv f) {
        Image.Plane[] p = img.getPlanes();
        putPlane(p[0], f.y, f.w, f.h);
        putPlane(p[1], f.u, f.w / 2, f.h / 2);
        putPlane(p[2], f.v, f.w / 2, f.h / 2);
    }

    private static void putPlane(Image.Plane p, byte[] src, int w, int h) {
        ByteBuffer b = p.getBuffer();
        int rs = p.getRowStride(), ps = p.getPixelStride();
        for (int y = 0; y < h; y++) {
            int base = y * rs;
            if (ps == 1) { b.position(base); b.put(src, y * w, w); }
            else for (int x = 0; x < w; x++) b.put(base + x * ps, src[y * w + x]);
        }
    }

    // ================================================================================================ pipeline

    public interface Filter {
        /** riceve la finestra di fotogrammi (il corrente in posizione c) e restituisce quello elaborato */
        Yuv apply(List<Yuv> win, int c);
        int radius();
    }

    /** decodifica -> filtro -> codifica; l'audio passa com'e'. true = fatto */
    public static boolean process(Context ctx, Uri in, FileDescriptor out, Filter flt, Progress prog, String[] info) throws Exception {
        sCancel = false;
        MediaExtractor ex = new MediaExtractor();
        ParcelFileDescriptor ipfd = ctx.getContentResolver().openFileDescriptor(in, "r");
        ex.setDataSource(ipfd.getFileDescriptor());
        int vt = -1, at = -1;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            String m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (m == null) continue;
            if (m.startsWith("video/") && vt < 0) vt = i;
            else if (m.startsWith("audio/") && at < 0) at = i;
        }
        if (vt < 0) { info[0] = "nessuna traccia video"; ipfd.close(); return false; }
        MediaFormat vf = ex.getTrackFormat(vt);
        int w = vf.getInteger(MediaFormat.KEY_WIDTH), h = vf.getInteger(MediaFormat.KEY_HEIGHT);
        int rot = vf.containsKey(MediaFormat.KEY_ROTATION) ? vf.getInteger(MediaFormat.KEY_ROTATION) : 0;
        long dur = vf.containsKey(MediaFormat.KEY_DURATION) ? vf.getLong(MediaFormat.KEY_DURATION) : 0;
        float fps = vf.containsKey(MediaFormat.KEY_FRAME_RATE) ? vf.getInteger(MediaFormat.KEY_FRAME_RATE) : 30;
        if (vf.containsKey("color-transfer") && vf.getInteger("color-transfer") >= 6) { info[0] = "i video HDR non sono supportati"; ipfd.close(); return false; }
        w &= ~1; h &= ~1;

        MediaCodec dec = MediaCodec.createDecoderByType(vf.getString(MediaFormat.KEY_MIME));
        vf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        dec.configure(vf, null, null, 0);
        MediaFormat ef = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        ef.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        int br = vf.containsKey(MediaFormat.KEY_BIT_RATE) ? vf.getInteger(MediaFormat.KEY_BIT_RATE) : 0;
        if (br <= 0) br = (int) Math.min(80_000_000L, (long) (w * (long) h * fps * 0.2f));
        ef.setInteger(MediaFormat.KEY_BIT_RATE, br);
        ef.setInteger(MediaFormat.KEY_FRAME_RATE, Math.max(1, Math.round(fps)));
        ef.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec enc = null;
        if (sEncoderName != null) try { enc = MediaCodec.createByCodecName(sEncoderName); } catch (Throwable t) { Log.w(TAG, "codificatore " + sEncoderName + ": " + t); }
        if (enc == null) enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        Log.i(TAG, "codificatore: " + enc.getName());
        enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        MediaMuxer mux = new MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        mux.setOrientationHint(rot);
        int muxAudio = at >= 0 ? mux.addTrack(ex.getTrackFormat(at)) : -1;
        int muxVideo = -1;
        boolean muxStarted = false;

        dec.start(); enc.start();
        ex.selectTrack(vt);
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        boolean inEos = false, decEos = false, encInEos = false, encEos = false;
        List<Yuv> buf = new ArrayList<>();                     // fotogrammi decodificati (dal numero "base")
        int R = flt.radius(), frames = 0, base = 0, next = 0;
        long t0 = System.currentTimeMillis();
        ArrayDeque<Yuv> toEncode = new ArrayDeque<>();
        try {
            while (!encEos) {
                if (sCancel) throw new InterruptedException("annullato");
                boolean room = buf.size() - (next - base) < R + 6 && toEncode.size() < 4;   // memoria limitata
                // 1) alimenta il decoder
                if (!inEos && room) {
                    int ii = dec.dequeueInputBuffer(5000);
                    if (ii >= 0) {
                        ByteBuffer b = dec.getInputBuffer(ii);
                        int n = ex.readSampleData(b, 0);
                        if (n < 0) { dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true; }
                        else { dec.queueInputBuffer(ii, 0, n, ex.getSampleTime(), 0); ex.advance(); }
                    }
                }
                // 2) fotogrammi decodificati
                if (!decEos && room) {
                    int oi = dec.dequeueOutputBuffer(bi, 5000);
                    if (oi >= 0) {
                        if (bi.size > 0) {
                            Image img = dec.getOutputImage(oi);
                            if (img != null && img.getFormat() != android.graphics.ImageFormat.YUV_420_888) {
                                img.close();
                                throw new IllegalStateException("formato dei fotogrammi non supportato (video a 10 bit?)");
                            }
                            if (img != null) {
                                Yuv f = new Yuv(w, h);
                                readImage(img, f);
                                f.pts = bi.presentationTimeUs;
                                img.close();
                                buf.add(f);
                            }
                        }
                        dec.releaseOutputBuffer(oi, false);
                        if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) decEos = true;
                    }
                }
                // 3) finestra scorrevole: il fotogramma "next" esce quando ci sono i R successivi (o alla fine)
                while (toEncode.size() < 4) {
                    int last = base + buf.size() - 1;
                    if (next > last) break;
                    if (!decEos && last < next + R) break;
                    int from = Math.max(base, next - R), to = Math.min(last, next + R);
                    List<Yuv> win = buf.subList(from - base, to - base + 1);
                    Yuv o = flt.apply(win, next - from);
                    o.pts = buf.get(next - base).pts;
                    toEncode.add(o);
                    next++; frames++;
                    while (base < next - R) { buf.remove(0); base++; }
                    if (prog != null && dur > 0) prog.on(Math.min(1f, o.pts / (float) dur));
                }
                // 4) codifica
                while (!toEncode.isEmpty() && !encInEos) {
                    int ei = enc.dequeueInputBuffer(5000);
                    if (ei < 0) break;
                    Yuv o = toEncode.poll();
                    Image im = enc.getInputImage(ei);
                    writeImage(im, o);
                    enc.queueInputBuffer(ei, 0, w * h * 3 / 2, o.pts, 0);
                }
                if (decEos && toEncode.isEmpty() && !encInEos && next > base + buf.size() - 1) {
                    int ei = enc.dequeueInputBuffer(5000);
                    if (ei >= 0) { enc.queueInputBuffer(ei, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); encInEos = true; }
                }
                int oi = enc.dequeueOutputBuffer(bi, 2000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    muxVideo = mux.addTrack(enc.getOutputFormat());
                    mux.start(); muxStarted = true;
                } else if (oi >= 0) {
                    ByteBuffer b = enc.getOutputBuffer(oi);
                    if (bi.size > 0 && muxStarted && (bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) mux.writeSampleData(muxVideo, b, bi);
                    enc.releaseOutputBuffer(oi, false);
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) encEos = true;
                }
            }
            // audio copiato com'era
            if (at >= 0 && muxStarted) {
                ex.unselectTrack(vt);
                ex.selectTrack(at);
                ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                ByteBuffer ab = ByteBuffer.allocate(1 << 20);
                MediaCodec.BufferInfo ai = new MediaCodec.BufferInfo();
                while (true) {
                    int n = ex.readSampleData(ab, 0);
                    if (n < 0) break;
                    ai.set(0, n, ex.getSampleTime(), (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                    mux.writeSampleData(muxAudio, ab, ai);
                    ex.advance();
                }
            }
        } finally {
            try { dec.stop(); } catch (Throwable ignored) { }
            dec.release();
            try { enc.stop(); } catch (Throwable ignored) { }
            enc.release();
            try { if (muxStarted) mux.stop(); } catch (Throwable ignored) { }
            mux.release();
            ex.release();
            ipfd.close();
        }
        float secs = (System.currentTimeMillis() - t0) / 1000f;
        info[0] = String.format(java.util.Locale.ITALY, "%d fotogrammi %dx%d in %.0f s", frames, w, h, secs);
        Log.i(TAG, info[0]);
        return muxStarted && frames > 0;
    }

    // ================================================================================================ notte

    /** rumore della luminanza (MAD del laplaciano) in livelli 0-255 */
    static float noise(byte[] y, int w, int h) {
        int step = Math.max(1, (int) Math.sqrt(w * (long) h / 120000.0));
        int[] hist = new int[1024]; int n = 0;
        for (int yy = 1; yy < h - 1; yy += step) for (int x = 1; x < w - 1; x += step) {
            int p = yy * w + x;
            int v = Math.abs(4 * (y[p] & 255) - (y[p - 1] & 255) - (y[p + 1] & 255) - (y[p - w] & 255) - (y[p + w] & 255));
            hist[Math.min(1023, v)]++; n++;
        }
        int acc = 0, med = 0;
        for (int i = 0; i < 1024; i++) { acc += hist[i]; if (acc >= n / 2) { med = i; break; } }
        return med / 0.6745f / 4.47f;
    }

    public static Filter night(final float strength) {
        return new Filter() {
            public int radius() { return 2; }
            public Yuv apply(List<Yuv> win, int c) { return denoise(win, c, strength); }
        };
    }

    /** media pesata con compensazione del movimento a blocchi */
    static Yuv denoise(List<Yuv> win, int c, float strength) {
        Yuv cur = win.get(c);
        int w = cur.w, h = cur.h;
        float sigma = Math.max(1.5f, noise(cur.y, w, h)) * strength;
        final int B = 16, S = 12;                             // blocco 16 px, ricerca +-12 px
        int bw = (w + B - 1) / B, bh = (h + B - 1) / B;
        int nf = win.size();
        int[][] mvx = new int[nf][], mvy = new int[nf][];
        for (int k = 0; k < nf; k++) {
            if (k == c) continue;
            mvx[k] = new int[bw * bh]; mvy[k] = new int[bw * bh];
            final int fk = k;
            final byte[] ry = win.get(k).y;
            Q5qPar.rows(bh, (b0, b1) -> {
                for (int by = b0; by < b1; by++) for (int bx = 0; bx < bw; bx++) {
                    int x0 = bx * B, y0 = by * B, best = Integer.MAX_VALUE, vx = 0, vy = 0;
                    // ricerca a gradini (passo 4, poi 1)
                    for (int pass = 0; pass < 2; pass++) {
                        int st = pass == 0 ? 4 : 1, cx = vx, cy = vy, rr = pass == 0 ? S : 3;
                        for (int dy = cy - rr; dy <= cy + rr; dy += st) for (int dx = cx - rr; dx <= cx + rr; dx += st) {
                            int sad = 0;
                            for (int yy = y0; yy < Math.min(h, y0 + B); yy += 2) {
                                int sy = yy + dy; if (sy < 0 || sy >= h) { sad += 4096; continue; }
                                for (int xx = x0; xx < Math.min(w, x0 + B); xx += 2) {
                                    int sx = xx + dx; if (sx < 0 || sx >= w) { sad += 64; continue; }
                                    sad += Math.abs((cur.y[yy * w + xx] & 255) - (ry[sy * w + sx] & 255));
                                }
                                if (sad >= best) break;
                            }
                            if (sad < best || (sad == best && Math.abs(dx) + Math.abs(dy) < Math.abs(vx) + Math.abs(vy))) { best = sad; vx = dx; vy = dy; }
                        }
                    }
                    mvx[fk][by * bw + bx] = vx; mvy[fk][by * bw + bx] = vy;
                }
            });
        }
        Yuv o = new Yuv(w, h);
        final float inv = 1f / (2f * (2.5f * sigma) * (2.5f * sigma));
        final float[] lut = new float[256];
        for (int d = 0; d < 256; d++) lut[d] = (float) Math.exp(-d * d * inv);
        // luminanza
        Q5qPar.rows(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++) for (int x = 0; x < w; x++) {
                int p = y * w + x, cv = cur.y[p] & 255, bi = (y / B) * bw + (x / B);
                float sum = cv, ws = 1f;
                for (int k = 0; k < nf; k++) {
                    if (k == c) continue;
                    int sx = x + mvx[k][bi], sy = y + mvy[k][bi];
                    if (sx < 0 || sy < 0 || sx >= w || sy >= h) continue;
                    int v = win.get(k).y[sy * w + sx] & 255;
                    float wt = lut[Math.abs(v - cv)] * (Math.abs(k - c) == 1 ? 1f : 0.8f);
                    sum += v * wt; ws += wt;
                }
                o.y[p] = (byte) Math.round(sum / ws);
            }
        });
        // crominanza (stessi vettori, meta' risoluzione; un po' piu' forte: il rumore di colore e' il piu' brutto)
        final int cw = w / 2, ch = h / 2;
        final float[] lutc = new float[256];
        for (int d = 0; d < 256; d++) lutc[d] = (float) Math.exp(-d * d * inv * 0.6f);
        Q5qPar.rows(ch, (y0, y1) -> {
            for (int y = y0; y < y1; y++) for (int x = 0; x < cw; x++) {
                int p = y * cw + x, bi = Math.min(bh - 1, (y * 2) / B) * bw + Math.min(bw - 1, (x * 2) / B);
                int cu = cur.u[p] & 255, cvv = cur.v[p] & 255;
                float su = cu, sv = cvv, ws = 1f;
                for (int k = 0; k < nf; k++) {
                    if (k == c) continue;
                    int sx = x + mvx[k][bi] / 2, sy = y + mvy[k][bi] / 2;
                    if (sx < 0 || sy < 0 || sx >= cw || sy >= ch) continue;
                    Yuv f = win.get(k);
                    int u = f.u[sy * cw + sx] & 255, v = f.v[sy * cw + sx] & 255;
                    float wt = lutc[Math.min(255, Math.abs(u - cu) + Math.abs(v - cvv))];
                    su += u * wt; sv += v * wt; ws += wt;
                }
                o.u[p] = (byte) Math.round(su / ws); o.v[p] = (byte) Math.round(sv / ws);
            }
        });
        return o;
    }

    // ================================================================================================ ritratto

    public static Filter portrait(final float blurAmount) {
        return new Filter() {
            float[] prev;
            public int radius() { return 0; }
            public Yuv apply(List<Yuv> win, int c) {
                Yuv f = win.get(c);
                float[] m = mask(f);
                if (m == null) return f;
                if (prev != null && prev.length == m.length)               // stabilita' nel tempo
                    for (int i = 0; i < m.length; i++) m[i] = 0.65f * m[i] + 0.35f * prev[i];
                prev = m;
                return blurBackground(f, m, blurAmount);
            }
        };
    }

    static final int MW = 256;

    /** maschera della persona a bassa risoluzione (MW x MH) */
    static float[] mask(Yuv f) {
        int mh = Math.max(2, Math.round(MW * f.h / (float) f.w));
        int[] px = new int[MW * mh];
        for (int y = 0; y < mh; y++) for (int x = 0; x < MW; x++) {
            int sx = Math.min(f.w - 1, x * f.w / MW), sy = Math.min(f.h - 1, y * f.h / mh);
            int Y = f.y[sy * f.w + sx] & 255, U = (f.u[(sy / 2) * (f.w / 2) + sx / 2] & 255) - 128, V = (f.v[(sy / 2) * (f.w / 2) + sx / 2] & 255) - 128;
            int R = Q5qRestore.clamp(Y + Math.round(1.402f * V)), G = Q5qRestore.clamp(Y - Math.round(0.344f * U + 0.714f * V)),
                B = Q5qRestore.clamp(Y + Math.round(1.772f * U));
            px[y * MW + x] = 0xFF000000 | (R << 16) | (G << 8) | B;
        }
        float[] m = Q5qNpu.personMask(px, MW, mh);
        if (m == null) return null;
        // bordo ammorbidito (sfocatura 3x3 due volte)
        for (int it = 0; it < 2; it++) {
            float[] t = new float[m.length];
            for (int y = 0; y < mh; y++) for (int x = 0; x < MW; x++) {
                float s = 0; int n = 0;
                for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) {
                    int xx = x + dx, yy = y + dy;
                    if (xx < 0 || yy < 0 || xx >= MW || yy >= mh) continue;
                    s += m[yy * MW + xx]; n++;
                }
                t[y * MW + x] = s / n;
            }
            m = t;
        }
        return m;
    }

    /** sfondo sfocato (riduzione e ingrandimento morbido), persona nitida */
    static Yuv blurBackground(Yuv f, float[] m, float amount) {
        int w = f.w, h = f.h, mh = m.length / MW;
        int k = Math.max(4, Math.round(Math.min(w, h) / 60f * amount));     // fattore di riduzione = forza della sfocatura
        byte[] by = blurPlane(f.y, w, h, k), bu = blurPlane(f.u, w / 2, h / 2, Math.max(2, k / 2)), bv = blurPlane(f.v, w / 2, h / 2, Math.max(2, k / 2));
        Yuv o = new Yuv(w, h);
        Q5qPar.rows(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++) for (int x = 0; x < w; x++) {
                float a = Q5qRestore.bil(m, 0, MW, mh, (x + 0.5f) * MW / w - 0.5f, (y + 0.5f) * mh / h - 0.5f);
                a = Math.max(0, Math.min(1, (a - 0.35f) / 0.3f));
                int p = y * w + x;
                o.y[p] = (byte) Math.round((f.y[p] & 255) * a + (by[p] & 255) * (1 - a));
                if ((x & 1) == 0 && (y & 1) == 0) {
                    int q = (y / 2) * (w / 2) + x / 2;
                    o.u[q] = (byte) Math.round((f.u[q] & 255) * a + (bu[q] & 255) * (1 - a));
                    o.v[q] = (byte) Math.round((f.v[q] & 255) * a + (bv[q] & 255) * (1 - a));
                }
            }
        });
        return o;
    }

    /** sfocatura veloce: media su blocchi k x k e ricostruzione bilineare (effetto obiettivo morbido) */
    static byte[] blurPlane(byte[] src, int w, int h, int k) {
        int sw = (w + k - 1) / k, sh = (h + k - 1) / k;
        float[] small = new float[sw * sh];
        for (int y = 0; y < sh; y++) for (int x = 0; x < sw; x++) {
            int s = 0, n = 0;
            for (int yy = y * k; yy < Math.min(h, y * k + k); yy += 2) for (int xx = x * k; xx < Math.min(w, x * k + k); xx += 2) { s += src[yy * w + xx] & 255; n++; }
            small[y * sw + x] = n == 0 ? 0 : s / (float) n;
        }
        // una passata 3x3 in piccolo per togliere i quadretti
        float[] t = new float[small.length];
        for (int y = 0; y < sh; y++) for (int x = 0; x < sw; x++) {
            float s = 0; int n = 0;
            for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) {
                int xx = x + dx, yy = y + dy;
                if (xx < 0 || yy < 0 || xx >= sw || yy >= sh) continue;
                s += small[yy * sw + xx]; n++;
            }
            t[y * sw + x] = s / n;
        }
        byte[] out = new byte[w * h];
        Q5qPar.rows(h, (y0, y1) -> {
            for (int y = y0; y < y1; y++) for (int x = 0; x < w; x++)
                out[y * w + x] = (byte) Math.round(Q5qRestore.bil(t, 0, sw, sh, (x + 0.5f) / k - 0.5f, (y + 0.5f) / k - 0.5f));
        });
        return out;
    }
}
