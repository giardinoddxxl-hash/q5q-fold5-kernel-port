/*
 * Fold Reflex (Q5Q M480) - layer Vulkan VK_LAYER_FOLD_latency
 *
 * Cosa fa, solo nei processi elencati in fold_reflex_giochi.txt:
 *  1. limita i frame in coda: dopo il present del frame N aspetta che la GPU
 *     abbia finito il frame N-1 (max 1 frame pre-renderizzato, come
 *     "Ultra Low Latency"/Anti-Lag 1);
 *  2. pacing just-in-time con VK_GOOGLE_display_timing: misura il tempo fra
 *     il present e la comparsa reale sul pannello; se il gioco tiene i 120 Hz
 *     e i frame aspettano in coda nel compositore, ritarda l'inizio del frame
 *     successivo di quanto serve per togliere l'attesa (l'input viene letto
 *     più tardi, quindi è più fresco). Se il gioco perde frame la pausa scende.
 *  3. opzionale: MAILBOX al posto di FIFO, LOD bias e filtro anisotropico.
 * Negli altri processi il layer passa tutto al livello successivo.
 */
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>
#ifdef __ANDROID__
#include <vulkan/vk_layer_interface.h>   /* loader Android: stessi campi iniziali */
#define VK_LAYER_LINK_INFO VK_LAYER_FUNCTION_LINK
#else
#include <vulkan/vk_layer.h>
#endif
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <errno.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "FoldReflex", __VA_ARGS__)
#define CONF_DIR "/data/local/debug/vulkan/"
#else
#define LOGI(...) do { fprintf(stderr, "FoldReflex: " __VA_ARGS__); fputc('\n', stderr); } while (0)
#define CONF_DIR "./"
#endif

#define LAYER_NAME "VK_LAYER_FOLD_latency"
#define EXPORT __attribute__((visibility("default")))
#define MAXOBJ 16
#define RING 64

/* ---------------- configurazione ---------------- */
static struct {
    int attivo;        /* processo in lista */
    int pacing;        /* 1 = coda + just-in-time */
    int mailbox;       /* 1 = MAILBOX se disponibile */
    float lod;         /* bias LOD aggiunto ai sampler */
    int aniso;         /* 0 = non toccare, altrimenti max anisotropia */
    int tutte;         /* attivo per la modalita' tutte le app */
    float margine_ms;  /* margine sopra la latenza minima osservata */
    char nome[128];
    int misura;        /* M495: misura senza pausa JIT (confronto) */
    int adattivo;      /* M497: scorta adattiva (sperimentale: su Castle Clash peggiora, spenta di serie) */
} cfg = { 0, 1, 0, 0.0f, 0, 0, 1.0f, "", 0, 0 };

static pthread_once_t cfg_once = PTHREAD_ONCE_INIT;

static void leggi_opzioni(const char *s) {
    char buf[256]; snprintf(buf, sizeof buf, "%s", s);
    char *sv = NULL;
    for (char *t = strtok_r(buf, " \t\r\n", &sv); t; t = strtok_r(NULL, " \t\r\n", &sv)) {
        if (!strcmp(t, "mailbox")) cfg.mailbox = 1;
        else if (!strcmp(t, "fifo")) cfg.mailbox = 0;
        else if (!strcmp(t, "nopacing")) cfg.pacing = 0;
        else if (!strcmp(t, "misura")) cfg.misura = 1;
        else if (!strcmp(t, "adattivo")) cfg.adattivo = 1;
        else if (!strncmp(t, "lod=", 4)) cfg.lod = strtof(t + 4, NULL);
        else if (!strncmp(t, "aniso=", 6)) cfg.aniso = atoi(t + 6);
        else if (!strncmp(t, "margine=", 8)) cfg.margine_ms = strtof(t + 8, NULL);
    }
    if (cfg.lod < -1.0f) cfg.lod = -1.0f;
    if (cfg.lod > 2.0f) cfg.lod = 2.0f;
    if (cfg.aniso < 0) cfg.aniso = 0;
    if (cfg.aniso > 16) cfg.aniso = 16;
    if (cfg.margine_ms < 0.1f) cfg.margine_ms = 0.1f;
    if (cfg.margine_ms > 8.0f) cfg.margine_ms = 8.0f;
}

static int di_sistema(const char *n) {
    static const char *pre[] = { "com.android.", "android.", "com.google.android.gms", "com.google.android.gsf",
        "com.q5q.", "org.q5q.", "com.qualcomm.", "com.qti.", "vendor.", "org.lineageos.", "com.samsung.", "system", NULL };
    if (!n[0] || n[0] == '/' || !strchr(n, '.')) return 1;      /* demoni e servizi nativi */
    for (int i = 0; pre[i]; i++) if (!strncmp(n, pre[i], strlen(pre[i]))) return 1;
    return 0;
}
static int escluso(const char *n) {
    FILE *f = fopen(CONF_DIR "fold_reflex_esclusi.txt", "r"); if (!f) return 0;
    char r[256], p[200]; int e = 0;
    while (fgets(r, sizeof r, f)) if (sscanf(r, "%199s", p) == 1 && !strcmp(p, n)) { e = 1; break; }
    fclose(f); return e;
}
static int anticheat(void) {
    FILE *f = fopen("/proc/self/maps", "r"); if (!f) return 0;
    char r[512]; int a = 0;
    while (!a && fgets(r, sizeof r, f))
        if (strstr(r, "libanogs") || strstr(r, "libanort") || strstr(r, "libtersafe") || strstr(r, "libtprt")) a = 1;
    fclose(f); return a;
}

static int motore_di_gioco(void) {
    FILE *f = fopen("/proc/self/maps", "r"); if (!f) return 0;
    static const char *m[] = { "libunity.so", "libil2cpp.so", "libUE4.so", "libUnreal", "libcocos2d", "libgodot",
        "libGameCore", "libmonobdwgc", "libNativeGame", "libgame.so", "libmain.so", NULL };
    char r[512]; int g = 0;
    while (!g && fgets(r, sizeof r, f)) { char *b = strrchr(r, '/'); if (b) for (int i = 0; m[i]; i++) if (strstr(b, m[i])) { g = 1; break; } }
    fclose(f); return g;
}

static void carica_cfg(void) {
    FILE *f = fopen("/proc/self/cmdline", "r");
    if (f) { size_t n = fread(cfg.nome, 1, sizeof cfg.nome - 1, f); cfg.nome[n] = 0; fclose(f); }
    char *c = strchr(cfg.nome, ':'); if (c) *c = 0;   /* com.gioco:servizio -> com.gioco */
#ifndef __ANDROID__
    const char *e = getenv("FOLD_REFLEX_NOME"); if (e) snprintf(cfg.nome, sizeof cfg.nome, "%s", e);
#endif
    if (access(CONF_DIR "fold_reflex.off", F_OK) == 0) return;
    char riga[512];
    f = fopen(CONF_DIR "fold_reflex.conf", "r");          /* opzioni globali */
    if (f) { while (fgets(riga, sizeof riga, f)) if (riga[0] != '#') leggi_opzioni(riga); fclose(f); }
    f = fopen(CONF_DIR "fold_reflex_giochi.txt", "r");    /* pkg [opzioni] */
    if (!f) return;
    char tutte[512] = ""; int ha_tutte = 0;
    while (fgets(riga, sizeof riga, f)) {
        if (riga[0] == '#') continue;
        char pkg[160] = ""; int off = 0;
        if (sscanf(riga, "%159s%n", pkg, &off) != 1) continue;
        if (!strcmp(pkg, cfg.nome)) { cfg.attivo = 1; leggi_opzioni(riga + off); break; }
        if (!strcmp(pkg, "*")) { ha_tutte = 1; snprintf(tutte, sizeof tutte, "%s", riga + off); }
    }
    fclose(f);
    /* M484: "*" = Reflex forzato per qualunque app, tranne sistema, esclusi e anti-cheat */
    if (!cfg.attivo && ha_tutte && !di_sistema(cfg.nome) && !escluso(cfg.nome) && !anticheat()) {
        cfg.attivo = 1; cfg.tutte = 1; leggi_opzioni(tutte);
    }
    if (cfg.attivo)
        LOGI("attivo per %s: pacing=%d mailbox=%d lod=%.2f aniso=%d margine=%.1fms",
             cfg.nome, cfg.pacing, cfg.mailbox, cfg.lod, cfg.aniso, cfg.margine_ms);
}
static void cfg_init(void) { pthread_once(&cfg_once, carica_cfg); }

static inline uint64_t ora_ns(void) {
    struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
    return (uint64_t)t.tv_sec * 1000000000ull + (uint64_t)t.tv_nsec;
}

/* ---------------- tabelle ---------------- */
static inline void *chiave(const void *h) { return *(void *const *)h; }

typedef struct {
    void *key;
    VkInstance inst;
    PFN_vkGetInstanceProcAddr gipa;
    PFN_vkDestroyInstance DestroyInstance;
    PFN_vkEnumerateDeviceExtensionProperties EnumDevExt;
    PFN_vkGetPhysicalDeviceProperties GetPDProps;
    PFN_vkGetPhysicalDeviceFeatures GetPDFeatures;
    PFN_vkGetPhysicalDeviceSurfacePresentModesKHR GetPresentModes;
    int attivo;
} Inst;

typedef struct {
    VkSwapchainKHR sc;
    uint64_t periodo;          /* ns */
    uint64_t t_call[RING];     /* istante del present per presentID */
    uint32_t id;
    int64_t N;                 /* tempo necessario inizio->schermo (ns) */
    VkPastPresentationTimingGOOGLE cond[32]; uint32_t ncond;   /* tempi letti dall'app, copiati per noi */
    uint32_t w_n, w_salti, spento;
    uint64_t t_inizio[RING];   /* inizio del frame per presentID */
    int64_t t_acq[RING];       /* attesa in acquire per presentID */
    int64_t attesa_acq;        /* tempo bloccato in vkAcquireNextImage dall'ultimo present */
    int calma, svuota;
    uint64_t ultimo_actual;
    int64_t pausa;             /* ns di attesa dopo il present */
    uint64_t ritorno;          /* quando abbiamo restituito il controllo al gioco */
    int64_t lavoro;            /* tempo di lavoro del gioco per frame (massimo che decade) */
    /* statistiche */
    int64_t scorta; uint32_t ok_fr; double st_scorta; uint32_t st_sv, st_jit, dopo_svuota, st_cpu, st_gpu; double st_cpumax, st_cpusum; uint64_t st_t0; uint32_t st_n; double st_lat; uint32_t st_salti; double st_pausa; double st_marg; uint32_t st_coda;
} Swap;

typedef struct {
    void *key;
    VkDevice dev;
    Inst *inst;
    VkPhysicalDevice pd;
    PFN_vkGetDeviceProcAddr gdpa;
    PFN_vkDestroyDevice DestroyDevice;
    PFN_vkCreateSwapchainKHR CreateSwapchain;
    PFN_vkDestroySwapchainKHR DestroySwapchain;
    PFN_vkQueuePresentKHR QueuePresent;
    PFN_vkQueueSubmit QueueSubmit;
    PFN_vkCreateFence CreateFence;
    PFN_vkDestroyFence DestroyFence;
    PFN_vkWaitForFences WaitForFences;
    PFN_vkResetFences ResetFences;
    PFN_vkGetFenceStatus GetFenceStatus;
    PFN_vkCreateSampler CreateSampler;
    PFN_vkAcquireNextImageKHR Acquire;
    PFN_vkAcquireNextImage2KHR Acquire2;
    PFN_vkGetRefreshCycleDurationGOOGLE GetRefresh;
    PFN_vkGetPastPresentationTimingGOOGLE GetPast;
    int attivo;
    int timing;                 /* display_timing abilitato da noi */
    int app_timing;             /* l'app lo usa già: non tocchiamo i tempi */
    int aniso_ok;
    float max_aniso, max_bias;
    VkFence fence[2]; int fence_usata[2]; int fi;
    pthread_mutex_t mx;
    Swap sw[4];
} Dev;

static pthread_mutex_t g_mx = PTHREAD_MUTEX_INITIALIZER;
static Inst g_inst[MAXOBJ];
static Dev g_dev[MAXOBJ];

static Inst *trova_inst(const void *h) {
    void *k = chiave(h);
    for (int i = 0; i < MAXOBJ; i++) if (g_inst[i].key == k) return &g_inst[i];
    return NULL;
}
static Dev *trova_dev(const void *h) {
    void *k = chiave(h);
    for (int i = 0; i < MAXOBJ; i++) if (g_dev[i].key == k) return &g_dev[i];
    return NULL;
}

/* ---------------- istanza ---------------- */
static VKAPI_ATTR VkResult VKAPI_CALL fr_CreateInstance(const VkInstanceCreateInfo *ci,
        const VkAllocationCallbacks *al, VkInstance *out) {
    cfg_init();
    VkLayerInstanceCreateInfo *li = (VkLayerInstanceCreateInfo *)ci->pNext;
    while (li && !(li->sType == VK_STRUCTURE_TYPE_LOADER_INSTANCE_CREATE_INFO && li->function == VK_LAYER_LINK_INFO))
        li = (VkLayerInstanceCreateInfo *)li->pNext;
    if (!li || !li->u.pLayerInfo) return VK_ERROR_INITIALIZATION_FAILED;
    PFN_vkGetInstanceProcAddr gipa = li->u.pLayerInfo->pfnNextGetInstanceProcAddr;
    li->u.pLayerInfo = li->u.pLayerInfo->pNext;
    PFN_vkCreateInstance next = (PFN_vkCreateInstance)gipa(VK_NULL_HANDLE, "vkCreateInstance");
    if (!next) return VK_ERROR_INITIALIZATION_FAILED;
    VkResult r = next(ci, al, out);
    if (r != VK_SUCCESS) return r;
    pthread_mutex_lock(&g_mx);
    Inst *in = NULL;
    for (int i = 0; i < MAXOBJ; i++) if (!g_inst[i].key) { in = &g_inst[i]; break; }
    if (in) {
        memset(in, 0, sizeof *in);
        in->key = chiave(*out); in->inst = *out; in->gipa = gipa;
        /* l'interfaccia di Android (HWUI/Skia) presenta da sola a ogni vsync: Reflex solo sui motori di gioco */
        const char *eng = ci->pApplicationInfo && ci->pApplicationInfo->pEngineName ? ci->pApplicationInfo->pEngineName : "";
        const char *app = ci->pApplicationInfo && ci->pApplicationInfo->pApplicationName ? ci->pApplicationInfo->pApplicationName : "";
        in->attivo = cfg.attivo && strcmp(eng, "android framework") && strcmp(app, "android framework");
        /* in modalita' "tutte le app" l'OpenGL tradotto da ANGLE conta solo se nel processo c'e' un motore di gioco:
           altrimenti e' l'interfaccia dell'app (che con ANGLE per tutte passa anch'essa da Vulkan) */
        if (in->attivo && cfg.tutte && !strcmp(eng, "ANGLE") && !motore_di_gioco()) in->attivo = 0;
        if (cfg.attivo) LOGI("istanza Vulkan: app='%s' motore='%s' -> %s", app, eng, in->attivo ? "Reflex" : "lasciata com'e'");
        in->DestroyInstance = (PFN_vkDestroyInstance)gipa(*out, "vkDestroyInstance");
        in->EnumDevExt = (PFN_vkEnumerateDeviceExtensionProperties)gipa(*out, "vkEnumerateDeviceExtensionProperties");
        in->GetPDProps = (PFN_vkGetPhysicalDeviceProperties)gipa(*out, "vkGetPhysicalDeviceProperties");
        in->GetPDFeatures = (PFN_vkGetPhysicalDeviceFeatures)gipa(*out, "vkGetPhysicalDeviceFeatures");
        in->GetPresentModes = (PFN_vkGetPhysicalDeviceSurfacePresentModesKHR)gipa(*out, "vkGetPhysicalDeviceSurfacePresentModesKHR");
    }
    pthread_mutex_unlock(&g_mx);
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL fr_DestroyInstance(VkInstance inst, const VkAllocationCallbacks *al) {
    if (!inst) return;
    pthread_mutex_lock(&g_mx);
    Inst *in = trova_inst(inst);
    PFN_vkDestroyInstance d = in ? in->DestroyInstance : NULL;
    if (in) memset(in, 0, sizeof *in);
    pthread_mutex_unlock(&g_mx);
    if (d) d(inst, al);
}

/* ---------------- device ---------------- */
static int ha_ext(Inst *in, VkPhysicalDevice pd, const char *nome) {
    uint32_t n = 0;
    if (!in->EnumDevExt || in->EnumDevExt(pd, NULL, &n, NULL) != VK_SUCCESS || !n) return 0;
    VkExtensionProperties *p = calloc(n, sizeof *p); if (!p) return 0;
    int ok = 0;
    if (in->EnumDevExt(pd, NULL, &n, p) == VK_SUCCESS)
        for (uint32_t i = 0; i < n; i++) if (!strcmp(p[i].extensionName, nome)) { ok = 1; break; }
    free(p);
    return ok;
}

static VKAPI_ATTR VkResult VKAPI_CALL fr_CreateDevice(VkPhysicalDevice pd, const VkDeviceCreateInfo *ci,
        const VkAllocationCallbacks *al, VkDevice *out) {
    cfg_init();
    VkLayerDeviceCreateInfo *li = (VkLayerDeviceCreateInfo *)ci->pNext;
    while (li && !(li->sType == VK_STRUCTURE_TYPE_LOADER_DEVICE_CREATE_INFO && li->function == VK_LAYER_LINK_INFO))
        li = (VkLayerDeviceCreateInfo *)li->pNext;
    if (!li || !li->u.pLayerInfo) return VK_ERROR_INITIALIZATION_FAILED;
    PFN_vkGetInstanceProcAddr gipa = li->u.pLayerInfo->pfnNextGetInstanceProcAddr;
    PFN_vkGetDeviceProcAddr gdpa = li->u.pLayerInfo->pfnNextGetDeviceProcAddr;
    li->u.pLayerInfo = li->u.pLayerInfo->pNext;

    pthread_mutex_lock(&g_mx);
    Inst *in = trova_inst(pd);
    pthread_mutex_unlock(&g_mx);
    PFN_vkCreateDevice next = (PFN_vkCreateDevice)gipa(in ? in->inst : VK_NULL_HANDLE, "vkCreateDevice");
    if (!next) return VK_ERROR_INITIALIZATION_FAILED;

    VkDeviceCreateInfo nci = *ci;
    const char **ext = NULL;
    VkPhysicalDeviceFeatures feat;
    int vuole_timing = 0, app_timing = 0, aniso_ok = 0;

    if (in && in->attivo) {
        for (uint32_t i = 0; i < ci->enabledExtensionCount; i++)
            if (!strcmp(ci->ppEnabledExtensionNames[i], VK_GOOGLE_DISPLAY_TIMING_EXTENSION_NAME)) app_timing = 1;
        if (cfg.pacing && !app_timing && ha_ext(in, pd, VK_GOOGLE_DISPLAY_TIMING_EXTENSION_NAME)) {
            ext = malloc((ci->enabledExtensionCount + 1) * sizeof(char *));
            if (ext) {
                for (uint32_t i = 0; i < ci->enabledExtensionCount; i++) ext[i] = ci->ppEnabledExtensionNames[i];
                ext[ci->enabledExtensionCount] = VK_GOOGLE_DISPLAY_TIMING_EXTENSION_NAME;
                nci.enabledExtensionCount = ci->enabledExtensionCount + 1;
                nci.ppEnabledExtensionNames = ext;
                vuole_timing = 1;
            }
        }
        if (cfg.aniso > 0 && in->GetPDFeatures) {
            VkPhysicalDeviceFeatures sup; memset(&sup, 0, sizeof sup);
            in->GetPDFeatures(pd, &sup);
            if (sup.samplerAnisotropy) {
                const VkBaseInStructure *b = (const VkBaseInStructure *)ci->pNext;
                const VkPhysicalDeviceFeatures2 *f2 = NULL;
                for (; b; b = b->pNext) if (b->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2) f2 = (const void *)b;
                if (ci->pEnabledFeatures) {
                    feat = *ci->pEnabledFeatures; feat.samplerAnisotropy = VK_TRUE;
                    nci.pEnabledFeatures = &feat; aniso_ok = 1;
                } else if (f2) {
                    aniso_ok = f2->features.samplerAnisotropy ? 1 : 0;   /* non modifichiamo la catena dell'app */
                } else {
                    memset(&feat, 0, sizeof feat); feat.samplerAnisotropy = VK_TRUE;
                    nci.pEnabledFeatures = &feat; aniso_ok = 1;
                }
            }
        }
    }

    VkResult r = next(pd, &nci, al, out);
    if (r != VK_SUCCESS && (vuole_timing || nci.pEnabledFeatures != ci->pEnabledFeatures)) {
        LOGI("vkCreateDevice con le modifiche ha dato %d: riprovo senza", r);
        vuole_timing = 0; aniso_ok = 0;
        r = next(pd, ci, al, out);
    }
    free(ext);
    if (r != VK_SUCCESS) return r;

    pthread_mutex_lock(&g_mx);
    Dev *d = NULL;
    for (int i = 0; i < MAXOBJ; i++) if (!g_dev[i].key) { d = &g_dev[i]; break; }
    if (d) {
        memset(d, 0, sizeof *d);
        pthread_mutex_init(&d->mx, NULL);
        d->key = chiave(*out); d->dev = *out; d->inst = in; d->pd = pd; d->gdpa = gdpa;
#define G(n) d->n = (PFN_vk##n)gdpa(*out, "vk" #n)
        G(DestroyDevice);
        G(QueueSubmit); G(CreateFence); G(DestroyFence); G(WaitForFences); G(ResetFences);
        G(GetFenceStatus); G(CreateSampler);
        d->Acquire = (PFN_vkAcquireNextImageKHR)gdpa(*out, "vkAcquireNextImageKHR");
        d->Acquire2 = (PFN_vkAcquireNextImage2KHR)gdpa(*out, "vkAcquireNextImage2KHR");
#undef G
        d->CreateSwapchain = (PFN_vkCreateSwapchainKHR)gdpa(*out, "vkCreateSwapchainKHR");
        d->DestroySwapchain = (PFN_vkDestroySwapchainKHR)gdpa(*out, "vkDestroySwapchainKHR");
        d->QueuePresent = (PFN_vkQueuePresentKHR)gdpa(*out, "vkQueuePresentKHR");
        d->app_timing = app_timing;
        d->attivo = in && in->attivo;
        if (vuole_timing || (app_timing && d->attivo && cfg.pacing)) {
            d->GetRefresh = (PFN_vkGetRefreshCycleDurationGOOGLE)gdpa(*out, "vkGetRefreshCycleDurationGOOGLE");
            d->GetPast = (PFN_vkGetPastPresentationTimingGOOGLE)gdpa(*out, "vkGetPastPresentationTimingGOOGLE");
            d->timing = d->GetRefresh && d->GetPast;
        }
        d->aniso_ok = aniso_ok;
        d->max_aniso = 1.0f; d->max_bias = 0.0f;
        if (in && in->GetPDProps) {
            VkPhysicalDeviceProperties p; memset(&p, 0, sizeof p);
            in->GetPDProps(pd, &p);
            d->max_aniso = p.limits.maxSamplerAnisotropy;
            d->max_bias = p.limits.maxSamplerLodBias;
        }
        if (d->attivo)
            LOGI("device pronto: display_timing=%d (anche l'app=%d) aniso=%d", d->timing, app_timing, aniso_ok);
    }
    pthread_mutex_unlock(&g_mx);
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL fr_DestroyDevice(VkDevice dev, const VkAllocationCallbacks *al) {
    if (!dev) return;
    pthread_mutex_lock(&g_mx);
    Dev *d = trova_dev(dev);
    PFN_vkDestroyDevice dd = NULL;
    if (d) {
        dd = d->DestroyDevice;
        for (int i = 0; i < 2; i++) if (d->fence[i] && d->DestroyFence) d->DestroyFence(dev, d->fence[i], NULL);
        pthread_mutex_destroy(&d->mx);
        memset(d, 0, sizeof *d);
    }
    pthread_mutex_unlock(&g_mx);
    if (dd) dd(dev, al);
}

/* ---------------- swapchain ---------------- */
static VKAPI_ATTR VkResult VKAPI_CALL fr_CreateSwapchainKHR(VkDevice dev, const VkSwapchainCreateInfoKHR *ci,
        const VkAllocationCallbacks *al, VkSwapchainKHR *out) {
    pthread_mutex_lock(&g_mx); Dev *d = trova_dev(dev); pthread_mutex_unlock(&g_mx);
    if (!d || !d->CreateSwapchain) return VK_ERROR_INITIALIZATION_FAILED;
    VkSwapchainCreateInfoKHR n = *ci;
    if (d->attivo && cfg.mailbox && ci->presentMode == VK_PRESENT_MODE_FIFO_KHR && d->inst && d->inst->GetPresentModes) {
        uint32_t c = 0; VkPresentModeKHR m[16];
        if (d->inst->GetPresentModes(d->pd, ci->surface, &c, NULL) == VK_SUCCESS) {
            if (c > 16) c = 16;
            if (d->inst->GetPresentModes(d->pd, ci->surface, &c, m) >= 0)
                for (uint32_t i = 0; i < c; i++) if (m[i] == VK_PRESENT_MODE_MAILBOX_KHR) { n.presentMode = m[i]; break; }
        }
    }
    VkResult r = d->CreateSwapchain(dev, &n, al, out);
    if (r != VK_SUCCESS && n.presentMode != ci->presentMode) r = d->CreateSwapchain(dev, ci, al, out);
    if (r == VK_SUCCESS && d->attivo) {
        pthread_mutex_lock(&d->mx);
        Swap *s = NULL;
        for (int i = 0; i < 4; i++) if (d->sw[i].sc == *out || !d->sw[i].sc) { s = &d->sw[i]; break; }
        if (!s) s = &d->sw[0];
        memset(s, 0, sizeof *s);
        s->sc = *out;
        s->periodo = 8333333;
        if (d->timing) {
            VkRefreshCycleDurationGOOGLE rc = {0};
            if (d->GetRefresh(dev, *out, &rc) == VK_SUCCESS && rc.refreshDuration > 2000000 && rc.refreshDuration < 50000000)
                s->periodo = rc.refreshDuration;
        }
        LOGI("swapchain %ux%u immagini=%u modo=%d periodo=%.2fms", ci->imageExtent.width, ci->imageExtent.height,
             ci->minImageCount, n.presentMode, s->periodo / 1e6);
        pthread_mutex_unlock(&d->mx);
    }
    return r;
}

static VKAPI_ATTR void VKAPI_CALL fr_DestroySwapchainKHR(VkDevice dev, VkSwapchainKHR sc, const VkAllocationCallbacks *al) {
    pthread_mutex_lock(&g_mx); Dev *d = trova_dev(dev); pthread_mutex_unlock(&g_mx);
    if (!d) return;
    pthread_mutex_lock(&d->mx);
    for (int i = 0; i < 4; i++) if (sc && d->sw[i].sc == sc) memset(&d->sw[i], 0, sizeof d->sw[i]);
    pthread_mutex_unlock(&d->mx);
    if (d->DestroySwapchain) d->DestroySwapchain(dev, sc, al);
}

static Swap *trova_sw(Dev *d, VkSwapchainKHR sc) {
    for (int i = 0; i < 4; i++) if (d->sw[i].sc == sc) return &d->sw[i];
    return NULL;
}

/* l'app legge i tempi: glieli diamo e ne teniamo una copia per il pacing */
static VKAPI_ATTR VkResult VKAPI_CALL fr_GetPastPresentationTimingGOOGLE(VkDevice dev, VkSwapchainKHR sc, uint32_t *n,
        VkPastPresentationTimingGOOGLE *t) {
    pthread_mutex_lock(&g_mx); Dev *d = trova_dev(dev); pthread_mutex_unlock(&g_mx);
    if (!d || !d->GetPast) return VK_ERROR_DEVICE_LOST;
    VkResult r = d->GetPast(dev, sc, n, t);
    if (t && (r == VK_SUCCESS || r == VK_INCOMPLETE)) {
        pthread_mutex_lock(&d->mx);
        Swap *s = trova_sw(d, sc);
        if (s) for (uint32_t i = 0; i < *n && s->ncond < 32; i++) s->cond[s->ncond++] = t[i];
        pthread_mutex_unlock(&d->mx);
    }
    return r;
}

/* misura quanto il gioco resta bloccato in acquire (coda piena) */
static void nota_acquire(Dev *d, VkSwapchainKHR sc, uint64_t dt) {
    pthread_mutex_lock(&d->mx);
    Swap *s = trova_sw(d, sc);
    if (s) s->attesa_acq += (int64_t)dt;
    pthread_mutex_unlock(&d->mx);
}
static VKAPI_ATTR VkResult VKAPI_CALL fr_AcquireNextImageKHR(VkDevice dev, VkSwapchainKHR sc, uint64_t to,
        VkSemaphore sem, VkFence f, uint32_t *idx) {
    pthread_mutex_lock(&g_mx); Dev *d = trova_dev(dev); pthread_mutex_unlock(&g_mx);
    if (!d || !d->Acquire) return VK_ERROR_DEVICE_LOST;
    uint64_t a = ora_ns();
    VkResult r = d->Acquire(dev, sc, to, sem, f, idx);
    nota_acquire(d, sc, ora_ns() - a);
    return r;
}
static VKAPI_ATTR VkResult VKAPI_CALL fr_AcquireNextImage2KHR(VkDevice dev, const VkAcquireNextImageInfoKHR *ai, uint32_t *idx) {
    pthread_mutex_lock(&g_mx); Dev *d = trova_dev(dev); pthread_mutex_unlock(&g_mx);
    if (!d || !d->Acquire2) return VK_ERROR_DEVICE_LOST;
    uint64_t a = ora_ns();
    VkResult r = d->Acquire2(dev, ai, idx);
    nota_acquire(d, ai->swapchain, ora_ns() - a);
    return r;
}

/* tempo che il gioco impiega fra il nostro ritorno e il present successivo */
static void nota_lavoro(Swap *s, uint64_t t0) {
    if (!s->ritorno || t0 <= s->ritorno) return;
    int64_t w = (int64_t)(t0 - s->ritorno) - s->attesa_acq;   /* l'attesa in acquire non è lavoro */
    /* bloccato in acquire = coda piena: quell'attesa va spostata prima dell'input */
    s->attesa_acq = 0;
    if (w < 0) w = 0;
    if (w > 100000000) return;
    /* media mobile (non il massimo): un singolo picco non deve spegnere il pacing */
    if (!s->lavoro) s->lavoro = w; else s->lavoro += (w - s->lavoro) / 16;
}

/* Dai tempi passati ricava N = tempo minimo necessario dall'inizio del frame (quando
 * restituiamo il controllo al gioco) alla comparsa sullo schermo, senza attese:
 *   N = (comparsa - inizio) - presentMargin - attesa in acquire
 * (presentMargin = quanto la GPU aveva finito prima del latch del compositore).
 * Poi il frame successivo parte esattamente N + margine prima di un vsync. */
static void aggiorna_pacing(Dev *d, Swap *s) {
    VkPastPresentationTimingGOOGLE t[48];
    uint32_t n = 0;
    for (uint32_t i = 0; i < s->ncond && n < 32; i++) t[n++] = s->cond[i];   /* quelli che ha letto l'app */
    s->ncond = 0;
    uint32_t q = 16;
    VkResult r = d->GetPast(d->dev, s->sc, &q, t + n);
    if (r == VK_SUCCESS || r == VK_INCOMPLETE) n += q;
    if (!n) return;
    const int64_t P = (int64_t)s->periodo;
    for (uint32_t i = 0; i < n; i++) {
        if (!t[i].actualPresentTime || !t[i].presentID) continue;
        uint32_t slot = t[i].presentID % RING;
        uint64_t ts = s->t_inizio[slot], tc = s->t_call[slot];
        int salto = s->ultimo_actual && (int64_t)(t[i].actualPresentTime - s->ultimo_actual) > P + P / 2;
        if (t[i].actualPresentTime > s->ultimo_actual) s->ultimo_actual = t[i].actualPresentTime;
        int64_t m = (int64_t)t[i].presentMargin;
        int coda = m >= P || (t[i].earliestPresentTime && t[i].actualPresentTime >= t[i].earliestPresentTime + (uint64_t)(P / 2));
        if (ts && t[i].actualPresentTime > ts) {
            int64_t N = (int64_t)(t[i].actualPresentTime - ts) - m - s->t_acq[slot];
            if (N > 0 && N < 4 * P) {
                s->N -= s->N >> 9;                       /* massimo che decade piano (~4 s) */
                if (N > s->N) s->N = N;
            }
        }
        if (salto && s->pausa > 0 && !s->calma) { s->N += 1500000; s->calma = 4; }   /* troppo tardi: più scorta */
        /* il gioco non tiene il refresh: niente JIT finché non torna stabile */
        /* contano solo i vsync persi mentre la pausa e' attiva: quelli che il gioco perde da solo non sono colpa nostra */
        s->w_n++; s->w_salti += (salto && s->pausa > 0);
        if (s->w_n >= 120) {
            if (s->w_salti * 100 > s->w_n * 6) s->spento = 240;   /* piu' del 6% di vsync persi con la pausa attiva */
            s->w_n = 0; s->w_salti = 0;
        }
        if (s->spento) s->spento--;
        if (salto) { if (s->dopo_svuota) s->st_sv++; else if (s->pausa > 0) s->st_jit++; }
        /* M495: tempo di CPU del gioco per questo frame (dal nostro ritorno al suo present, senza attese in acquire) */
        if (ts && tc > ts) {
            double cpu = ((int64_t)(tc - ts) - s->t_acq[slot]) / 1e6;
            if (cpu > 0) { s->st_cpusum += cpu; if (cpu > s->st_cpumax) s->st_cpumax = cpu; }
            if (salto) { if (cpu * 1e6 > P * 0.8) s->st_cpu++; else s->st_gpu++; }
            /* M497: scorta adattiva. Un vsync perso per GPU/compositore con la pausa attiva alza la scorta di 1 ms
             * (max 4 ms); 2 s senza perdite di quel tipo la riabbassano di 0,25 ms. I picchi del gioco non la toccano:
             * contro quelli la scorta non serve e costerebbe solo latenza. */
            if (salto && s->pausa > 0 && cpu * 1e6 <= P * 0.8) {
                s->scorta += 1000000; if (s->scorta > 4000000) s->scorta = 4000000; s->ok_fr = 0;
            } else if (++s->ok_fr >= 240) { s->ok_fr = 0; if (s->scorta > 0) { s->scorta -= 250000; if (s->scorta < 0) s->scorta = 0; } }
            s->st_scorta += s->scorta / 1e6;
        }
        if (s->dopo_svuota) s->dopo_svuota--;
        if (coda && !s->calma) { s->svuota = 1; s->calma = 30; s->dopo_svuota = 3; }   /* svuota al massimo ogni ~30 frame: meno scatti */
        if (s->calma) s->calma--;
        int64_t lat = tc && t[i].actualPresentTime > tc ? (int64_t)(t[i].actualPresentTime - tc) : 0;
        int64_t li = ts && t[i].actualPresentTime > ts ? (int64_t)(t[i].actualPresentTime - ts) : 0;
        s->st_n++; s->st_lat += lat / 1e6; s->st_pausa += s->pausa / 1e6; s->st_salti += salto;
        s->st_marg += li / 1e6; s->st_coda += coda;
    }
    uint64_t now = ora_ns();
    if (!s->st_t0) s->st_t0 = now;
    if (now - s->st_t0 > 10000000000ull && s->st_n) {
        LOGI("%s: inizio frame->schermo %.2fms, present->schermo %.2fms, necessario %.2fms, lavoro %.2fms, pausa JIT %.2fms, code %u, vsync persi %u su %u (dopo svuota %u, con JIT %u; gioco lento %u, GPU/compositore %u; CPU gioco media %.2fms max %.2fms; scorta %.2fms)%s",
             cfg.nome, s->st_marg / s->st_n, s->st_lat / s->st_n, s->N / 1e6, s->lavoro / 1e6, s->st_pausa / s->st_n,
             s->st_coda, s->st_salti, s->st_n, s->st_sv, s->st_jit, s->st_cpu, s->st_gpu, s->st_cpusum / s->st_n, s->st_cpumax, s->st_scorta / s->st_n, s->spento ? " (JIT in pausa)" : "");
        s->st_t0 = now; s->st_n = 0; s->st_lat = 0; s->st_pausa = 0; s->st_salti = 0; s->st_marg = 0; s->st_coda = 0; s->st_sv = 0; s->st_jit = 0; s->st_cpu = 0; s->st_gpu = 0; s->st_cpumax = 0; s->st_cpusum = 0; s->st_scorta = 0;
    }
}

/* quanto aspettare da "now" perché il frame successivo arrivi giusto in tempo al vsync */
static int64_t calcola_pausa(Swap *s, uint64_t now) {
    const int64_t P = (int64_t)s->periodo;
    if (cfg.misura) { s->pausa = 0; s->svuota = 0; return 0; }
    if (!s->ultimo_actual || !s->N || now < s->ultimo_actual || s->spento || s->lavoro > P * 85 / 100) { s->pausa = 0; s->svuota = 0; return 0; }
    int64_t serve = s->N + (int64_t)(cfg.margine_ms * 1e6) + (cfg.adattivo ? s->scorta : 0);
    int64_t pronto = (int64_t)(now - s->ultimo_actual) + serve;   /* se partissimo adesso */
    int64_t k = (pronto + P - 1) / P;
    int64_t p = k * P - pronto;                                    /* in [0, P) */
    if (s->svuota) { p += P; s->svuota = 0; }
    s->pausa = p;
    return p;
}

static VKAPI_ATTR VkResult VKAPI_CALL fr_QueuePresentKHR(VkQueue q, const VkPresentInfoKHR *pi) {
    pthread_mutex_lock(&g_mx); Dev *d = trova_dev(q); pthread_mutex_unlock(&g_mx);
    if (!d || !d->QueuePresent) return VK_ERROR_DEVICE_LOST;
    if (!d->attivo || !cfg.pacing) return d->QueuePresent(q, pi);

    /* 1) fence dopo il lavoro di questo frame */
    int mia = -1;
    if (d->CreateFence && d->QueueSubmit) {
        pthread_mutex_lock(&d->mx);
        int i = d->fi;
        if (!d->fence[i]) {
            VkFenceCreateInfo fc = { VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, NULL, 0 };
            if (d->CreateFence(d->dev, &fc, NULL, &d->fence[i]) != VK_SUCCESS) d->fence[i] = VK_NULL_HANDLE;
        } else if (d->fence_usata[i]) {
            d->WaitForFences(d->dev, 1, &d->fence[i], VK_TRUE, 100000000ull);
            d->ResetFences(d->dev, 1, &d->fence[i]);
            d->fence_usata[i] = 0;
        }
        if (d->fence[i] && d->QueueSubmit(q, 0, NULL, d->fence[i]) == VK_SUCCESS) { d->fence_usata[i] = 1; mia = i; }
        d->fi = i ^ 1;
        pthread_mutex_unlock(&d->mx);
    }

    /* 2) aggancia VkPresentTimesInfoGOOGLE per misurare la latenza */
    VkPresentInfoKHR np = *pi;
    VkPresentTimeGOOGLE tempi[8];
    VkPresentTimesInfoGOOGLE pti = { VK_STRUCTURE_TYPE_PRESENT_TIMES_INFO_GOOGLE, pi->pNext, 0, tempi };
    int misura = d->timing && pi->swapchainCount <= 8;
    const VkPresentTimesInfoGOOGLE *dell_app = NULL;
    if (misura) {
        for (const VkBaseInStructure *b = pi->pNext; b; b = b->pNext)
            if (b->sType == VK_STRUCTURE_TYPE_PRESENT_TIMES_INFO_GOOGLE) dell_app = (const VkPresentTimesInfoGOOGLE *)b;
    }
    uint64_t t0 = ora_ns();
    if (misura && dell_app) {
        /* l'app (es. ANGLE) usa gia' i suoi ID: registriamo i nostri tempi sotto quegli ID */
        pthread_mutex_lock(&d->mx);
        for (uint32_t k = 0; k < pi->swapchainCount && k < dell_app->swapchainCount && dell_app->pTimes; k++) {
            Swap *s = trova_sw(d, pi->pSwapchains[k]);
            uint32_t id = dell_app->pTimes[k].presentID;
            if (s && id) { s->t_call[id % RING] = t0; s->t_inizio[id % RING] = s->ritorno; s->t_acq[id % RING] = s->attesa_acq; }
        }
        pthread_mutex_unlock(&d->mx);
    } else if (misura) {
        pthread_mutex_lock(&d->mx);
        for (uint32_t k = 0; k < pi->swapchainCount; k++) {
            Swap *s = trova_sw(d, pi->pSwapchains[k]);
            uint32_t id = s ? ++s->id : 0;
            if (s) { s->t_call[id % RING] = t0; s->t_inizio[id % RING] = s->ritorno; s->t_acq[id % RING] = s->attesa_acq; }
            tempi[k].presentID = id;
            tempi[k].desiredPresentTime = 0;
        }
        pthread_mutex_unlock(&d->mx);
        pti.swapchainCount = pi->swapchainCount;
        np.pNext = &pti;
    }

    VkResult r = d->QueuePresent(q, &np);

    /* 3) max 1 frame avanti alla GPU: aspetta il frame precedente */
    if (mia >= 0) {
        pthread_mutex_lock(&d->mx);
        int p = mia ^ 1;
        VkFence f = d->fence_usata[p] ? d->fence[p] : VK_NULL_HANDLE;
        pthread_mutex_unlock(&d->mx);
        if (f) d->WaitForFences(d->dev, 1, &f, VK_TRUE, 50000000ull);
    }

    /* 4) pausa just-in-time: il frame successivo parte il più tardi possibile */
    if (misura && (r == VK_SUCCESS || r == VK_SUBOPTIMAL_KHR)) {
        int64_t pausa = 0;
        uint64_t now = ora_ns();
        pthread_mutex_lock(&d->mx);
        for (uint32_t k = 0; k < pi->swapchainCount; k++) {
            Swap *s = trova_sw(d, pi->pSwapchains[k]);
            if (!s) continue;
            nota_lavoro(s, t0);
            aggiorna_pacing(d, s);
            int64_t p = calcola_pausa(s, now);
            if (p > pausa) pausa = p;
        }
        pthread_mutex_unlock(&d->mx);
        if (pausa > 200000) {
            struct timespec ts = { 0, (long)pausa };
            while (nanosleep(&ts, &ts) == -1 && errno == EINTR) {}
        }
        uint64_t fine = ora_ns();
        pthread_mutex_lock(&d->mx);
        for (uint32_t k = 0; k < pi->swapchainCount; k++) {
            Swap *s = trova_sw(d, pi->pSwapchains[k]);
            if (s) s->ritorno = fine;
        }
        pthread_mutex_unlock(&d->mx);
    }
    return r;
}

/* ---------------- texture: LOD e anisotropia ---------------- */
static VKAPI_ATTR VkResult VKAPI_CALL fr_CreateSampler(VkDevice dev, const VkSamplerCreateInfo *ci,
        const VkAllocationCallbacks *al, VkSampler *out) {
    pthread_mutex_lock(&g_mx); Dev *d = trova_dev(dev); pthread_mutex_unlock(&g_mx);
    if (!d || !d->CreateSampler) return VK_ERROR_INITIALIZATION_FAILED;
    if (!d->attivo || ci->pNext || ci->unnormalizedCoordinates || ci->mipmapMode != VK_SAMPLER_MIPMAP_MODE_LINEAR ||
        ci->minFilter != VK_FILTER_LINEAR || ci->compareEnable)
        return d->CreateSampler(dev, ci, al, out);
    VkSamplerCreateInfo n = *ci;
    if (cfg.lod != 0.0f && ci->maxLod > 0.0f) {
        float b = n.mipLodBias + cfg.lod;
        if (b > d->max_bias) b = d->max_bias;
        if (b < -d->max_bias) b = -d->max_bias;
        n.mipLodBias = b;
    }
    if (cfg.aniso > 0 && d->aniso_ok && ci->maxLod > 0.0f) {
        float a = (float)cfg.aniso;
        if (a > d->max_aniso) a = d->max_aniso;
        if (a >= 1.0f && (!ci->anisotropyEnable || ci->maxAnisotropy < a)) { n.anisotropyEnable = VK_TRUE; n.maxAnisotropy = a; }
    }
    VkResult r = d->CreateSampler(dev, &n, al, out);
    if (r != VK_SUCCESS) r = d->CreateSampler(dev, ci, al, out);
    return r;
}

/* ---------------- enumerazione e dispatch ---------------- */
static const VkLayerProperties props = {
    LAYER_NAME, VK_MAKE_VERSION(1, 1, 0), 1, "Fold Reflex: latenza bassa e texture (Q5Q M484)"
};

EXPORT VKAPI_ATTR VkResult VKAPI_CALL vkEnumerateInstanceLayerProperties(uint32_t *n, VkLayerProperties *p) {
    if (!p) { *n = 1; return VK_SUCCESS; }
    if (*n < 1) return VK_INCOMPLETE;
    *p = props; *n = 1; return VK_SUCCESS;
}
EXPORT VKAPI_ATTR VkResult VKAPI_CALL vkEnumerateDeviceLayerProperties(VkPhysicalDevice pd, uint32_t *n, VkLayerProperties *p) {
    return vkEnumerateInstanceLayerProperties(n, p);
}
EXPORT VKAPI_ATTR VkResult VKAPI_CALL vkEnumerateInstanceExtensionProperties(const char *l, uint32_t *n, VkExtensionProperties *p) {
    if (!l || strcmp(l, LAYER_NAME)) return VK_ERROR_LAYER_NOT_PRESENT;
    *n = 0; return VK_SUCCESS;
}
EXPORT VKAPI_ATTR VkResult VKAPI_CALL vkEnumerateDeviceExtensionProperties(VkPhysicalDevice pd, const char *l, uint32_t *n,
        VkExtensionProperties *p) {
    if (l && !strcmp(l, LAYER_NAME)) { *n = 0; return VK_SUCCESS; }
    if (!pd) { *n = 0; return VK_SUCCESS; }
    pthread_mutex_lock(&g_mx); Inst *in = trova_inst(pd); pthread_mutex_unlock(&g_mx);
    if (!in || !in->EnumDevExt) { *n = 0; return VK_SUCCESS; }
    return in->EnumDevExt(pd, l, n, p);
}

EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vkGetDeviceProcAddr(VkDevice dev, const char *nome);

#define SE(n, f) if (!strcmp(nome, n)) return (PFN_vkVoidFunction)(f)
EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vkGetInstanceProcAddr(VkInstance inst, const char *nome) {
    SE("vkGetInstanceProcAddr", vkGetInstanceProcAddr);
    SE("vkCreateInstance", fr_CreateInstance);
    SE("vkEnumerateInstanceLayerProperties", vkEnumerateInstanceLayerProperties);
    SE("vkEnumerateInstanceExtensionProperties", vkEnumerateInstanceExtensionProperties);
    if (!inst) return NULL;
    SE("vkDestroyInstance", fr_DestroyInstance);
    SE("vkCreateDevice", fr_CreateDevice);
    SE("vkEnumerateDeviceLayerProperties", vkEnumerateDeviceLayerProperties);
    SE("vkGetDeviceProcAddr", vkGetDeviceProcAddr);
    pthread_mutex_lock(&g_mx); Inst *in = trova_inst(inst); pthread_mutex_unlock(&g_mx);
    return in ? in->gipa(inst, nome) : NULL;
}

EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vkGetDeviceProcAddr(VkDevice dev, const char *nome) {
    SE("vkGetDeviceProcAddr", vkGetDeviceProcAddr);
    SE("vkDestroyDevice", fr_DestroyDevice);
    pthread_mutex_lock(&g_mx); Dev *d = dev ? trova_dev(dev) : NULL; pthread_mutex_unlock(&g_mx);
    if (!d) return NULL;
    PFN_vkVoidFunction nx = d->gdpa(dev, nome);
    if (!nx) return NULL;                 /* funzione non abilitata: niente wrapper */
    if (d->attivo) {
        SE("vkCreateSwapchainKHR", fr_CreateSwapchainKHR);
        SE("vkDestroySwapchainKHR", fr_DestroySwapchainKHR);
        SE("vkQueuePresentKHR", fr_QueuePresentKHR);
        SE("vkCreateSampler", fr_CreateSampler);
        if (cfg.pacing) { SE("vkAcquireNextImageKHR", fr_AcquireNextImageKHR); SE("vkAcquireNextImage2KHR", fr_AcquireNextImage2KHR); }
        if (cfg.pacing && d->app_timing && d->GetPast) SE("vkGetPastPresentationTimingGOOGLE", fr_GetPastPresentationTimingGOOGLE);
    }
    return nx;
}
#undef SE

/* nomi con prefisso che il loader Android cerca per primi */
EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL VK_LAYER_FOLD_latencyGetInstanceProcAddr(VkInstance i, const char *n) {
    return vkGetInstanceProcAddr(i, n);
}
EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL VK_LAYER_FOLD_latencyGetDeviceProcAddr(VkDevice d, const char *n) {
    return vkGetDeviceProcAddr(d, n);
}
