// SPDX-License-Identifier: GPL-2.0-only
#include <linux/dma-mapping.h>
#include <linux/firmware/qcom/qcom_scm.h>
#include <linux/module.h>
#include <linux/of.h>
#include <linux/platform_device.h>
#include <linux/scatterlist.h>
#include <linux/uio_driver.h>

#define Q5Q_RMTFS_SIZE 0x280000
#define RMTFS_DMA_ATTRS DMA_ATTR_FORCE_CONTIGUOUS

struct q5q_rmtfs {
	struct uio_info info;
	struct device *dev;
	void *buffer;
	dma_addr_t dma;
	phys_addr_t phys;
	u64 owners;
};

static int q5q_rmtfs_mmap(struct uio_info *info, struct vm_area_struct *vma)
{
	struct q5q_rmtfs *mem = info->priv;

	if (vma->vm_pgoff || vma->vm_end - vma->vm_start > Q5Q_RMTFS_SIZE)
		return -EINVAL;
	return dma_mmap_attrs(mem->dev, vma, mem->buffer, mem->dma,
			      Q5Q_RMTFS_SIZE, RMTFS_DMA_ATTRS);
}

static int q5q_rmtfs_probe(struct platform_device *pdev)
{
	const struct qcom_scm_vmperm shared[] = {
		{ .vmid = QCOM_SCM_VMID_HLOS, .perm = QCOM_SCM_PERM_RW },
		{ .vmid = QCOM_SCM_VMID_MSS_MSA, .perm = QCOM_SCM_PERM_RW },
	};
	const struct qcom_scm_vmperm host = {
		.vmid = QCOM_SCM_VMID_HLOS, .perm = QCOM_SCM_PERM_RWX,
	};
	struct device *dev = &pdev->dev;
	struct q5q_rmtfs *mem;
	struct sg_table sg;
	int ret;

	if (!qcom_scm_is_available())
		return -EPROBE_DEFER;
	ret = dma_set_mask_and_coherent(dev, DMA_BIT_MASK(32));
	if (ret)
		return ret;
	mem = devm_kzalloc(dev, sizeof(*mem), GFP_KERNEL);
	if (!mem)
		return -ENOMEM;
	mem->dev = dev;
	mem->buffer = dma_alloc_attrs(dev, Q5Q_RMTFS_SIZE, &mem->dma,
				      GFP_KERNEL, RMTFS_DMA_ATTRS);
	if (!mem->buffer)
		return -ENOMEM;
	ret = dma_get_sgtable_attrs(dev, &sg, mem->buffer, mem->dma,
				    Q5Q_RMTFS_SIZE, RMTFS_DMA_ATTRS);
	if (ret)
		goto free_buffer;
	mem->phys = sg_phys(sg.sgl);
	if (sg.orig_nents != 1 || sg.sgl->length != Q5Q_RMTFS_SIZE ||
	    mem->phys != mem->dma)
		ret = -ERANGE;
	sg_free_table(&sg);
	if (ret)
		goto free_buffer;

	mem->owners = BIT_ULL(QCOM_SCM_VMID_HLOS);
	ret = qcom_scm_assign_mem(mem->phys, Q5Q_RMTFS_SIZE, &mem->owners,
				  shared, ARRAY_SIZE(shared));
	if (ret)
		goto free_buffer;
	mem->info.name = "rmtfs";
	mem->info.version = "1.0";
	mem->info.mem[0].addr = mem->phys;
	mem->info.mem[0].size = Q5Q_RMTFS_SIZE;
	mem->info.mem[0].memtype = UIO_MEM_PHYS;
	mem->info.priv = mem;
	mem->info.mmap = q5q_rmtfs_mmap;
	ret = uio_register_device(dev, &mem->info);
	if (!ret) {
		dev_info(dev, "Q5Q-RMTFS: modem buffer registered\n");
		return 0;
	}
	if (qcom_scm_assign_mem(mem->phys, Q5Q_RMTFS_SIZE, &mem->owners, &host, 1))
		return dev_err_probe(dev, ret, "retaining shared allocation after registration failure\n");
free_buffer:
	dma_free_attrs(dev, Q5Q_RMTFS_SIZE, mem->buffer, mem->dma, RMTFS_DMA_ATTRS);
	return dev_err_probe(dev, ret, "modem buffer unavailable\n");
}

static const struct of_device_id q5q_rmtfs_match[] = {
	{ .compatible = "samsung,q5q-modem-uio" }, {}
};
MODULE_DEVICE_TABLE(of, q5q_rmtfs_match);
/* The static board device and its modem mapping live until system shutdown. */
static struct platform_driver q5q_rmtfs_driver = {
	.driver = {
		.name = "q5q-modem-uio",
		.of_match_table = q5q_rmtfs_match,
		.suppress_bind_attrs = true,
	},
	.probe = q5q_rmtfs_probe,
};
builtin_platform_driver(q5q_rmtfs_driver);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Q5Q modem remote storage shared memory");
