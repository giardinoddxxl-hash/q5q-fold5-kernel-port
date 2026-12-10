package org.q5q.gallery;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES30;
import android.opengl.GLUtils;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * M500: base GPU dell'editor video (anteprima ed esportazione usano gli stessi shader: quello che vedi e' quello che
 * salvi). Passo 1: fotogramma del decodificatore (texture OES) -> texture normale. Passo 2: inquadratura (ritaglio,
 * rotazione, specchio, stabilizzazione), sintesi dei fotogrammi intermedi (scelta, fusione o compensazione del moto
 * con il flusso ottico), riduzione del rumore, nitidezza, colore, vignettatura, testo, dissolvenze.
 */
final class Q5qVideoGl {

    // ------------------------------------------------------------------ EGL

    EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
    EGLContext ctx = EGL14.EGL_NO_CONTEXT;
    EGLSurface surf = EGL14.EGL_NO_SURFACE;
    EGLConfig cfg;

    Q5qVideoGl(Object window, boolean recordable) {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        EGL14.eglInitialize(dpy, v, 0, v, 1);
        int[] attr = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                recordable ? 0x3142 : EGL14.EGL_NONE, recordable ? 1 : 0, EGL14.EGL_NONE};
        if (!recordable) attr[10] = EGL14.EGL_NONE;
        EGLConfig[] cs = new EGLConfig[1]; int[] n = new int[1];
        EGL14.eglChooseConfig(dpy, attr, 0, cs, 0, 1, n, 0);
        cfg = cs[0];
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
        if (window != null) surf = EGL14.eglCreateWindowSurface(dpy, cfg, window, new int[]{EGL14.EGL_NONE}, 0);
        else surf = EGL14.eglCreatePbufferSurface(dpy, cfg, new int[]{EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE}, 0);
        if (surf == EGL14.EGL_NO_SURFACE) throw new IllegalStateException("superficie EGL non creata: " + EGL14.eglGetError());
        makeCurrent();
    }

    void makeCurrent() { EGL14.eglMakeCurrent(dpy, surf, surf, ctx); }
    void swap() { EGL14.eglSwapBuffers(dpy, surf); }
    void time(long ns) { EGLExt.eglPresentationTimeANDROID(dpy, surf, ns); }
    int surfW() { int[] v = new int[1]; EGL14.eglQuerySurface(dpy, surf, EGL14.EGL_WIDTH, v, 0); return v[0]; }
    int surfH() { int[] v = new int[1]; EGL14.eglQuerySurface(dpy, surf, EGL14.EGL_HEIGHT, v, 0); return v[0]; }

    void release() {
        if (dpy != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
            if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
            EGL14.eglReleaseThread();
            EGL14.eglTerminate(dpy);
        }
        dpy = EGL14.EGL_NO_DISPLAY; ctx = EGL14.EGL_NO_CONTEXT; surf = EGL14.EGL_NO_SURFACE;
    }

    // ------------------------------------------------------------------ shader

    private static final String VS = "#version 300 es\n" +
            "in vec2 aPos; out vec2 vUv;\n" +
            "void main(){ vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }\n";

    private static final String FS_OES = "#version 300 es\n#extension GL_OES_EGL_image_external_essl3 : require\n" +
            "precision highp float; in vec2 vUv; out vec4 o;\n" +
            "uniform samplerExternalOES uTex; uniform mat4 uTm;\n" +
            "void main(){ o = vec4(texture(uTex, (uTm * vec4(vUv, 0.0, 1.0)).xy).rgb, 1.0); }\n";

    private static final String FS_COPY = "#version 300 es\nprecision highp float; in vec2 vUv; out vec4 o;\n" +
            "uniform sampler2D uTex; void main(){ o = texture(uTex, vUv); }\n";

    private static final String FS_MAIN = "#version 300 es\nprecision highp float; in vec2 vUv; out vec4 o;\n" +
            "uniform sampler2D uA, uB, uFlow, uText;\n" +
            "uniform float uAlpha; uniform int uMode; uniform vec2 uFlowMax;\n" +
            "uniform mat3 uM; uniform vec2 uTexel;\n" +
            "uniform mat4 uCm; uniform vec4 uCo; uniform float uVib, uSharp, uDen, uVig, uFade, uGrain, uTime;\n" +
            "uniform vec4 uTextRect; uniform float uTextA;\n" +
            "vec3 src(vec2 uv){\n" +
            "  if(uMode==2){ vec2 f=(texture(uFlow,uv).xy-0.5)*2.0*uFlowMax;\n" +
            "    vec3 a=texture(uA,uv-f*uAlpha).rgb; vec3 b=texture(uB,uv+f*(1.0-uAlpha)).rgb; return mix(a,b,uAlpha); }\n" +
            "  if(uMode==1) return mix(texture(uA,uv).rgb, texture(uB,uv).rgb, uAlpha);\n" +
            "  return uAlpha<0.5 ? texture(uA,uv).rgb : texture(uB,uv).rgb; }\n" +
            "float rnd(vec2 p){ return fract(sin(dot(p, vec2(12.9898,78.233)) + uTime) * 43758.5453); }\n" +
            "void main(){\n" +
            "  vec2 uv=(uM*vec3(vUv,1.0)).xy;\n" +
            "  vec3 c=src(uv);\n" +
            "  if(uSharp>0.0||uDen>0.0){\n" +
            "    vec3 n=(src(uv+vec2(uTexel.x,0.0))+src(uv-vec2(uTexel.x,0.0))+src(uv+vec2(0.0,uTexel.y))+src(uv-vec2(0.0,uTexel.y)))*0.25;\n" +
            "    vec3 d4=(src(uv+uTexel)+src(uv-uTexel)+src(uv+vec2(uTexel.x,-uTexel.y))+src(uv+vec2(-uTexel.x,uTexel.y)))*0.25;\n" +
            "    vec3 nb=(n*2.0+d4)/3.0;\n" +
            "    float dd=length(c-nb);\n" +
            "    c=mix(c, (c+nb*2.0)/3.0, uDen*(1.0-smoothstep(0.015,0.10,dd)));\n" +
            "    c=c+(c-nb)*uSharp*1.6;\n" +
            "  }\n" +
            "  c=clamp((uCm*vec4(c,1.0)).rgb+uCo.rgb,0.0,1.0);\n" +
            "  if(uVib!=0.0){ float mx=max(c.r,max(c.g,c.b)), mn=min(c.r,min(c.g,c.b)); float s=mx-mn;\n" +
            "    float l=dot(c,vec3(0.299,0.587,0.114)); c=clamp(mix(vec3(l),c,1.0+uVib*(1.0-s)),0.0,1.0); }\n" +
            "  if(uVig>0.0){ vec2 q=vUv-0.5; c*=1.0-uVig*smoothstep(0.25,0.85,dot(q,q)*2.2); }\n" +
            "  if(uGrain>0.0){ c+= (rnd(vUv*vec2(1920.0,1080.0))-0.5)*uGrain*0.12; }\n" +
            "  if(uTextA>0.0 && vUv.x>=uTextRect.x && vUv.x<=uTextRect.z && vUv.y>=uTextRect.y && vUv.y<=uTextRect.w){\n" +
            "    vec2 tu=vec2((vUv.x-uTextRect.x)/(uTextRect.z-uTextRect.x), 1.0-(vUv.y-uTextRect.y)/(uTextRect.w-uTextRect.y));\n" +
            "    vec4 t=texture(uText,tu); c=c*(1.0-t.a*uTextA)+t.rgb*uTextA; }\n" +
            "  o=vec4(clamp(c*uFade,0.0,1.0),1.0);\n" +
            "}\n";

    int pOes, pCopy, pMain;
    int vbo;

    void init() {
        pOes = program(VS, FS_OES);
        pCopy = program(VS, FS_COPY);
        pMain = program(VS, FS_MAIN);
        float[] q = {-1, -1, 1, -1, -1, 1, 1, 1};
        FloatBuffer fb = ByteBuffer.allocateDirect(q.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(q).position(0);
        int[] b = new int[1];
        GLES30.glGenBuffers(1, b, 0); vbo = b[0];
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, q.length * 4, fb, GLES30.GL_STATIC_DRAW);
        textTex = tex(4, 4);
        flowTex = tex(4, 4);
    }

    private static int shader(int type, String s) {
        int sh = GLES30.glCreateShader(type);
        GLES30.glShaderSource(sh, s);
        GLES30.glCompileShader(sh);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(sh, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("shader: " + GLES30.glGetShaderInfoLog(sh));
        return sh;
    }

    private static int program(String vs, String fs) {
        int p = GLES30.glCreateProgram();
        GLES30.glAttachShader(p, shader(GLES30.GL_VERTEX_SHADER, vs));
        GLES30.glAttachShader(p, shader(GLES30.GL_FRAGMENT_SHADER, fs));
        GLES30.glBindAttribLocation(p, 0, "aPos");
        GLES30.glLinkProgram(p);
        int[] ok = new int[1];
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("programma: " + GLES30.glGetProgramInfoLog(p));
        return p;
    }

    static int oesTexture() {
        int[] t = new int[1];
        GLES30.glGenTextures(1, t, 0);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0]);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        return t[0];
    }

    static int tex(int w, int h) {
        int[] t = new int[1];
        GLES30.glGenTextures(1, t, 0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0]);
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        return t[0];
    }

    /** texture con il suo framebuffer */
    static final class Fbo {
        int tex, fb, w, h;
        Fbo(int w, int h) {
            this.w = w; this.h = h;
            tex = Q5qVideoGl.tex(w, h);
            int[] f = new int[1];
            GLES30.glGenFramebuffers(1, f, 0); fb = f[0];
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fb);
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0);
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        }
        void release() {
            GLES30.glDeleteFramebuffers(1, new int[]{fb}, 0);
            GLES30.glDeleteTextures(1, new int[]{tex}, 0);
        }
    }

    private void quad(int prog) {
        GLES30.glUseProgram(prog);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
    }

    /** fotogramma del decodificatore nella texture dell'FBO (stessa orientazione del file) */
    void oesToFbo(int oes, float[] tm, Fbo dst) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dst.fb);
        GLES30.glViewport(0, 0, dst.w, dst.h);
        GLES30.glUseProgram(pOes);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pOes, "uTex"), 0);
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(pOes, "uTm"), 1, false, tm, 0);
        quad(pOes);
    }

    /** copia ridotta (per il flusso ottico) e lettura dei pixel */
    void copy(int srcTex, Fbo dst) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dst.fb);
        GLES30.glViewport(0, 0, dst.w, dst.h);
        GLES30.glUseProgram(pCopy);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pCopy, "uTex"), 0);
        quad(pCopy);
    }

    void readLuma(Fbo f, ByteBuffer tmp, byte[] luma) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f.fb);
        tmp.position(0);
        GLES30.glReadPixels(0, 0, f.w, f.h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, tmp);
        for (int i = 0, n = f.w * f.h; i < n; i++) {
            int r = tmp.get(i * 4) & 255, g = tmp.get(i * 4 + 1) & 255, b = tmp.get(i * 4 + 2) & 255;
            luma[i] = (byte) ((r * 77 + g * 150 + b * 29) >> 8);
        }
    }

    int textTex, flowTex;
    int flowW, flowH;

    void uploadText(Bitmap b) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textTex);
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, b, 0);
    }

    void uploadFlow(byte[] rgba, int w, int h) {
        flowW = w; flowH = h;
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, flowTex);
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, ByteBuffer.wrap(rgba));
    }

    /** parametri del passo finale */
    static final class Draw {
        int a, b; float alpha = 1f; int mode;            // mode: 0 scelta, 1 fusione, 2 moto compensato
        float[] m = new float[9];                         // uv di uscita -> uv della sorgente (righe)
        float texelX, texelY, flowMaxX, flowMaxY;
        float[] cm = new float[16]; float[] co = new float[4];
        float vib, sharp, den, vig, fade = 1f, grain, time;
        float[] textRect = new float[4]; float textA;
    }

    void main(Draw d, int fb, int x, int y, int w, int h) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fb);
        GLES30.glViewport(x, y, w, h);
        int p = pMain;
        GLES30.glUseProgram(p);
        bind(p, "uA", 0, d.a); bind(p, "uB", 1, d.b); bind(p, "uFlow", 2, flowTex); bind(p, "uText", 3, textTex);
        GLES30.glUniform1f(u(p, "uAlpha"), d.alpha);
        GLES30.glUniform1i(u(p, "uMode"), d.mode);
        GLES30.glUniform2f(u(p, "uFlowMax"), d.flowMaxX, d.flowMaxY);
        GLES30.glUniformMatrix3fv(u(p, "uM"), 1, true, d.m, 0);
        GLES30.glUniform2f(u(p, "uTexel"), d.texelX, d.texelY);
        GLES30.glUniformMatrix4fv(u(p, "uCm"), 1, false, d.cm, 0);
        GLES30.glUniform4f(u(p, "uCo"), d.co[0], d.co[1], d.co[2], d.co[3]);
        GLES30.glUniform1f(u(p, "uVib"), d.vib);
        GLES30.glUniform1f(u(p, "uSharp"), d.sharp);
        GLES30.glUniform1f(u(p, "uDen"), d.den);
        GLES30.glUniform1f(u(p, "uVig"), d.vig);
        GLES30.glUniform1f(u(p, "uFade"), d.fade);
        GLES30.glUniform1f(u(p, "uGrain"), d.grain);
        GLES30.glUniform1f(u(p, "uTime"), d.time);
        GLES30.glUniform4f(u(p, "uTextRect"), d.textRect[0], d.textRect[1], d.textRect[2], d.textRect[3]);
        GLES30.glUniform1f(u(p, "uTextA"), d.textA);
        quad(p);
    }

    private static int u(int p, String n) { return GLES30.glGetUniformLocation(p, n); }

    private static void bind(int p, String n, int unit, int tex) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(p, n), unit);
    }

    /** android.graphics.Matrix (spazio immagine) -> 3x3 per righe */
    static void rows(Matrix m, float[] out) { m.getValues(out); }

    // ------------------------------------------------------------------ flusso ottico a blocchi (CPU, bassa risoluzione)

    static final int BLK = 8, RAD = 10;

    /** movimento dei blocchi da a verso b; restituisce il flusso codificato RGBA (dx,dy in [-RAD,RAD]) e il moto globale */
    static byte[] flow(byte[] a, byte[] b, int w, int h, float[] global) {
        int bw = w / BLK, bh = h / BLK;
        int[] fx = new int[bw * bh], fy = new int[bw * bh];
        for (int by = 0; by < bh; by++) for (int bx = 0; bx < bw; bx++) {
            int x0 = bx * BLK, y0 = by * BLK;
            int best = Integer.MAX_VALUE, bdx = 0, bdy = 0;
            // ricerca a due passi: grossolana (passo 2) poi fine attorno al migliore
            for (int pass = 0; pass < 2; pass++) {
                int cx = pass == 0 ? 0 : bdx, cy = pass == 0 ? 0 : bdy, r = pass == 0 ? RAD : 1, st = pass == 0 ? 2 : 1;
                for (int dy = cy - r; dy <= cy + r; dy += st) for (int dx = cx - r; dx <= cx + r; dx += st) {
                    if (dx < -RAD || dx > RAD || dy < -RAD || dy > RAD) continue;
                    int xs = x0 + dx, ys = y0 + dy;
                    if (xs < 0 || ys < 0 || xs + BLK > w || ys + BLK > h) continue;
                    int sad = 0;
                    for (int y = 0; y < BLK && sad < best; y++) {
                        int ia = (y0 + y) * w + x0, ib = (ys + y) * w + xs;
                        for (int x = 0; x < BLK; x++) sad += Math.abs((a[ia + x] & 255) - (b[ib + x] & 255));
                    }
                    // piccola preferenza per il moto nullo (zone piatte)
                    if (dx == 0 && dy == 0) sad -= BLK * 2;
                    if (sad < best) { best = sad; bdx = dx; bdy = dy; }
                }
            }
            fx[by * bw + bx] = bdx; fy[by * bw + bx] = bdy;
        }
        // mediana 3x3 (toglie i vettori sbagliati) e codifica
        byte[] out = new byte[bw * bh * 4];
        int[] wx = new int[9], wy = new int[9];
        int[] allx = new int[bw * bh], ally = new int[bw * bh];
        for (int by = 0; by < bh; by++) for (int bx = 0; bx < bw; bx++) {
            int k = 0;
            for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) {
                int xx = Math.max(0, Math.min(bw - 1, bx + i)), yy = Math.max(0, Math.min(bh - 1, by + j));
                wx[k] = fx[yy * bw + xx]; wy[k] = fy[yy * bw + xx]; k++;
            }
            java.util.Arrays.sort(wx); java.util.Arrays.sort(wy);
            int mx = wx[4], my = wy[4];
            int o = (by * bw + bx) * 4;                       // righe gia' dal basso (lette con glReadPixels)
            out[o] = (byte) Math.round((mx / (float) RAD * 0.5f + 0.5f) * 255);
            out[o + 1] = (byte) Math.round((my / (float) RAD * 0.5f + 0.5f) * 255);
            out[o + 3] = (byte) 255;
            allx[by * bw + bx] = mx; ally[by * bw + bx] = my;
        }
        if (global != null) {
            java.util.Arrays.sort(allx); java.util.Arrays.sort(ally);
            global[0] = allx[allx.length / 2]; global[1] = ally[ally.length / 2];
        }
        return out;
    }
}
