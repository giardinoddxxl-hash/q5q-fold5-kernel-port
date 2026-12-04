# Q5Q Fold5 Kernel Port

Q5Q brings Linux 6.18 to a custom PixelOS 17 build for the Samsung Galaxy Z Fold5 (SM-F946B, q5q, Snapdragon 8 Gen 2). The project documents the work between booting a newer kernel and getting foldable hardware usable on a real phone.

This repository contains selected source patches and summarized on-device results. It is a research and contribution repository and does not provide flashable images or a complete build tree.

## Patches

| Patch | Target and scope |
| --- | --- |
| [CPAS Q-channel request](0001-q5q-cpas-request-qchannel-on-first-start.patch) | Samsung/Qualcomm camera-kernel derivative used by Q5Q #349. Requests the Q-channel during CPAS startup. Apply relative to the camera-kernel root. [GPL-2.0-only](LICENSE-GPL-2.0.txt). |
| [ath11k AP WMM policy](0002-ath11k-q5q-ap-use-firmware-wmm.patch) | Q5Q M189 #297 ath11k derivative with the earlier `ath11k_q5q_defer_wmm` option. Lets Samsung HSP firmware retain its AP EDCA defaults under that option. Apply relative to the ath11k directory. [BSD-3-Clause-Clear](LICENSE-BSD-3-Clause-Clear.txt). |

These are independent patches against different development baselines. The ath11k patch requires the preceding Q5Q compatibility change and is not a standalone mainline patch. Review the diff against the target tree before trying either patch.

## Hardware verification

[Verified results and known limits](RESULTS.md) covers Wi-Fi and hotspot, camera startup, video decoding, and display checks. Q5Q Hub is the ROM's device-control and diagnostics interface. It helps collect evidence for hardware regressions. The project keeps a separately verified Linux 5.15 baseline for comparisons and rollback.

PixelOS, Samsung, and Qualcomm are named to identify the relevant software and hardware. Q5Q is an independent project.
