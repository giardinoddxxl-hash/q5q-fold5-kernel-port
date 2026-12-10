package org.q5q.gallery;

import android.net.Uri;
import android.util.Log;

import java.io.File;

/**
 * M501: banco di prova dell'editor video: processo separato lanciato da adb con app_process, nessuna interfaccia.
 * Chiavi di p: seg=a-b,c-d (ms)  speed  pitch(0/1)  rot  flip  crop=l,t,r,b  short  fps  mode(0/1/2)  stab(0/1)
 *              amt  hevc(0/1)  q(0-3)  mute  vol  fin  fout  text  expo  contrast  sat  vib  warm  filter  sharp  den
 */
public final class Q5qVideoTest {
    private static final String TAG = "Q5qVideoTest";

    /**
     * Uso (solo adb/root, nessuna interfaccia):
     *   CLASSPATH=$(pm path org.q5q.gallery|cut -d: -f2) app_process / org.q5q.gallery.Q5qVideoTest <src.mp4> <out.mp4> "<parametri>"
     */
    public static void main(String[] a) {
        if (a.length < 3) { System.out.println("uso: <src> <out> <parametri>"); System.exit(2); }
        long t0 = System.currentTimeMillis();
        int rc = 1;
        try (java.io.FileOutputStream fo = new java.io.FileOutputStream(a[1])) {
            Q5qVideoEngine.P p = parse(a[2], a[0]);
            final int[] last = {-1};
            String info = new Q5qVideoEngine().export(null, Uri.fromFile(new File(a[0])), a[0], p, fo.getFD(), (fase, f) -> {
                int pc = Math.round(f * 4);
                if (pc != last[0]) { last[0] = pc; System.out.println("  " + fase + " " + pc * 25 + "%"); }
            });
            System.out.println("ESITO OK ms=" + (System.currentTimeMillis() - t0) + " " + info);
            rc = 0;
        } catch (Throwable t) {
            System.out.println("ESITO ERRORE ms=" + (System.currentTimeMillis() - t0) + " " + t);
            for (StackTraceElement e : t.getStackTrace()) if (e.getClassName().startsWith("org.q5q")) System.out.println("    at " + e);
            Throwable c = t.getCause(); if (c != null) System.out.println("  causa: " + c);
        }
        System.exit(rc);
    }

    private static Q5qVideoEngine.P parse(String s, String src) {
        Q5qVideoEngine.P p = new Q5qVideoEngine.P();
        long dur = 0;
        android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
        try { r.setDataSource(src); dur = Long.parseLong(r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)); }
        catch (Throwable ignored) { } finally { try { r.release(); } catch (Throwable ignored) { } }
        for (String kv : s.split(";")) {
            int e = kv.indexOf('=');
            if (e <= 0) continue;
            String k = kv.substring(0, e).trim(), v = kv.substring(e + 1).trim();
            float f = 0;
            try { f = Float.parseFloat(v); } catch (Throwable ignored) { }
            switch (k) {
                case "seg":
                    for (String part : v.split(",")) {
                        String[] ab = part.split("-");
                        if (ab.length == 2) p.seg.add(new long[]{Long.parseLong(ab[0]) * 1000, Long.parseLong(ab[1]) * 1000});
                    }
                    break;
                case "speed": p.speed = f; break;
                case "pitch": p.keepPitch = f != 0; break;
                case "rot": p.rot = (int) f; break;
                case "flip": p.flip = f != 0; break;
                case "crop": { String[] c = v.split(","); p.cl = Float.parseFloat(c[0]); p.ct = Float.parseFloat(c[1]); p.cr = Float.parseFloat(c[2]); p.cb = Float.parseFloat(c[3]); break; }
                case "short": p.outShort = (int) f; break;
                case "fps": p.outFps = (int) f; break;
                case "mode": p.fpsMode = (int) f; break;
                case "stab": p.stab = f != 0; break;
                case "amt": p.stabAmt = f; break;
                case "hevc": p.hevc = f != 0; break;
                case "q": p.quality = (int) f; break;
                case "mute": p.mute = f != 0; break;
                case "vol": p.volume = f; break;
                case "fin": p.fadeIn = f; break;
                case "fout": p.fadeOut = f; break;
                case "text": p.text = v; break;
                case "expo": p.expo = f; break;
                case "contrast": p.contrast = f; break;
                case "sat": p.sat = f; break;
                case "vib": p.vib = f; break;
                case "warm": p.warm = f; break;
                case "filter": p.filter = (int) f; break;
                case "sharp": p.sharp = f; break;
                case "den": p.den = f; break;
                case "enc": Q5qVideoEngine.sEncoderName = v; break;
                default: Log.w(TAG, "chiave sconosciuta " + k);
            }
        }
        if (p.seg.isEmpty()) p.seg.add(new long[]{0, Math.max(1, dur) * 1000});
        return p;
    }
}
