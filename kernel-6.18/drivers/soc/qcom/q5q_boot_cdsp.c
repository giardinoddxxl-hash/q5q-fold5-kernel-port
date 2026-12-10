// SPDX-License-Identifier: GPL-2.0-only
/* Q5Q M198: /sys/kernel/boot_cdsp/{boot,diag,cdsprm_tx,peek} */
#include <linux/init.h>
#include <linux/io.h>
#include <linux/kobject.h>
#include <linux/kstrtox.h>
#include <linux/hex.h>
#include <linux/mutex.h>
#include <linux/of.h>
#include <linux/remoteproc.h>
#include <linux/rpmsg.h>
#include <linux/sysfs.h>
#include <linux/delay.h>
#include <linux/moduleparam.h>
#include <linux/workqueue.h>
#include <linux/soc/qcom/smem.h>
#include <linux/soc/qcom/qcom_aoss.h>
#include <linux/of_platform.h>
#include <linux/platform_device.h>

static DEFINE_MUTEX(q5q_cdsp_lock);
static struct rproc *q5q_cdsp;

static struct rproc *q5q_cdsp_find(void)
{
	struct device_node *np = of_find_compatible_node(NULL, NULL, "qcom,sm8550-cdsp-pas");
	struct rproc *rproc;

	if (!np)
		return NULL;
	rproc = rproc_get_by_phandle(np->phandle);
	of_node_put(np);
	return rproc;
}

static void q5q_cdsp_work_fn(struct work_struct *work)
{
	struct rproc *rproc = q5q_cdsp_find();
	int ret;

	if (!rproc) {
		pr_warn("Q5Q-CDSP: remoteproc cdsp non trovato\n");
		return;
	}
	mutex_lock(&q5q_cdsp_lock);
	ret = rproc->state == RPROC_RUNNING ? 0 : rproc_boot(rproc);
	pr_info("Q5Q-CDSP: avvio %d\n", ret);
	if (!ret)
		q5q_cdsp = rproc;
	else
		rproc_put(rproc);
	mutex_unlock(&q5q_cdsp_lock);
}
static DECLARE_DELAYED_WORK(q5q_cdsp_work, q5q_cdsp_work_fn);
/* Spento di base finche' il CDSP non resta vivo dopo l'handover. */
static bool q5q_cdsp_enable = true;
module_param_named(enable, q5q_cdsp_enable, bool, 0644);
static unsigned int q5q_cdsp_delay_s;
module_param_named(delay_s, q5q_cdsp_delay_s, uint, 0644);

static ssize_t boot_store(struct kobject *kobj, struct kobj_attribute *attr,
			  const char *buf, size_t count)
{
	int val;

	if (kstrtoint(buf, 0, &val) || val != 1)
		return -EINVAL;
	if (q5q_cdsp_enable && !q5q_cdsp)
		schedule_delayed_work(&q5q_cdsp_work, q5q_cdsp_delay_s * HZ);
	return count;
}

static ssize_t boot_show(struct kobject *kobj, struct kobj_attribute *attr, char *buf)
{
	return sysfs_emit(buf, "%d\n", q5q_cdsp ? 1 : 0);
}
static struct kobj_attribute q5q_cdsp_boot = __ATTR(boot, 0664, boot_show, boot_store);

struct q5q_ss { u32 stat_type; u32 count; u64 last_entered_at; u64 last_exited_at; u64 accumulated; };
static int q5q_stat(char *buf, int o, const char *n, unsigned int item, unsigned int pid)
{
	size_t sz;
	struct q5q_ss *s = qcom_smem_get(pid, item, &sz);

	if (IS_ERR(s))
		return o + sysfs_emit_at(buf, o, "%s: err %ld\n", n, PTR_ERR(s));
	return o + sysfs_emit_at(buf, o, "%s: type=%08x count=%u entered=%llu exited=%llu acc=%llu\n", n,
				 s->stat_type, s->count, s->last_entered_at, s->last_exited_at, s->accumulated);
}
static int q5q_reason(char *buf, int o, const char *n, unsigned int item)
{
	size_t sz;
	char *s = qcom_smem_get(QCOM_SMEM_HOST_ANY, item, &sz);

	if (IS_ERR(s))
		return o + sysfs_emit_at(buf, o, "motivo %s: err %ld\n", n, PTR_ERR(s));
	return o + sysfs_emit_at(buf, o, "motivo %s (%zu): '%.*s'\n", n, sz, (int)min_t(size_t, sz, 160), s);
}
static ssize_t diag_show(struct kobject *kobj, struct kobj_attribute *attr, char *buf)
{
	int o = 0;

	o = q5q_stat(buf, o, "modem", 605, 1);
	o = q5q_stat(buf, o, "adsp", 606, 2);
	o = q5q_stat(buf, o, "cdsp", 607, 5);
	o = q5q_stat(buf, o, "adsp_island", 613, 2);
	o = q5q_reason(buf, o, "cdsp", 601);
	o = q5q_reason(buf, o, "adsp", 423);
	return o;
}
static struct kobj_attribute q5q_cdsp_diag = __ATTR_RO(diag);

/* canale cdsprm (gestore risorse del CDSP): solo ascolto e invio manuale */
static bool q5q_rm_enable = true;
module_param_named(cdsprm, q5q_rm_enable, bool, 0644);
static struct rpmsg_device *q5q_rm_dev;
static unsigned int q5q_rm_rx;
static int q5q_rm_cb(struct rpmsg_device *rpdev, void *data, int len, void *priv, u32 addr)
{
	if (q5q_rm_rx++ < 64) {
		pr_info("Q5Q-CDSPRM: rx #%u len %d\n", q5q_rm_rx, len);
		print_hex_dump(KERN_INFO, "Q5Q-CDSPRM rx: ", DUMP_PREFIX_OFFSET, 16, 4, data, min(len, 64), false);
	}
	return 0;
}
static int q5q_rm_probe(struct rpmsg_device *rpdev)
{
	if (!q5q_rm_enable)
		return -ENODEV;
	q5q_rm_dev = rpdev;
	q5q_rm_rx = 0;
	pr_info("Q5Q-CDSPRM: canale aperto\n");
	return 0;
}
static void q5q_rm_remove(struct rpmsg_device *rpdev)
{
	q5q_rm_dev = NULL;
	pr_info("Q5Q-CDSPRM: canale chiuso\n");
}
static const struct rpmsg_device_id q5q_rm_ids[] = { { .name = "cdsprmglink-apps-dsp" }, { } };
static struct rpmsg_driver q5q_rm_drv = {
	.probe = q5q_rm_probe, .remove = q5q_rm_remove, .callback = q5q_rm_cb, .id_table = q5q_rm_ids,
	.drv = { .name = "q5q_cdsprm" },
};
static ssize_t cdsprm_tx_store(struct kobject *kobj, struct kobj_attribute *attr, const char *buf, size_t count)
{
	u8 msg[64];
	size_t n = count;
	int ret;

	while (n && (buf[n - 1] == '\n' || buf[n - 1] == ' '))
		n--;
	if (!n || (n & 1) || n / 2 > sizeof(msg) || hex2bin(msg, buf, n / 2))
		return -EINVAL;
	if (!q5q_rm_dev)
		return -ENODEV;
	ret = rpmsg_send(q5q_rm_dev->ept, msg, n / 2);
	pr_info("Q5Q-CDSPRM: tx %zu byte -> %d\n", n / 2, ret);
	return ret ? ret : count;
}
static struct kobj_attribute q5q_cdsp_rmtx = __ATTR_WO(cdsprm_tx);

/* lettura di un registro fisico (diagnosi; un indirizzo protetto manda in panic) */
static u64 q5q_peek_addr;
static u32 q5q_peek_n = 1;
static ssize_t peek_store(struct kobject *kobj, struct kobj_attribute *attr, const char *buf, size_t count)
{
	if (sscanf(buf, "%llx %u", &q5q_peek_addr, &q5q_peek_n) < 1)
		return -EINVAL;
	q5q_peek_n = clamp(q5q_peek_n, 1u, 64u);
	return count;
}
static ssize_t peek_show(struct kobject *kobj, struct kobj_attribute *attr, char *buf)
{
	void __iomem *m;
	int o = 0;
	u32 i;

	if (!q5q_peek_addr)
		return -EINVAL;
	m = ioremap(q5q_peek_addr & ~3ULL, q5q_peek_n * 4);
	if (!m)
		return -ENOMEM;
	for (i = 0; i < q5q_peek_n; i++)
		o += sysfs_emit_at(buf, o, "%llx: %08x\n", (q5q_peek_addr & ~3ULL) + i * 4, readl(m + i * 4));
	iounmap(m);
	return o;
}
static struct kobj_attribute q5q_cdsp_peek = __ATTR(peek, 0600, peek_show, peek_store);

static struct qmp *q5q_qmp;
static ssize_t qmp_tx_store(struct kobject *kobj, struct kobj_attribute *attr, const char *buf, size_t count)
{
	char msg[96];
	int ret;

	if (count >= sizeof(msg))
		return -EINVAL;
	strscpy(msg, buf, sizeof(msg));
	strim(msg);
	if (!q5q_qmp) {
		struct device_node *np = of_find_compatible_node(NULL, NULL, "qcom,sm8550-cdsp-pas");
		struct platform_device *pdev = np ? of_find_device_by_node(np) : NULL;
		struct qmp *q;

		of_node_put(np);
		if (!pdev)
			return -ENODEV;
		q = qmp_get(&pdev->dev);
		if (IS_ERR(q))
			return PTR_ERR(q);
		q5q_qmp = q;
	}
	ret = qmp_send(q5q_qmp, "%s", msg);
	pr_info("Q5Q-QMP: '%s' -> %d\n", msg, ret);
	return ret ? ret : count;
}
static struct kobj_attribute q5q_cdsp_qmptx = __ATTR_WO(qmp_tx);

static ssize_t poke_store(struct kobject *kobj, struct kobj_attribute *attr, const char *buf, size_t count)
{
	void __iomem *m;
	u64 addr;
	u32 val;

	if (sscanf(buf, "%llx %x", &addr, &val) != 2)
		return -EINVAL;
	m = ioremap(addr & ~3ULL, 4);
	if (!m)
		return -ENOMEM;
	writel(val, m);
	iounmap(m);
	pr_info("Q5Q-POKE: %llx <- %08x\n", addr, val);
	return count;
}
static struct kobj_attribute q5q_cdsp_poke = __ATTR_WO(poke);

static struct attribute *q5q_cdsp_attrs[] = {
	&q5q_cdsp_boot.attr, &q5q_cdsp_diag.attr, &q5q_cdsp_rmtx.attr, &q5q_cdsp_peek.attr, &q5q_cdsp_qmptx.attr, &q5q_cdsp_poke.attr, NULL
};
static const struct attribute_group q5q_cdsp_group = { .attrs = q5q_cdsp_attrs };

static int __init q5q_boot_cdsp_init(void)
{
	struct kobject *kobj = kobject_create_and_add("boot_cdsp", kernel_kobj);

	if (!kobj)
		return -ENOMEM;
	if (register_rpmsg_driver(&q5q_rm_drv))
		pr_warn("Q5Q-CDSPRM: registrazione fallita\n");
	return sysfs_create_group(kobj, &q5q_cdsp_group);
}
late_initcall(q5q_boot_cdsp_init);
