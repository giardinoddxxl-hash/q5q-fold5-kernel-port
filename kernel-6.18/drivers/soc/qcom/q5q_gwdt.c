// SPDX-License-Identifier: GPL-2.0
/* q5q: watchdog virtuale Gunyah, chiamate identiche a gh_virt_wdt.c del kernel Samsung 5.15 */
#include <linux/syscore_ops.h>
#include <linux/suspend.h>
#include <linux/notifier.h>
#include <linux/arm-smccc.h>
#include <linux/init.h>
#include <linux/kernel.h>
#include <linux/moduleparam.h>
#include <linux/timer.h>

#define Q5Q_WDT(n)	ARM_SMCCC_CALL_VAL(ARM_SMCCC_FAST_CALL, ARM_SMCCC_SMC_32, ARM_SMCCC_OWNER_VENDOR_HYP, n)
#define Q5Q_WDT_CONTROL		Q5Q_WDT(0x0005)
#define Q5Q_WDT_STATUS		Q5Q_WDT(0x0006)
#define Q5Q_WDT_PET		Q5Q_WDT(0x0007)
#define Q5Q_WDT_SET_TIME	Q5Q_WDT(0x0008)

static int q5q_gwdt_mode;
module_param_named(mode, q5q_gwdt_mode, int, 0644);
static struct timer_list q5q_gwdt_timer;
static unsigned int q5q_gwdt_n;

static void q5q_gwdt_status(const char *quando)
{
	struct arm_smccc_res r;

	arm_smccc_1_1_smc(Q5Q_WDT_STATUS, 0, &r);
	pr_info("Q5Q-GWDT: %s: esito %ld, acceso %lu, ms dall'ultimo colpo %lu, scaduto %lu (a1 0x%lx)\n", quando,
		(long)r.a0, r.a1 & 1, r.a2, (r.a1 >> 31) & 1, r.a1);
}

static void q5q_gwdt_pet(struct timer_list *t)
{
	struct arm_smccc_res r;

	arm_smccc_1_1_smc(Q5Q_WDT_PET, 0, &r);
	if (!(q5q_gwdt_n++ % 10))
		q5q_gwdt_status("periodico");
	mod_timer(&q5q_gwdt_timer, jiffies + 3 * HZ);
}

static int __init q5q_gwdt_init(void)
{
	struct arm_smccc_res r;

	q5q_gwdt_status("avvio");
	if (q5q_gwdt_mode == 1) {
		arm_smccc_1_1_smc(Q5Q_WDT_CONTROL, 2, &r);
		pr_info("Q5Q-GWDT: spento, esito %ld\n", (long)r.a0);
	} else if (q5q_gwdt_mode == 2) {
		arm_smccc_1_1_smc(Q5Q_WDT_SET_TIME, 15000, 30000, &r);
		pr_info("Q5Q-GWDT: tempi 15/30 s, esito %ld\n", (long)r.a0);
		arm_smccc_1_1_smc(Q5Q_WDT_CONTROL, 3, &r);
		pr_info("Q5Q-GWDT: acceso, esito %ld\n", (long)r.a0);
		arm_smccc_1_1_smc(Q5Q_WDT_PET, 0, &r);
		timer_setup(&q5q_gwdt_timer, q5q_gwdt_pet, 0);
		mod_timer(&q5q_gwdt_timer, jiffies + 3 * HZ);
	}
	q5q_gwdt_status("dopo");
	return 0;
}
/* M109: niente watchdog mentre il sistema dorme */
static int q5q_gwdt_suspend(void)
{
	struct arm_smccc_res r;

	if (q5q_gwdt_mode != 2)
		return 0;
	timer_delete(&q5q_gwdt_timer);
	arm_smccc_1_1_smc(Q5Q_WDT_CONTROL, 2, &r);
	return 0;
}

static void q5q_gwdt_resume(void)
{
	struct arm_smccc_res r;

	if (q5q_gwdt_mode != 2)
		return;
	arm_smccc_1_1_smc(Q5Q_WDT_SET_TIME, 15000, 30000, &r);
	arm_smccc_1_1_smc(Q5Q_WDT_CONTROL, 3, &r);
	arm_smccc_1_1_smc(Q5Q_WDT_PET, 0, &r);
	mod_timer(&q5q_gwdt_timer, jiffies + 3 * HZ);
}

/* M173: s2idle salta le syscore_ops; il notifier PM vale per s2idle, deep e ibernazione */
static unsigned int q5q_gwdt_sleeps;

static int q5q_gwdt_pm_event(struct notifier_block *nb, unsigned long ev, void *unused)
{
	switch (ev) {
	case PM_SUSPEND_PREPARE:
	case PM_HIBERNATION_PREPARE:
	case PM_RESTORE_PREPARE:
		q5q_gwdt_suspend();
		if (!(q5q_gwdt_sleeps++ % 20))
			pr_info("Q5Q-GWDT-M173: watchdog fermo per la sospensione (n. %u)\n", q5q_gwdt_sleeps);
		break;
	case PM_POST_SUSPEND:
	case PM_POST_HIBERNATION:
	case PM_POST_RESTORE:
		q5q_gwdt_resume();
		if (q5q_gwdt_sleeps % 20 == 1)
			q5q_gwdt_status("M173 dopo la sospensione");
		break;
	}
	return NOTIFY_DONE;
}

static struct notifier_block q5q_gwdt_pm_nb = {
	.notifier_call = q5q_gwdt_pm_event,
	.priority = INT_MAX,	/* primo a spegnerlo, prima che i driver inizino a sospendersi */
};

static struct syscore_ops q5q_gwdt_syscore = {
	.suspend = q5q_gwdt_suspend,
	.resume = q5q_gwdt_resume,
};

static int __init q5q_gwdt_pm_init(void)
{
	if (q5q_gwdt_mode == 2) {
		register_syscore_ops(&q5q_gwdt_syscore);
		register_pm_notifier(&q5q_gwdt_pm_nb);
		pr_info("Q5Q-GWDT-M173: notifier sospensione s2idle registrato\n");
	}
	pr_info("Q5Q-GWDT-M109: gestione sospensione %s\n", q5q_gwdt_mode == 2 ? "attiva" : "non necessaria");
	return 0;
}
late_initcall(q5q_gwdt_pm_init);

core_initcall(q5q_gwdt_init);
