// SPDX-License-Identifier: GPL-2.0
/* q5q: riavvio come sul kernel Samsung 5.15: sec_rr in IMEM e tipo di reset PS_HOLD del PMIC */
#include <linux/moduleparam.h>
#include <linux/delay.h>
#include <linux/init.h>
#include <linux/io.h>
#include <linux/notifier.h>
#include <linux/of.h>
#include <linux/reboot.h>
#include <linux/regmap.h>
#include <linux/spmi.h>
#include <linux/string.h>
#include <linux/suspend.h>

#define Q5Q_IMEM_RESTART_REASON	0x146aa65c
#define Q5Q_PS_HOLD_RST_CTL	0x1352	/* pmk8550 pon_hlos, PON GEN3 */
#define Q5Q_PS_HOLD_RST_CTL2	0x1353
#define Q5Q_PON_WARM_RESET	0x01
#define Q5Q_PON_SHUTDOWN	0x04
#define Q5Q_PON_HARD_RESET	0x07

static void __iomem *q5q_rr;
static struct regmap *q5q_pon;

static void q5q_ps_hold(u8 type)
{
	if (!q5q_pon)
		return;
	regmap_update_bits(q5q_pon, Q5Q_PS_HOLD_RST_CTL2, BIT(7), 0);
	usleep_range(500, 1000);
	regmap_update_bits(q5q_pon, Q5Q_PS_HOLD_RST_CTL, 0xf, type);
	regmap_update_bits(q5q_pon, Q5Q_PS_HOLD_RST_CTL2, BIT(7), BIT(7));
}

static bool q5q_prearm;
module_param_named(prearm, q5q_prearm, bool, 0644);

static bool q5q_fast = true;
module_param_named(fast, q5q_fast, bool, 0644);

static int q5q_reboot_notify(struct notifier_block *nb, unsigned long action, void *data)
{
	const char *cmd = data;
	u32 v = 0x77665501;	/* RESTART_REASON_REBOOT */

	if (action != SYS_RESTART)
		v = 0;		/* RESTART_REASON_NORMAL */
	else if (cmd && !strcmp(cmd, "recovery"))
		v = 0x77665502;
	else if (cmd && !strcmp(cmd, "bootloader"))
		v = 0x77665500;
	if (q5q_rr)
		writel(v, q5q_rr);
	if (q5q_pon && (v == 0x77665502 || v == 0x77665500))	/* M106: PMIC solo per recovery/bootloader */
		regmap_update_bits(q5q_pon, 0x7148, 0xfe, v == 0x77665502 ? 0x01 << 1 : 0x02 << 1);
	if (action != SYS_RESTART)	/* M106: PS_HOLD solo per lo spegnimento */
		q5q_ps_hold(Q5Q_PON_SHUTDOWN);
	pr_emerg("Q5Q-REBOOT: azione %lu sec_rr 0x%08x per '%s'\n", action, v, cmd ? cmd : "");
	if (q5q_fast) {
		/* init ha gia' sincronizzato e smontato tutto: niente sync, puo' bloccarsi (M105) */
		if (action == SYS_RESTART)
			emergency_restart();	/* M106: stesso percorso di sysrq b, verificato */
		else if (action == SYS_POWER_OFF || action == SYS_HALT)
			machine_power_off();
	}
	return NOTIFY_DONE;
}

static struct notifier_block q5q_reboot_nb = {
	.notifier_call = q5q_reboot_notify,
	.priority = INT_MAX,	/* M105: prima di qualsiasi notifier che possa bloccarsi */
};

/* q5q M43: battito del kernel e stato dei processi durante la "paralisi" */
#include <linux/freezer.h>
#include <linux/kernel_stat.h>
#include <linux/sched/debug.h>
#include <linux/sched/signal.h>
#include <linux/sched/stat.h>
#include <linux/suspend.h>
#include <linux/workqueue.h>

static void q5q_watch_fn(struct work_struct *work);
static DECLARE_DELAYED_WORK(q5q_watch_work, q5q_watch_fn);
static unsigned int q5q_watch_n;
static unsigned long long q5q_last_sw;

static void q5q_watch_fn(struct work_struct *work)
{
	static const char * const names[] = { "system_server", "surfaceflinger", "logd", "init", "sh",
					      "composer", "servicemanager", "netd", "RenderThread" };
	unsigned long long sw = nr_context_switches();
	struct task_struct *p;
	int i;

	q5q_watch_n++;
	pr_info("Q5Q-WATCH: %u cpu=%u run=%u iowait=%u cambi=%llu congelamento=%d/%d\n",
		q5q_watch_n, num_online_cpus(), nr_running(), nr_iowait(), sw - q5q_last_sw,
		pm_freezing, pm_nosig_freezing);
	q5q_last_sw = sw;
	if (q5q_watch_n == 9 || q5q_watch_n == 15) {
		show_state_filter(TASK_UNINTERRUPTIBLE);
		rcu_read_lock();
		for_each_process(p) {
			for (i = 0; i < ARRAY_SIZE(names); i++)
				if (!strncmp(p->comm, names[i], strlen(names[i]))) {
					sched_show_task(p);
					break;
				}
		}
		rcu_read_unlock();
	}
	if (q5q_watch_n < 40)
		schedule_delayed_work(&q5q_watch_work, 5 * HZ);
}

static int __init q5q_reboot_init(void)
{
	struct device_node *np;
	struct spmi_device *sdev;
	unsigned int a = 0, b = 0;

	q5q_rr = ioremap(Q5Q_IMEM_RESTART_REASON, 4);
	np = of_find_node_by_path("/soc/spmi@c400000/pmic@0");
	sdev = np ? spmi_find_device_by_of_node(np) : NULL;
	of_node_put(np);
	if (sdev)
		q5q_pon = dev_get_regmap(&sdev->dev, NULL);
	if (q5q_pon) {
		regmap_read(q5q_pon, Q5Q_PS_HOLD_RST_CTL, &a);
		regmap_read(q5q_pon, Q5Q_PS_HOLD_RST_CTL2, &b);
		/* anche un panic deve riavviare: reset completo predefinito */
		q5q_ps_hold(Q5Q_PON_HARD_RESET);
		regmap_read(q5q_pon, Q5Q_PS_HOLD_RST_CTL, &a);
		regmap_read(q5q_pon, Q5Q_PS_HOLD_RST_CTL2, &b);
		pr_info("Q5Q-REBOOT: dopo la scrittura PS_HOLD ctl 0x%02x ctl2 0x%02x\n", a, b);
	}
	pr_info("Q5Q-REBOOT: sec_rr all'avvio 0x%08x, PS_HOLD ctl 0x%02x ctl2 0x%02x (pmic %s)\n",
		q5q_rr ? readl(q5q_rr) : 0, a, b, q5q_pon ? "ok" : "assente");
	schedule_delayed_work(&q5q_watch_work, 5 * HZ);
	if (!q5q_prearm && q5q_pon) {	/* Q5Q-REBOOT-M104: niente motivo rimasto da un riavvio precedente */
		unsigned int r = 0;

		regmap_read(q5q_pon, 0x7148, &r);
		regmap_update_bits(q5q_pon, 0x7148, 0xfe, 0);
		if (q5q_rr)
			writel(0x77665501, q5q_rr);
		pr_info("Q5Q-REBOOT-M104: motivo PMIC trovato 0x%02x, azzerato\n", r);
	}
	if (q5q_prearm) {
		unsigned int r = 0;

		if (q5q_rr)
			writel(0x77665502, q5q_rr);
		if (q5q_pon) {
			regmap_update_bits(q5q_pon, 0x7148, 0xfe, 0x01 << 1);
			regmap_read(q5q_pon, 0x7148, &r);
		}
		pr_info("Q5Q-REBOOT: recovery armata in anticipo (sec_rr 0x%08x, pon 0x%02x)\n", q5q_rr ? readl(q5q_rr) : 0, r);
	}
	return register_reboot_notifier(&q5q_reboot_nb);
}
late_initcall(q5q_reboot_init);

/* ---- M102: commutatore dati USB (max77705 MUIC) ---- */
#include <linux/i2c.h>
static int q5q_muic = 1;
module_param_named(muic, q5q_muic, int, 0644);
static struct delayed_work q5q_muic_work;
static int q5q_muic_tries;

static int __q5q_muic_op(struct i2c_adapter *a, u8 op, const u8 *d, int n, u8 *resp, int rn)
{
	u8 w[8] = { 0x21, op }, e[2] = { 0x41, 0x00 }, r = 0x51;
	struct i2c_msg m = { .addr = 0x25, .len = 2 + n, .buf = w };
	struct i2c_msg me = { .addr = 0x25, .len = 2, .buf = e };
	struct i2c_msg mr[2] = {
		{ .addr = 0x25, .len = 1, .buf = &r },
		{ .addr = 0x25, .flags = I2C_M_RD, .len = rn, .buf = resp },
	};
	int ret;

	if (n > 4)
		return -EINVAL;
	if (n)
		memcpy(w + 2, d, n);
	ret = i2c_transfer(a, &m, 1);
	if (ret != 1)
		return ret < 0 ? ret : -EIO;
	ret = i2c_transfer(a, &me, 1);
	if (ret != 1)
		return ret < 0 ? ret : -EIO;
	msleep(150);
	if (rn) {
		ret = i2c_transfer(a, mr, 2);
		if (ret != 2)
			return ret < 0 ? ret : -EIO;
	}
	return 0;
}

/* M128: un solo comando alla volta sul controller USB-C (MUIC e PD) */
static DEFINE_MUTEX(q5q_ccic_lock);
static int q5q_muic_op(struct i2c_adapter *a, u8 op, const u8 *d, int n, u8 *resp, int rn)
{
	int ret;

	mutex_lock(&q5q_ccic_lock);
	ret = __q5q_muic_op(a, op, d, n, resp, rn);
	mutex_unlock(&q5q_ccic_lock);
	return ret;
}

static void q5q_muic_fn(struct work_struct *work)
{
	struct device_node *np = of_find_node_by_path("/soc/geniqup@9c0000/i2c@9a0000");
	struct i2c_adapter *a = np ? of_find_i2c_adapter_by_node(np) : NULL;
	u8 r[4] = { 0 }, v = 0x09;
	int rc;

	of_node_put(np);
	if (!a) {
		if (++q5q_muic_tries < 30)
			schedule_delayed_work(&q5q_muic_work, HZ);
		else
			pr_err("Q5Q-MUIC: bus i2c@9a0000 non trovato\n");
		return;
	}
	rc = q5q_muic_op(a, 0x05, NULL, 0, r, 3);
	if (q5q_muic_tries < 1000)
		pr_info("Q5Q-MUIC: CONTROL1 prima: rc=%d risposta %02x %02x %02x\n", rc, r[0], r[1], r[2]);
	if (q5q_muic_tries >= 1000) {	/* M110: controllo periodico, si riscrive solo se serve */
		if (!rc && r[1] != 0x09 && q5q_muic == 1) {
			rc = q5q_muic_op(a, 0x06, &v, 1, r, 3);
			pr_info("Q5Q-MUIC: commutatore spostato, rimesso su USB rc=%d\n", rc);
		}
		put_device(&a->dev);
		queue_delayed_work(system_freezable_wq, &q5q_muic_work, 10 * HZ);
		return;
	}
	if (q5q_muic == 1) {
		rc = q5q_muic_op(a, 0x06, &v, 1, r, 3);
		pr_info("Q5Q-MUIC: scrittura COM_USB 0x09: rc=%d risposta %02x %02x %02x\n", rc, r[0], r[1], r[2]);
		rc = q5q_muic_op(a, 0x05, NULL, 0, r, 3);
		pr_info("Q5Q-MUIC: CONTROL1 dopo: rc=%d risposta %02x %02x %02x\n", rc, r[0], r[1], r[2]);
	}
	put_device(&a->dev);
	q5q_muic_tries = 1000;	/* M110 */
	queue_delayed_work(system_freezable_wq, &q5q_muic_work, 10 * HZ);
}

static int __init q5q_muic_init(void)
{
	if (!q5q_muic)
		return 0;
	INIT_DELAYED_WORK(&q5q_muic_work, q5q_muic_fn);
	schedule_delayed_work(&q5q_muic_work, 6 * HZ);
	return 0;
}
late_initcall(q5q_muic_init);

/* ---- M105: guardia di spegnimento ---- */
static char q5q_guard_cmd[64];
static struct delayed_work q5q_guard_work;
static bool q5q_guard_ready;

static void q5q_guard_fn(struct work_struct *work)
{
	bool off = !strncmp(q5q_guard_cmd, "shutdown", 8);
	char *arg = strchr(q5q_guard_cmd, ',');

	arg = arg ? arg + 1 : "";
	pr_emerg("Q5Q-GUARD: spegnimento ordinato bloccato da 12 s, forzo %s ('%s')\n",
		 off ? "lo spegnimento" : "il riavvio", q5q_guard_cmd);
	q5q_fast = true;
	q5q_reboot_notify(NULL, off ? SYS_POWER_OFF : SYS_RESTART, off ? NULL : arg);
	if (off)
		machine_power_off();
	else
		emergency_restart();	/* M106 */
}

static int q5q_guard_set(const char *val, const struct kernel_param *kp)
{
	if (!q5q_guard_ready)
		return -EAGAIN;
	strscpy(q5q_guard_cmd, val, sizeof(q5q_guard_cmd));
	strim(q5q_guard_cmd);
	if (!q5q_guard_cmd[0] || delayed_work_pending(&q5q_guard_work))
		return 0;
	pr_info("Q5Q-GUARD: richiesta '%s', forzo tra 12 s se il telefono e' ancora acceso\n", q5q_guard_cmd);
	queue_delayed_work(system_highpri_wq, &q5q_guard_work, 12 * HZ);
	return 0;
}

static const struct kernel_param_ops q5q_guard_ops = {
	.set = q5q_guard_set,
	.get = param_get_string,
};
static struct kparam_string q5q_guard_str = { .maxlen = sizeof(q5q_guard_cmd), .string = q5q_guard_cmd };
module_param_cb(guard, &q5q_guard_ops, &q5q_guard_str, 0600);

static int __init q5q_guard_init(void)
{
	INIT_DELAYED_WORK(&q5q_guard_work, q5q_guard_fn);
	q5q_guard_ready = true;
	return 0;
}
late_initcall(q5q_guard_init);

/* ---- M110: porta USB-C software per Android ---- */
#include <linux/usb/typec.h>
#include <linux/platform_device.h>
static struct typec_port *q5q_tc_port;
static struct typec_partner *q5q_tc_partner;

static int q5q_usbconn_set(const char *val, const struct kernel_param *kp)
{
	bool on;
	int ret = kstrtobool(val, &on);

	if (ret)
		return ret;
	if (!q5q_tc_port)
		return -EAGAIN;
	if (on && !q5q_tc_partner) {
		struct typec_partner_desc d = { .accessory = TYPEC_ACCESSORY_NONE };

		q5q_tc_partner = typec_register_partner(q5q_tc_port, &d);
		if (IS_ERR(q5q_tc_partner))
			q5q_tc_partner = NULL;
		pr_info("Q5Q-TYPEC: computer collegato\n");
	} else if (!on && q5q_tc_partner) {
		typec_unregister_partner(q5q_tc_partner);
		q5q_tc_partner = NULL;
		pr_info("Q5Q-TYPEC: computer scollegato\n");
	}
	return 0;
}

static int q5q_usbconn_get(char *buf, const struct kernel_param *kp)
{
	return sysfs_emit(buf, "%d\n", q5q_tc_partner ? 1 : 0);
}

static const struct kernel_param_ops q5q_usbconn_ops = {
	.set = q5q_usbconn_set,
	.get = q5q_usbconn_get,
};
module_param_cb(usbconn, &q5q_usbconn_ops, NULL, 0600);

static int __init q5q_typec_init(void)
{
	struct typec_capability cap = {
		.type = TYPEC_PORT_SNK,
		.data = TYPEC_PORT_UFP,
		.revision = 0x0120,
		.prefer_role = TYPEC_NO_PREFERRED_ROLE,
	};
	struct platform_device *pd = platform_device_register_simple("q5q-typec", -1, NULL, 0);

	if (IS_ERR(pd))
		return 0;
	q5q_tc_port = typec_register_port(&pd->dev, &cap);
	if (IS_ERR(q5q_tc_port)) {
		pr_err("Q5Q-TYPEC: porta non registrata (%ld)\n", PTR_ERR(q5q_tc_port));
		q5q_tc_port = NULL;
		return 0;
	}
	typec_set_data_role(q5q_tc_port, TYPEC_DEVICE);
	typec_set_pwr_role(q5q_tc_port, TYPEC_SINK);
	pr_info("Q5Q-TYPEC: porta USB-C registrata (dispositivo, alimentata)\n");
	return 0;
}
late_initcall(q5q_typec_init);

/* ---- M128: ricarica PD a 9 V ---- */
#include <linux/power_supply.h>
static int q5q_pd = 1;
module_param_named(pd, q5q_pd, int, 0644);
static char q5q_pd_state[128] = "avvio";
module_param_string(pd_state, q5q_pd_state, sizeof(q5q_pd_state), 0444);
static struct delayed_work q5q_pd_work;
static int q5q_pd_last = -1, q5q_pd_tries, q5q_pd_bus_tries;
static unsigned long q5q_pd_wait;	/* M219c: prima di questo istante non si richiede un altro PDO */
static int q5q_pd_online(void)
{
	struct power_supply *p = power_supply_get_by_name("max77705-charger");
	union power_supply_propval v = { 0 };
	int on = 0;

	if (!p)
		return 0;
	if (!power_supply_get_property(p, POWER_SUPPLY_PROP_ONLINE, &v))
		on = v.intval;
	power_supply_put(p);
	return on;
}

static void q5q_pd_set_icl(int ua)
{
	struct power_supply *p = power_supply_get_by_name("max77705-charger");
	union power_supply_propval v = { .intval = ua };

	if (!p)
		return;
	power_supply_set_property(p, POWER_SUPPLY_PROP_INPUT_CURRENT_LIMIT, &v);
	power_supply_put(p);
}

static void q5q_pd_fn(struct work_struct *work)
{
	struct device_node *np = of_find_node_by_path("/soc/geniqup@9c0000/i2c@9a0000");
	struct i2c_adapter *a = np ? of_find_i2c_adapter_by_node(np) : NULL;
	u8 r[32] = { 0 }, r2[4] = { 0 };
	int rc, i, n, sel, best = 0, bmv = 0, bma = 0, smv = 0;

	of_node_put(np);
	if (!a) {
		if (++q5q_pd_bus_tries < 60)
			queue_delayed_work(system_freezable_wq, &q5q_pd_work, 2 * HZ);
		return;
	}
	rc = q5q_muic_op(a, 0x30, NULL, 0, r, 30);
	if (rc || r[0] != 0x30) {
		snprintf(q5q_pd_state, sizeof(q5q_pd_state), "lettura offerte fallita rc=%d op=%02x", rc, r[0]);
		goto out;
	}
	n = r[1] & 7;
	sel = (r[1] >> 3) & 7;
	if (!n) {
		snprintf(q5q_pd_state, sizeof(q5q_pd_state), "nessun caricatore PD");
		q5q_pd_tries = 0;
		if (q5q_pd_last != 0) {
			q5q_pd_set_icl(3000000);
			pr_info("Q5Q-PD: nessun PD, ingresso 3000 mA a 5 V\n");
			q5q_pd_last = 0;
		}
		goto out;
	}
	for (i = 0; i < n && i < 7; i++) {
		u32 pdo = r[2 + 4 * i] | (r[3 + 4 * i] << 8) | (r[4 + 4 * i] << 16) | ((u32)r[5 + 4 * i] << 24);
		int mv = ((pdo >> 10) & 0x3ff) * 50, ma = (pdo & 0x3ff) * 10;

		if ((pdo >> 30) != 0)
			continue;	/* solo PDO fissi */
		if (i + 1 == sel)
			smv = mv;
		if (mv <= 9000 && mv >= bmv) {
			best = i + 1; bmv = mv; bma = ma;
		}
	}
	snprintf(q5q_pd_state, sizeof(q5q_pd_state), "PD: %d offerte, attiva %d (%d mV), scelta %d (%d mV %d mA)",
		 n, sel, smv, best, bmv, bma);
	if (!best)
		goto out;
	if (sel != best && q5q_pd && time_after_eq(jiffies, q5q_pd_wait)) {
		int icl = min(bma * 1000, 3000000);

		q5q_pd_set_icl(icl);
		rc = q5q_muic_op(a, 0x32, (u8 *)&best, 1, r2, 2);
		pr_info("Q5Q-PD: chiesto PDO %d (%d mV %d mA), ingresso %d mA: rc=%d risposta %02x %02x\n",
			best, bmv, bma, icl / 1000, rc, r2[0], r2[1]);
		if (++q5q_pd_tries >= 5) {
			int on = q5q_pd_online();

			q5q_pd_tries = 0;
			q5q_pd_last = -1;
			q5q_pd_wait = jiffies + (on ? 20 : 120) * HZ;
			pr_info("Q5Q-PD: 5 richieste senza esito (caricatore %s), riprovo tra %d s\n", on ? "presente" : "assente", on ? 20 : 120);
		}
	} else if (sel == best && q5q_pd_last != sel) {
		int icl = min(bma * 1000, 3000000);

		q5q_pd_set_icl(icl);
		pr_info("Q5Q-PD: attivo PDO %d a %d mV, ingresso %d mA\n", sel, bmv, icl / 1000);
		q5q_pd_last = sel;
		q5q_pd_tries = 0;
	}
out:
	put_device(&a->dev);
	queue_delayed_work(system_freezable_wq, &q5q_pd_work, 5 * HZ);
}

static int __init q5q_pd_init(void)
{
	q5q_pd_wait = jiffies;
	INIT_DELAYED_WORK(&q5q_pd_work, q5q_pd_fn);
	queue_delayed_work(system_freezable_wq, &q5q_pd_work, 15 * HZ);
	return 0;
}
late_initcall(q5q_pd_init);
