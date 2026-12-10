# Linux 6.18 sources touched by Q5Q

Full copies of selected files from the Q5Q tree (`android17-6.18-lts`, merge `c22205f6c5bc`) so they can be read and indexed as code. The authoritative change set is [`0003-q5q-6.18-drivers.patch`](../0003-q5q-6.18-drivers.patch).

- New Q5Q drivers: `drivers/soc/qcom/q5q_*.c`, `drivers/uio/q5q_rmtfs.c`, `drivers/net/wireless/ath/ath11k/q5q_vendor.c`, `drivers/phy/phy-ti-eusb2-repeater.c`.
- Upstream files with large Q5Q changes, as modified: `drivers/soc/qcom/icc-bwmon.c`, `drivers/iommu/arm/arm-smmu/arm-smmu-qcom.c`, `drivers/remoteproc/qcom_q6v5_pas.c`.

Each file keeps its SPDX license header.
