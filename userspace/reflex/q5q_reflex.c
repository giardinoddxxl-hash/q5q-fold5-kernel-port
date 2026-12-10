/*
 * q5q_reflex (Q5Q M480) - regista di Fold Reflex.
 *  - ogni 150 ms guarda l'app in primo piano (cpuset top-app);
 *  - se è un gioco (in lista, oppure con un motore di gioco caricato) attiva il
 *    layer Vulkan VK_LAYER_FOLD_latency (la libreria resta installata; si accende
 *    solo debug.vulkan.layers) prima che il gioco crei l'istanza Vulkan;
 *  - salta i giochi con anti-cheat ACE/TP (libanogs, libtersafe, ...);
 *  - durante il gioco: InputReader/InputDispatcher in tempo reale (FIFO 1) e
 *    compattazione della memoria all'avvio del gioco; alla fine tutto torna com'era.
 *  - guardia (M488): un gioco viene escluso solo se va in crash dentro il layer (tombstone con il layer nel backtrace).
 */
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <time.h>
#include <unistd.h>

#define D "/data/local/debug/vulkan/"
#define LISTA D "fold_reflex_giochi.txt"
#define CONF D "fold_reflex.conf"
#define ESCLUSI "/data/misc/q5q/reflex/esclusi.txt"
#define STATO "/data/misc/q5q/logs/reflex.txt"
#define LAYER "VK_LAYER_FOLD_latency"

static volatile sig_atomic_t fine;
static void sig(int s) { (void)s; fine = 1; }

static long long ms(void) {
    struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}
static void klog(const char *f, ...) {
    char b[300]; va_list a; va_start(a, f); vsnprintf(b, sizeof b, f, a); va_end(a);
    int fd = open("/dev/kmsg", O_WRONLY | O_CLOEXEC);
    if (fd >= 0) { dprintf(fd, "Q5Q-REFLEX: %s\n", b); close(fd); }
    FILE *l = fopen("/data/misc/q5q/logs/reflex.log", "a");
    if (l) {
        time_t t = time(NULL); struct tm tm; localtime_r(&t, &tm);
        fprintf(l, "%02d-%02d %02d:%02d:%02d %s\n", tm.tm_mon + 1, tm.tm_mday, tm.tm_hour, tm.tm_min, tm.tm_sec, b);
        fclose(l);
    }
}
static int leggi(const char *p, char *b, int n) {
    int fd = open(p, O_RDONLY | O_CLOEXEC); if (fd < 0) return -1;
    int r = read(fd, b, n - 1); close(fd);
    if (r < 0) r = 0; b[r] = 0; return r;
}
static int scrivi(const char *p, const char *v) {
    int fd = open(p, O_WRONLY | O_CLOEXEC); if (fd < 0) return -1;
    int r = write(fd, v, strlen(v)); close(fd); return r;
}

/* ---- configurazione: boost=ms ucl=percento rt=0/1 ---- */
static int c_boost = 0, c_ucl = 0, c_rt = 1;
static void conf(void) {
    char b[1024]; if (leggi(CONF, b, sizeof b) <= 0) return;
    char *p;
    if ((p = strstr(b, "boost="))) c_boost = atoi(p + 6);
    if ((p = strstr(b, "ucl="))) c_ucl = atoi(p + 4);
    if ((p = strstr(b, "rt="))) c_rt = atoi(p + 3);
    if (c_boost < 0) c_boost = 0;
    if (c_boost > 500) c_boost = 500;
    if (c_ucl < 0) c_ucl = 0;
    if (c_ucl > 80) c_ucl = 80;
}

/* ---- lista giochi ---- */
static int in_file(const char *file, const char *pkg) {
    FILE *f = fopen(file, "r"); if (!f) return 0;
    char r[512], p[200]; int ok = 0;
    while (fgets(r, sizeof r, f)) if (r[0] != '#' && sscanf(r, "%199s", p) == 1 && !strcmp(p, pkg)) { ok = 1; break; }
    fclose(f); return ok;
}
static void aggiungi(const char *pkg) {
    FILE *f = fopen(LISTA, "a"); if (!f) return;
    fprintf(f, "%s\n", pkg); fclose(f); chmod(LISTA, 0644);
    klog("nuovo gioco riconosciuto: %s (se aveva già avviato Vulkan, Reflex vale dal prossimo avvio)", pkg);
}


/* ---- M498: profili per gioco scelti nel Game Space (persist.sys.q5q.reflex.<pkg> = min | flu | off) ----
 * Le righe generate finiscono con "#p" (il layer ignora le parole che non conosce). "off" mette il gioco
 * negli esclusi e lo ricorda in profili_off.txt per poterlo togliere se il profilo cambia. */
#define PROF_OFF "/data/misc/q5q/reflex/profili_off.txt"
#define MAXPROF 64
static char prof_pkg[MAXPROF][160], prof_val[MAXPROF][8]; static int nprof;
static void prof_val_cb(void *c, const char *n, const char *v, uint32_t ser) {
    (void)c; (void)ser;
    const char *pre = "persist.sys.q5q.reflex.";
    if (strncmp(n, pre, strlen(pre)) || nprof >= MAXPROF) return;
    snprintf(prof_pkg[nprof], sizeof prof_pkg[0], "%s", n + strlen(pre));
    snprintf(prof_val[nprof], sizeof prof_val[0], "%s", v);
    nprof++;
}
static void prof_cb(const prop_info *pi, void *u) { (void)u; __system_property_read_callback(pi, prof_val_cb, NULL); }
static const char *prof_di(const char *pkg) {
    for (int i = 0; i < nprof; i++) if (!strcmp(prof_pkg[i], pkg)) return prof_val[i];
    return NULL;
}
/* riscrive "file" togliendo le righe di pkg (o quelle "#p") e aggiungendo extra; rename atomico; 1 se cambiato */
static int riscrivi(const char *file, int (*togli)(const char *riga, const char *p), const char *extra) {
    char vecchio[16384] = "", nuovo[16384] = ""; size_t nv = 0, nn = 0;
    FILE *f = fopen(file, "r");
    if (f) { nv = fread(vecchio, 1, sizeof vecchio - 1, f); vecchio[nv] = 0; fclose(f); }
    char *sv = NULL, copia[16384]; snprintf(copia, sizeof copia, "%s", vecchio);
    for (char *r = strtok_r(copia, "\n", &sv); r; r = strtok_r(NULL, "\n", &sv)) {
        char p[200] = ""; sscanf(r, "%199s", p);
        if (togli(r, p)) continue;
        nn += snprintf(nuovo + nn, sizeof nuovo - nn, "%s\n", r);
        if (nn >= sizeof nuovo) return 0;
    }
    if (extra && *extra) nn += snprintf(nuovo + nn, sizeof nuovo - nn, "%s", extra);
    if (nn >= sizeof nuovo || !strcmp(nuovo, vecchio)) return 0;
    char tmp[256]; snprintf(tmp, sizeof tmp, "%s.nuovo", file);
    f = fopen(tmp, "w"); if (!f) return 0;
    fwrite(nuovo, 1, nn, f); fclose(f); chmod(tmp, 0644);
    return rename(tmp, file) == 0;
}
static int togli_lista(const char *r, const char *p) {
    if (strstr(r, "#p")) return 1;                                   /* righe di profilo: rigenerate */
    return prof_di(p) != NULL;                                         /* gioco con profilo: la riga la rigeneriamo noi */
}
static int togli_off(const char *r, const char *p) { (void)r; (void)p; return 1; }   /* profili_off.txt riscritto per intero */
static int togli_esclusi_vecchi(const char *r, const char *p) {
    (void)r;
    if (!in_file(PROF_OFF, p)) return 0;                              /* escluso per altri motivi: resta */
    const char *v = prof_di(p); return !v || strcmp(v, "off");
}
static void sincronizza_profili(void) {
    nprof = 0; __system_property_foreach(prof_cb, NULL);
    char extra[8192] = "", extra_off[8192] = ""; size_t ne = 0, no = 0;
    for (int i = 0; i < nprof; i++) {
        /* bilanciato ("" o "bil") = riga semplice: il gioco resta nella lista (serve ai giochi ANGLE senza motore riconosciuto) */
        const char *v = prof_val[i], *opz = !strcmp(v, "min") ? "margine=1.0" : !strcmp(v, "flu") ? "misura" : strcmp(v, "off") ? "" : NULL;
        if (opz && ne < sizeof extra - 200) ne += snprintf(extra + ne, sizeof extra - ne, "%s %s #p\n", prof_pkg[i], opz);
        if (!strcmp(v, "off") && no < sizeof extra_off - 200) no += snprintf(extra_off + no, sizeof extra_off - no, "%s\n", prof_pkg[i]);
    }
    int c = riscrivi(LISTA, togli_lista, extra);
    /* esclusi: toglie quelli che avevamo messo noi e non sono piu' "off", poi aggiunge gli "off" mancanti */
    char add[8192] = ""; size_t na = 0;
    for (int i = 0; i < nprof; i++) if (!strcmp(prof_val[i], "off") && !in_file(ESCLUSI, prof_pkg[i]) && na < sizeof add - 200)
        na += snprintf(add + na, sizeof add - na, "%s\n", prof_pkg[i]);
    c |= riscrivi(ESCLUSI, togli_esclusi_vecchi, add);
    char add2[8192] = ""; size_t n2 = 0;
    for (int i = 0; i < nprof; i++) if (!strcmp(prof_val[i], "off") && !in_file(D "fold_reflex_esclusi.txt", prof_pkg[i]) && n2 < sizeof add2 - 200)
        n2 += snprintf(add2 + n2, sizeof add2 - n2, "%s\n", prof_pkg[i]);
    c |= riscrivi(D "fold_reflex_esclusi.txt", togli_esclusi_vecchi, add2);
    riscrivi(PROF_OFF, togli_off, extra_off);
    if (c) klog("profili Game Space applicati (%d giochi con profilo)", nprof);
}

/* 1 gioco, 0 no, -1 anti-cheat */
static int esamina(int pid) {
    char p[64]; snprintf(p, sizeof p, "/proc/%d/maps", pid);
    FILE *f = fopen(p, "r"); if (!f) return 0;
    char r[512]; int g = 0, ac = 0;
    static const char *motori[] = { "libunity.so", "libil2cpp.so", "libUE4.so", "libUnreal.so", "libUnrealGame",
        "libcocos2d", "libgodot", "libGameCore", "libmonobdwgc", "libNativeGame", "libgame.so", NULL };
    static const char *anticheat[] = { "libanogs", "libanort", "libtersafe", "libtprt", "libTBlueData", "libmsaoaidsec", NULL };
    while (fgets(r, sizeof r, f)) {
        char *s = strrchr(r, '/'); if (!s) continue;
        for (int i = 0; motori[i]; i++) if (strstr(s, motori[i])) g = 1;
        for (int i = 0; anticheat[i]; i++) if (strstr(s, anticheat[i])) ac = 1;
    }
    fclose(f);
    return ac ? -1 : g;
}

static int pkg_di(int pid, char *out, int n) {
    char p[64]; snprintf(p, sizeof p, "/proc/%d/cmdline", pid);
    if (leggi(p, out, n) <= 0 || out[0] == '/' || !strchr(out, '.')) return 0;
    char *c = strchr(out, ':'); if (c) *c = 0;
    return 1;
}

/* ---- attivazione layer: la libreria resta sempre installata, si accende solo la proprietà ---- */
static int layer_on;
static void layer(int on) {
    if (on == layer_on) return;
    __system_property_set("debug.vulkan.layers", on ? LAYER : "");
    layer_on = on;
}

/* ---- InputReader / InputDispatcher in tempo reale ---- */
static void input_rt(int on) {
    DIR *d = opendir("/proc"); if (!d) return;
    struct dirent *e; char b[256];
    while ((e = readdir(d))) {
        int pid = atoi(e->d_name); if (pid <= 0) continue;
        char p[64]; snprintf(p, sizeof p, "/proc/%d/cmdline", pid);
        if (leggi(p, b, sizeof b) <= 0 || strcmp(b, "system_server")) continue;
        char tp[64]; snprintf(tp, sizeof tp, "/proc/%d/task", pid);
        DIR *t = opendir(tp); if (!t) break;
        struct dirent *te;
        while ((te = readdir(t))) {
            int tid = atoi(te->d_name); if (tid <= 0) continue;
            char cp[96]; snprintf(cp, sizeof cp, "/proc/%d/task/%d/comm", pid, tid);
            if (leggi(cp, b, sizeof b) <= 0) continue;
            if (strncmp(b, "InputReader", 11) && strncmp(b, "InputDispatcher", 15)) continue;
            struct sched_param sp = { .sched_priority = on ? 1 : 0 };
            if (sched_setscheduler(tid, on ? SCHED_FIFO : SCHED_OTHER, &sp) != 0)
                klog("sched %d: %s", tid, strerror(errno));
        }
        closedir(t); break;
    }
    closedir(d);
}

/* ---- tocco ---- */
#define MAXT 6
static int tfd[MAXT], nt;
__attribute__((unused)) static void apri_touch(void) {
    DIR *d = opendir("/dev/input"); if (!d) return;
    struct dirent *e;
    while ((e = readdir(d)) && nt < MAXT) {
        if (strncmp(e->d_name, "event", 5)) continue;
        char p[64]; snprintf(p, sizeof p, "/dev/input/%s", e->d_name);
        int fd = open(p, O_RDONLY | O_NONBLOCK | O_CLOEXEC); if (fd < 0) continue;
        unsigned long abs[(ABS_MAX + 64) / 64] = { 0 };
        if (ioctl(fd, EVIOCGBIT(EV_ABS, sizeof abs), abs) >= 0 &&
            (abs[ABS_MT_POSITION_X / 64] >> (ABS_MT_POSITION_X % 64)) & 1) {
            char nome[80] = "?"; ioctl(fd, EVIOCGNAME(sizeof nome), nome);
            klog("schermo tattile: %s (%s)", p, nome);
            tfd[nt++] = fd;
        } else close(fd);
    }
    closedir(d);
}


static void stato(const char *gioco, long tocchi, long spinte) {
    FILE *f = fopen(STATO ".tmp", "w"); if (!f) return;
    fprintf(f, "gioco_attivo=%s\nlayer=%s\ntocchi=%ld\nspinte=%ld\nboost_ms=%d ucl=%d rt=%d\n",
            gioco[0] ? gioco : "-", layer_on ? "acceso" : "spento", tocchi, spinte, c_boost, c_ucl, c_rt);
    fclose(f); rename(STATO ".tmp", STATO);
}


#include <dirent.h>
#include <sys/stat.h>
/* M488: vero se in /data/tombstones c'e' un crash recente di pkg con il layer nel backtrace */
static int crash_nel_layer(const char *pkg, long long dopo_ms) {
    DIR *d = opendir("/data/tombstones"); if (!d) return 0;
    struct dirent *e; int si = 0; char p[300], tag[260];
    snprintf(tag, sizeof tag, ">>> %s <<<", pkg);
    static char buf[262144];
    while ((e = readdir(d)) && !si) {
        if (strncmp(e->d_name, "tombstone_", 10) || strstr(e->d_name, ".pb")) continue;
        snprintf(p, sizeof p, "/data/tombstones/%s", e->d_name);
        struct stat st; if (stat(p, &st)) continue;
        struct timespec now; clock_gettime(CLOCK_REALTIME, &now);
        if ((long long)(now.tv_sec - st.st_mtime) * 1000 > 90000) continue;   /* solo crash degli ultimi 90 s */
        FILE *f = fopen(p, "r"); if (!f) continue;
        size_t n = fread(buf, 1, sizeof buf - 1, f); fclose(f); buf[n] = 0;
        char *a = strstr(buf, tag); if (!a) continue;
        char *bt = strstr(a, "backtrace:"); if (!bt) continue;
        char *fine_bt = strstr(bt, "\n\n"); if (fine_bt) *fine_bt = 0;
        if (strstr(bt, "libVkLayer_fold_latency")) si = 1;
    }
    closedir(d); (void)dopo_ms; return si;
}

int main(void) {
    signal(SIGTERM, sig); signal(SIGINT, sig); signal(SIGHUP, sig);
    conf();
    layer_on = 1; layer(0);
    /* il tocco e la CPU li gestisce già 83-cpugpu: qui solo layer e priorità dell'input */
    klog("avviato: %d schermi tattili, boost %d ms, uclamp %d, rt %d", nt, c_boost, c_ucl, c_rt);

    int visti_pid[64] = { 0 }, visti_esito[64] = { 0 }, nv = 0;
    long long visti_t[64] = { 0 }, visti_ric[64] = { 0 };
    char gioco[200] = "", ultimo[200] = "";
    long long ultimo_visto = 0, prossimo_stato = 0;
    long tocchi = 0, spinte = 0;
    int rt = 0;
    int gioco_pid = 0; long long gioco_da = 0;

    while (!fine) {
        long long t = ms();
        { static long long ult_prof; if (t - ult_prof > 3000) { ult_prof = t; sincronizza_profili(); } }
        if (access("/data/misc/q5q/reflex.off", F_OK) == 0) break;

        /* app in primo piano */
        char b[2048], pkg[200]; int trovato = 0;
        if (leggi("/dev/cpuset/top-app/cgroup.procs", b, sizeof b) > 0) {
            for (char *s = strtok(b, "\n"); s && !trovato; s = strtok(NULL, "\n")) {
                int pid = atoi(s); if (pid <= 0) continue;
                if (!pkg_di(pid, pkg, sizeof pkg)) continue;
                if (!strcmp(pkg, "com.android.systemui") || strstr(pkg, "launcher")) continue;
                int es = -2, slot = -1;
                for (int i = 0; i < 64 && i < (nv < 64 ? nv : 64); i++) if (visti_pid[i] == pid) { es = visti_esito[i]; slot = i; break; }
                /* processo appena nato: il motore di gioco può non essere ancora caricato, riguardiamo per 20 s */
                if (es == 0 && slot >= 0 && t - visti_t[slot] < 20000 && t - visti_ric[slot] >= 500) {
                    visti_ric[slot] = t;
                    if (!in_file(ESCLUSI, pkg)) {
                        int e2 = esamina(pid);
                        if (e2 != 0) { visti_esito[slot] = es = e2;
                            if (e2 == 1) aggiungi(pkg); else klog("%s ha un anti-cheat: escluso", pkg); }
                    }
                }
                if (es == -2) {
                    if (in_file(ESCLUSI, pkg)) es = 0;
                    else if (in_file(LISTA, pkg)) es = 1;
                    else {
                        es = esamina(pid);
                        if (es == 1) aggiungi(pkg);
                        else if (es == -1) klog("%s ha un anti-cheat: escluso", pkg);
                    }
                    visti_pid[nv % 64] = pid; visti_esito[nv % 64] = es; visti_t[nv % 64] = t; visti_ric[nv % 64] = t; nv++;
                }
                if (es == 1) { trovato = 1; snprintf(gioco, sizeof gioco, "%s", pkg); if (pid != gioco_pid) { gioco_pid = pid; gioco_da = t; } }
            }
        }
        /* guardia (M488): si esclude un gioco SOLO se e' davvero andato in crash dentro il layer Reflex
         * (tombstone con libVkLayer_fold_latency nel backtrace del thread che si e' rotto).
         * Chiusure normali, force-stop, riavvii o crash d'altro tipo non lo escludono piu'. */
        static long long morto_t = 0; static char morto_pkg[200];
        if (gioco_pid && layer_on && kill(gioco_pid, 0) != 0 && errno == ESRCH) {
            if (t - gioco_da < 60000 && ultimo[0]) { morto_t = t; snprintf(morto_pkg, sizeof morto_pkg, "%s", ultimo); }
            gioco_pid = 0;
        }
        if (morto_t && t - morto_t > 1500) {
            if (crash_nel_layer(morto_pkg, morto_t - 70000)) {
                FILE *f = fopen(ESCLUSI, "a");
                if (f) { fprintf(f, "%s\n", morto_pkg); fclose(f); chmod(ESCLUSI, 0644); }
                f = fopen(D "fold_reflex_esclusi.txt", "a");
                if (f) { fprintf(f, "%s\n", morto_pkg); fclose(f); chmod(D "fold_reflex_esclusi.txt", 0644); }
                klog("%s e' andato in crash dentro il layer Reflex: escluso (togli la riga da esclusi.txt per riprovare)", morto_pkg);
                nv = 0; morto_t = 0;
            } else if (t - morto_t > 8000) morto_t = 0;   /* nessun crash del layer: resta in Reflex */
        }
        /* M484: "*" nella lista = Reflex forzato per tutte le app: layer sempre disponibile */
        static long long ult_tutte; static int tutte;
        if (t - ult_tutte > 2000) { tutte = in_file(LISTA, "*"); ult_tutte = t; }
        if (tutte) {
            if (!layer_on) { layer(1); klog("modalita' tutte le app: layer sempre acceso"); }
            if (c_rt && !rt) { input_rt(1); rt = 1; }
            ultimo_visto = t;
        }
        if (trovato) {
            ultimo_visto = t;
            if (!layer_on || strcmp(ultimo, gioco)) {
                layer(1);
                if (c_rt && !rt) { input_rt(1); rt = 1; }
                scrivi("/proc/sys/vm/compact_memory", "1");
                klog("gioco in primo piano: %s (layer acceso)", gioco);
                snprintf(ultimo, sizeof ultimo, "%s", gioco);
            }
        } else if (layer_on && t - ultimo_visto > 3000) {
            layer(0);
            if (rt) { input_rt(0); rt = 0; }
            klog("nessun gioco in primo piano (layer spento)");
            gioco[0] = 0; ultimo[0] = 0;
        }

        /* tocco: aspetta eventi fino a 150 ms */
        struct pollfd pf[MAXT];
        for (int i = 0; i < nt; i++) { pf[i].fd = tfd[i]; pf[i].events = POLLIN; pf[i].revents = 0; }
        int attesa = 150;
        int n = nt ? poll(pf, nt, attesa) : (usleep(attesa * 1000), 0);
        if (n > 0) {
            for (int i = 0; i < nt; i++) {
                if (!(pf[i].revents & POLLIN)) continue;
                struct input_event ev[64]; ssize_t r;
                while ((r = read(tfd[i], ev, sizeof ev)) > 0) {
                    if (!layer_on || !c_boost) continue;
                    for (int k = 0; k < (int)(r / sizeof ev[0]); k++) {
                        if (ev[k].type == EV_ABS && (ev[k].code == ABS_MT_TRACKING_ID || ev[k].code == ABS_MT_POSITION_X ||
                                                    ev[k].code == ABS_MT_POSITION_Y)) {
                            if (ev[k].code == ABS_MT_TRACKING_ID && ev[k].value >= 0) tocchi++;
                            (void)spinte;
                        }
                    }
                }
            }
        }
        if (t >= prossimo_stato) { stato(gioco, tocchi, spinte); prossimo_stato = t + 5000; conf(); }
    }
    layer(0); if (rt) input_rt(0);
    stato("", tocchi, spinte);
    klog("fermato");
    return 0;
}
