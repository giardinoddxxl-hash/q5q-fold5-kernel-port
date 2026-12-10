// SPDX-License-Identifier: GPL-2.0
/*
 * Q5Q M220/M222: ALL MEMORY Zone, algoritmo Q5Q. DDR e LLCC scalano con i BWMON (voti di banda), la L3 segue la frequenza dei core
 * tramite il voto condiviso EPSS. Tutto in MHz in /sys/kernel/q5q_mem.
 */
#include <linux/module.h>
#include <linux/kobject.h>
#include <linux/sysfs.h>
#include <linux/io.h>
#include <linux/cpufreq.h>
#include <linux/cpu.h>
#include <linux/workqueue.h>
#include <linux/mutex.h>
#include <linux/math64.h>
#include <linux/string.h>
/* Q5Q M222 */

int q5q_bwmon_table(int kind, unsigned int *kbps, int max);
int q5q_bwmon_get(int kind, unsigned int *cur, unsigned int *meas);
int q5q_bwmon_set(int kind, unsigned int min, unsigned int max, unsigned int pct);
int q5q_bwmon_tune(int kind, unsigned int hold_ms, unsigned int boost_kbps, unsigned int boost_ms);
#include <linux/input.h>
void q5q_icc_drop_nodes(const char * const *names, int num);

#define MZ_MAX		40
#define L3_BASE		0x17d90000
#define L3_VOTE		0x90
#define L3_LUT		0x100

struct mz_bus {
	const char *nome;
	u64 div;
	unsigned int kbps[MZ_MAX];
	int n;
	unsigned int umin, umax; /* MHz scelti, 0 = estremo di tabella */
};

static struct mz_bus bus[2] = { { "ddr", 4000000000ULL }, { "llcc", 16000000000ULL } };
static DEFINE_MUTEX(mz_lock);
/* Q5Q M222: un solo algoritmo. strategia resta per compatibilita: 0/1 = Q5Q, 2 = come a schermo spento */
static int strategia = 1;
static int schermo = 1, sonno = 1;
static unsigned int margine = 125, attesa = 60, spinta = 1, spinta_ms = 250;
static unsigned long l3_spinta_fino;	/* sonno: a schermo spento vale il risparmio */
static bool liberi;

static void __iomem *l3_base;
static unsigned int l3_mhz[MZ_MAX], l3_umin, l3_umax, l3_cpumax[NR_CPUS];
static int l3_n, l3_idx = -1, l3_giu;
static struct delayed_work l3_work;

static unsigned int mz_mhz(struct mz_bus *b, unsigned int kbps)
{
	return (unsigned int)div64_u64(((u64)kbps << 20) + b->div / 2, b->div);
}

static int mz_idx(unsigned int (*val)(void *, int), void *ctx, int n, unsigned int mhz, int def)
{
	int i, best = def;
	unsigned int d, bd = UINT_MAX;

	if (!mhz)
		return def;
	for (i = 0; i < n; i++) {
		unsigned int v = val(ctx, i);

		d = v > mhz ? v - mhz : mhz - v;
		if (d < bd) {
			bd = d;
			best = i;
		}
	}
	return best;
}

static unsigned int bus_val(void *ctx, int i)
{
	struct mz_bus *b = ctx;

	return mz_mhz(b, b->kbps[i]);
}

static unsigned int l3_val(void *ctx, int i)
{
	return l3_mhz[i];
}

static void mz_load(int k)
{
	int n;

	if (bus[k].n > 0)
		return;
	n = q5q_bwmon_table(k, bus[k].kbps, MZ_MAX);
	if (n > 0)
		bus[k].n = n;
}

static int mz_mode(void)
{
	return (!schermo && sonno) ? 2 : strategia;
}

static void mz_apply(void)
{
	static const char * const nodi[] = { "chm_apps", "qns_llcc", "llcc_mc", "ebi" };
	int k, s = mz_mode();
	bool lib = false;

	for (k = 0; k < 2; k++) {
		struct mz_bus *b = &bus[k];
		int lo, hi;

		mz_load(k);
		if (b->n <= 0)
			continue;
		lo = mz_idx(bus_val, b, b->n, b->umin, 0);
		hi = mz_idx(bus_val, b, b->n, b->umax, b->n - 1);
		if (lo > hi)
			lo = hi;
		if (s == 2) {	/* schermo spento: niente margine, tetto al terzo livello */
			if (hi > 2)
				hi = 2;
			if (lo > hi)
				lo = hi;
			q5q_bwmon_set(k, b->kbps[lo], b->kbps[hi], 100);
			q5q_bwmon_tune(k, 0, 0, 0);
		} else {
			q5q_bwmon_set(k, b->kbps[lo], b->kbps[hi], margine);
			q5q_bwmon_tune(k, attesa, 0, 0);
		}
		lib = true;
	}
	if (lib && !liberi) {
		q5q_icc_drop_nodes(nodi, ARRAY_SIZE(nodi));
		liberi = true;
	}
	if (l3_n)
		mod_delayed_work(system_power_efficient_wq, &l3_work, 0);
}

static void l3_work_fn(struct work_struct *w)
{
	unsigned int r = 0;
	int cpu, lo, hi, span, tgt, s = mz_mode();

	if (!l3_n)
		return;
	for_each_online_cpu(cpu) {
		unsigned int cur, mx = l3_cpumax[cpu];
		u64 q;

		if (!mx) {
			mx = cpufreq_get_hw_max_freq(cpu);
			if (!mx || mx == UINT_MAX)
				continue;
			l3_cpumax[cpu] = mx;
		}
		cur = cpufreq_quick_get(cpu);
		if (!cur)
			continue;
		q = div_u64((u64)cur * 1000, mx);
		if (mx < 2300000)	/* core piccoli: al massimo chiedono il 60% della L3 */
			q = q * 6 / 10;
		if (q > r)
			r = q;
	}
	if (r > 1000)
		r = 1000;
	lo = mz_idx(l3_val, NULL, l3_n, l3_umin, 0);
	hi = mz_idx(l3_val, NULL, l3_n, l3_umax, l3_n - 1);
	if (lo > hi)
		lo = hi;
	span = hi - lo;
	if (s == 2)
		tgt = lo + span * r * 8 / 10000;
	else
		tgt = lo + DIV_ROUND_UP(span * min_t(unsigned int, 1000, r * margine / 100), 1000);
	if (s != 2 && time_before(jiffies, l3_spinta_fino) && tgt < lo + (span + 1) / 2)
		tgt = lo + (span + 1) / 2;
	if (tgt > hi)
		tgt = hi;
	if (tgt < l3_idx && tgt >= lo && l3_idx <= hi && ++l3_giu < 3)
		tgt = l3_idx;	/* scende solo dopo tre letture basse di fila */
	else
		l3_giu = 0;
	if (tgt != l3_idx) {
		writel_relaxed(tgt, l3_base + L3_VOTE);
		l3_idx = tgt;
	}
	queue_delayed_work(system_power_efficient_wq, &l3_work, msecs_to_jiffies(!schermo ? 250 : 24));
}

static void l3_init(void)
{
	unsigned int prev = 0;
	int i;

	l3_base = ioremap(L3_BASE, 0x1000);
	if (!l3_base)
		return;
	for (i = 0; i < MZ_MAX; i++) {
		u32 v = readl_relaxed(l3_base + L3_LUT + i * 4);
		unsigned int f = (v >> 30) ? (v & 0xff) * 19200 / 1000 : 300;

		if (f == prev)
			break;
		l3_mhz[l3_n++] = f;
		prev = f;
	}
	for (i = 1; i < l3_n; i++)
		if (l3_mhz[i] <= l3_mhz[i - 1])
			break;
	if (l3_n < 3 || i < l3_n || l3_mhz[0] < 250 || l3_mhz[0] > 420 || l3_mhz[l3_n - 1] < 1300 || l3_mhz[l3_n - 1] > 2300) {
		pr_warn("Q5Q-MEM: tabella L3 non valida (%d voci, %u-%u MHz): L3 lasciata com'e\n", l3_n, l3_mhz[0],
			l3_n ? l3_mhz[l3_n - 1] : 0);
		l3_n = 0;
		return;
	}
	pr_info("Q5Q-MEM: L3 %d frequenze %u-%u MHz, voto trovato all'avvio %u\n", l3_n, l3_mhz[0], l3_mhz[l3_n - 1],
		readl_relaxed(l3_base + L3_VOTE));
	INIT_DEFERRABLE_WORK(&l3_work, l3_work_fn);
	queue_delayed_work(system_power_efficient_wq, &l3_work, msecs_to_jiffies(2000));
}

/* Q5Q M222: spinta al tocco. Al primo contatto DDR, LLCC e L3 salgono a meta' tabella per 250 ms: la risposta e' gia pronta */
static void mz_spinta_fn(struct work_struct *w)
{
	int k;

	for (k = 0; k < 2; k++)
		if (bus[k].n > 2)
			q5q_bwmon_tune(k, attesa, bus[k].kbps[(bus[k].n - 1) / 2 + 1], spinta_ms);
	if (l3_n) {
		l3_spinta_fino = jiffies + msecs_to_jiffies(spinta_ms);
		mod_delayed_work(system_power_efficient_wq, &l3_work, 0);
	}
}
static DECLARE_WORK(mz_spinta_work, mz_spinta_fn);
static unsigned long mz_ultima;

static void mz_ev(struct input_handle *h, unsigned int type, unsigned int code, int value)
{
	if (!spinta || !schermo || mz_mode() == 2)
		return;
	if (!((type == EV_ABS && (code == ABS_MT_TRACKING_ID || code == ABS_MT_POSITION_X)) || (type == EV_KEY && value)))
		return;
	if (time_before(jiffies, mz_ultima + msecs_to_jiffies(120)))
		return;
	mz_ultima = jiffies;
	queue_work(system_highpri_wq, &mz_spinta_work);
}

static int mz_conn(struct input_handler *hd, struct input_dev *dev, const struct input_device_id *id)
{
	struct input_handle *h = kzalloc(sizeof(*h), GFP_KERNEL);
	int rc;

	if (!h)
		return -ENOMEM;
	h->dev = dev;
	h->handler = hd;
	h->name = "q5q_mem";
	rc = input_register_handle(h);
	if (!rc)
		rc = input_open_device(h);
	if (rc) {
		input_unregister_handle(h);
		kfree(h);
	}
	return rc;
}

static void mz_disc(struct input_handle *h)
{
	input_close_device(h);
	input_unregister_handle(h);
	kfree(h);
}

static const struct input_device_id mz_ids[] = {
	{ .flags = INPUT_DEVICE_ID_MATCH_EVBIT | INPUT_DEVICE_ID_MATCH_ABSBIT,
	  .evbit = { BIT_MASK(EV_ABS) }, .absbit = { [BIT_WORD(ABS_MT_POSITION_X)] = BIT_MASK(ABS_MT_POSITION_X) } },
	{ .flags = INPUT_DEVICE_ID_MATCH_EVBIT | INPUT_DEVICE_ID_MATCH_KEYBIT,
	  .evbit = { BIT_MASK(EV_KEY) }, .keybit = { [BIT_WORD(KEY_POWER)] = BIT_MASK(KEY_POWER) } },
	{ },
};
static struct input_handler mz_input = { .event = mz_ev, .connect = mz_conn, .disconnect = mz_disc, .name = "q5q_mem", .id_table = mz_ids };

static ssize_t mz_show(struct kobject *kobj, struct kobj_attribute *attr, char *buf)
{
	const char *nm = attr->attr.name, *suf = strchr(nm, '_');
	unsigned int cur = 0, meas = 0;
	int k, i, len = 0;

	if (!strcmp(nm, "strategia"))
		return sysfs_emit(buf, "%d\n", strategia);
	if (!strcmp(nm, "schermo"))
		return sysfs_emit(buf, "%d\n", schermo);
	if (!strcmp(nm, "sonno"))
		return sysfs_emit(buf, "%d\n", sonno);
	if (!strcmp(nm, "liberi"))
		return sysfs_emit(buf, "%d\n", liberi);
	if (!strcmp(nm, "margine"))
		return sysfs_emit(buf, "%u\n", margine);
	if (!strcmp(nm, "attesa_ms"))
		return sysfs_emit(buf, "%u\n", attesa);
	if (!strcmp(nm, "spinta"))
		return sysfs_emit(buf, "%u\n", spinta);
	if (!strcmp(nm, "algoritmo"))
		return sysfs_emit(buf, "q5q margine %u%% attesa %u ms spinta %s %u ms\n", margine, attesa, spinta ? "si" : "no", spinta_ms);
	if (!suf)
		return -EINVAL;
	suf++;
	if (!strncmp(nm, "l3_", 3)) {
		if (!l3_n)
			return sysfs_emit(buf, "0\n");
		if (!strcmp(suf, "tabella")) {
			for (i = 0; i < l3_n; i++)
				len += sysfs_emit_at(buf, len, "%u%c", l3_mhz[i], i == l3_n - 1 ? '\n' : ' ');
			return len;
		}
		if (!strcmp(suf, "min"))
			return sysfs_emit(buf, "%u\n", l3_mhz[mz_idx(l3_val, NULL, l3_n, l3_umin, 0)]);
		if (!strcmp(suf, "max"))
			return sysfs_emit(buf, "%u\n", l3_mhz[mz_idx(l3_val, NULL, l3_n, l3_umax, l3_n - 1)]);
		if (!strcmp(suf, "ora")) {
			u32 v = readl_relaxed(l3_base + L3_VOTE);

			return sysfs_emit(buf, "%u\n", v < l3_n ? l3_mhz[v] : 0);
		}
		return sysfs_emit(buf, "0\n");
	}
	k = !strncmp(nm, "ddr_", 4) ? 0 : 1;
	mutex_lock(&mz_lock);
	mz_load(k);
	mutex_unlock(&mz_lock);
	if (bus[k].n <= 0)
		return sysfs_emit(buf, "0\n");
	if (!strcmp(suf, "tabella")) {
		for (i = 0; i < bus[k].n; i++)
			len += sysfs_emit_at(buf, len, "%u%c", mz_mhz(&bus[k], bus[k].kbps[i]), i == bus[k].n - 1 ? '\n' : ' ');
		return len;
	}
	if (!strcmp(suf, "min"))
		return sysfs_emit(buf, "%u\n", bus_val(&bus[k], mz_idx(bus_val, &bus[k], bus[k].n, bus[k].umin, 0)));
	if (!strcmp(suf, "max"))
		return sysfs_emit(buf, "%u\n", bus_val(&bus[k], mz_idx(bus_val, &bus[k], bus[k].n, bus[k].umax, bus[k].n - 1)));
	q5q_bwmon_get(k, &cur, &meas);
	if (!strcmp(suf, "ora"))	/* finche restano i voti di avvio la memoria e ferma al massimo di tabella */
		return sysfs_emit(buf, "%u\n", liberi ? mz_mhz(&bus[k], cur) : bus_val(&bus[k], bus[k].n - 1));
	if (!strcmp(suf, "misura"))
		return sysfs_emit(buf, "%u\n", mz_mhz(&bus[k], meas));
	return -EINVAL;
}

static ssize_t mz_store(struct kobject *kobj, struct kobj_attribute *attr, const char *buf, size_t count)
{
	const char *nm = attr->attr.name, *suf = strchr(nm, '_');
	unsigned int v;

	if (kstrtouint(buf, 10, &v))
		return -EINVAL;
	mutex_lock(&mz_lock);
	if (!strcmp(nm, "strategia"))
		strategia = v > 2 ? 0 : v;
	else if (!strcmp(nm, "schermo"))
		schermo = !!v;
	else if (!strcmp(nm, "sonno"))
		sonno = !!v;
	else if (!strcmp(nm, "margine"))
		margine = clamp(v, 100u, 200u);
	else if (!strcmp(nm, "attesa_ms"))
		attesa = min(v, 500u);
	else if (!strcmp(nm, "spinta"))
		spinta = !!v;
	else if (suf && !strncmp(nm, "l3_", 3) && !strcmp(suf + 1, "min"))
		l3_umin = v;
	else if (suf && !strncmp(nm, "l3_", 3) && !strcmp(suf + 1, "max"))
		l3_umax = v;
	else if (suf && !strcmp(suf + 1, "min"))
		bus[!strncmp(nm, "ddr_", 4) ? 0 : 1].umin = v;
	else if (suf && !strcmp(suf + 1, "max"))
		bus[!strncmp(nm, "ddr_", 4) ? 0 : 1].umax = v;
	else {
		mutex_unlock(&mz_lock);
		return -EINVAL;
	}
	mz_apply();
	mutex_unlock(&mz_lock);
	return count;
}

#define MZ_RW(n) static struct kobj_attribute mz_##n = __ATTR(n, 0644, mz_show, mz_store)
#define MZ_RO(n) static struct kobj_attribute mz_##n = __ATTR(n, 0444, mz_show, NULL)
MZ_RW(strategia); MZ_RW(schermo); MZ_RW(sonno); MZ_RO(liberi);
MZ_RW(margine); MZ_RW(attesa_ms); MZ_RW(spinta); MZ_RO(algoritmo);
MZ_RO(ddr_tabella); MZ_RW(ddr_min); MZ_RW(ddr_max); MZ_RO(ddr_ora); MZ_RO(ddr_misura);
MZ_RO(llcc_tabella); MZ_RW(llcc_min); MZ_RW(llcc_max); MZ_RO(llcc_ora); MZ_RO(llcc_misura);
MZ_RO(l3_tabella); MZ_RW(l3_min); MZ_RW(l3_max); MZ_RO(l3_ora);

static struct attribute *mz_attrs[] = {
	&mz_strategia.attr, &mz_schermo.attr, &mz_sonno.attr, &mz_liberi.attr,
	&mz_margine.attr, &mz_attesa_ms.attr, &mz_spinta.attr, &mz_algoritmo.attr,
	&mz_ddr_tabella.attr, &mz_ddr_min.attr, &mz_ddr_max.attr, &mz_ddr_ora.attr, &mz_ddr_misura.attr,
	&mz_llcc_tabella.attr, &mz_llcc_min.attr, &mz_llcc_max.attr, &mz_llcc_ora.attr, &mz_llcc_misura.attr,
	&mz_l3_tabella.attr, &mz_l3_min.attr, &mz_l3_max.attr, &mz_l3_ora.attr,
	NULL,
};
static const struct attribute_group mz_group = { .attrs = mz_attrs };

static int __init q5q_memzone_init(void)
{
	struct kobject *ko = kobject_create_and_add("q5q_mem", kernel_kobj);

	if (!ko)
		return -ENOMEM;
	l3_init();
	if (input_register_handler(&mz_input))
		pr_warn("Q5Q-MEM: spinta al tocco non registrata\n");
	/* Q5Q M222: algoritmo attivo da subito, senza aspettare l'Hub */
	mutex_lock(&mz_lock);
	mz_apply();
	mutex_unlock(&mz_lock);
	return sysfs_create_group(ko, &mz_group);
}
late_initcall(q5q_memzone_init);
