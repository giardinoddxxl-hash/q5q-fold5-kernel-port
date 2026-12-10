// SPDX-License-Identifier: GPL-2.0
/* q5q: copia sincrona di ogni printk nel sec_log_buf Samsung, leggibile da /proc/last_kmsg al riavvio successivo */
#include <linux/init.h>
#include <linux/io.h>
#include <linux/kernel.h>
#include <linux/sched/clock.h>
#include <linux/spinlock.h>
#include <linux/workqueue.h>

#define Q5Q_SLB_ADDR	0x880200000ULL
#define Q5Q_SLB_SIZE	0x200000
#define Q5Q_SLB_MAGIC	0x4d474f4c

struct q5q_slb { u32 boot_cnt; u32 magic; u32 idx; u32 prev_idx; char buf[]; };
static struct q5q_slb __iomem *q5q_slb;
static u32 q5q_slb_size, q5q_slb_n;
static DEFINE_RAW_SPINLOCK(q5q_slb_lock);
static char q5q_slb_line[768];

void q5q_slb_vemit(const char *fmt, va_list args);
void q5q_slb_vemit(const char *fmt, va_list args)
{
	unsigned long fl;
	u64 t;
	u32 idx, f, n;

	if (!q5q_slb)
		return;
	if (fmt[0] == '\001' && fmt[1])
		fmt += 2;
	raw_spin_lock_irqsave(&q5q_slb_lock, fl);
	t = local_clock();
	n = scnprintf(q5q_slb_line, 24, "[%5lu.%06lu] ", (unsigned long)(t / 1000000000ULL), (unsigned long)(t % 1000000000ULL) / 1000);
	n += vscnprintf(q5q_slb_line + n, sizeof(q5q_slb_line) - n - 1, fmt, args);
	if (n && q5q_slb_line[n - 1] != '\n')
		q5q_slb_line[n++] = '\n';
	idx = readl(&q5q_slb->idx) % q5q_slb_size;
	f = min(n, q5q_slb_size - idx);
	memcpy_toio(&q5q_slb->buf[idx], q5q_slb_line, f);
	if (n > f)
		memcpy_toio(q5q_slb->buf, q5q_slb_line + f, n - f);
	writel(readl(&q5q_slb->idx) + n, &q5q_slb->idx);
	q5q_slb_n++;
	raw_spin_unlock_irqrestore(&q5q_slb_lock, fl);
}

static void q5q_slb_diag(struct work_struct *w)
{
	pr_info("Q5Q-SLB: righe copiate %u, idx %u, magic 0x%08x\n", q5q_slb_n, readl(&q5q_slb->idx), readl(&q5q_slb->magic));
}
static DECLARE_DELAYED_WORK(q5q_slb_work, q5q_slb_diag);

static int __init q5q_slb_init(void)
{
	struct q5q_slb __iomem *p = ioremap(Q5Q_SLB_ADDR, Q5Q_SLB_SIZE);
	u32 magic, idx;

	if (!p)
		return -ENOMEM;
	magic = readl(&p->magic); idx = readl(&p->idx);
	if (magic != Q5Q_SLB_MAGIC) { writel(Q5Q_SLB_MAGIC, &p->magic); writel(0, &p->idx); writel(0, &p->prev_idx); }
	q5q_slb_size = Q5Q_SLB_SIZE - 16;
	q5q_slb = p;
	pr_info("Q5Q-SLB: printk copiati nel sec_log_buf, magic 0x%08x idx %u, Linux 6.18 q5q\n", magic, idx);
	schedule_delayed_work(&q5q_slb_work, 10 * HZ);
	return 0;
}
core_initcall(q5q_slb_init);
