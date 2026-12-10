# Q5Q Fold5 Kernel Port

Q5Q brings Linux 6.18 to a custom PixelOS 17 build for the Samsung Galaxy Z Fold5 (SM-F946B, q5q, Snapdragon 8 Gen 2). The project documents the work between booting a newer kernel and getting foldable hardware usable on a real phone.

This repository contains selected source patches and summarized on-device results. It is a research and contribution repository and does not provide flashable images or a complete build tree.

## Patches

| Patch | Target and scope |
| --- | --- |
| [CPAS Q-channel request](0001-q5q-cpas-request-qchannel-on-first-start.patch) | Samsung/Qualcomm camera-kernel derivative used by Q5Q #349. Requests the Q-channel during CPAS startup. Apply relative to the camera-kernel root. [GPL-2.0-only](LICENSE-GPL-2.0.txt). |
| [ath11k AP WMM policy](0002-ath11k-q5q-ap-use-firmware-wmm.patch) | Q5Q M189 #297 ath11k derivative with the earlier `ath11k_q5q_defer_wmm` option. Lets Samsung HSP firmware retain its AP EDCA defaults under that option. Apply relative to the ath11k directory. [BSD-3-Clause-Clear](LICENSE-BSD-3-Clause-Clear.txt). |
| [Linux 6.18 driver changes](0003-q5q-6.18-drivers.patch) | Q5Q changes to `drivers/` in the Android common kernel 6.18 tree (`android17-6.18-lts`, merge `c22205f6c5bc`): SM8550 clocks, SMMU and interconnect, bandwidth monitor, remoteproc, DRM scheduler, ath11k, plus new Q5Q drivers in `drivers/soc/qcom/q5q_*`, `drivers/uio/q5q_rmtfs.c` and the eUSB2 repeater PHY. Apply relative to the kernel root. Each file keeps its own SPDX license. |

These are independent patches against different development baselines. The ath11k patch requires the preceding Q5Q compatibility change and is not a standalone mainline patch. Review the diff against the target tree before trying either patch.

## Userspace components

The [`userspace/`](userspace) directory holds the ROM-side code written for the same Fold5 build. Each file names the Q5Q change it belongs to. Comments are in Italian.

| Directory | Contents |
| --- | --- |
| [`reflex`](userspace/reflex) | Fold Reflex: an implicit Vulkan layer (`VK_LAYER_FOLD_latency`) that paces frames just in time from `VK_GOOGLE_display_timing`, and the `q5q_reflex` daemon that enables it. A game is excluded only if it crashes inside the layer. On Castle Clash, input to display dropped from about 30 ms to about 19 ms, with 1-2% missed vsyncs. |
| [`camera`](userspace/camera) | Fold Camera Pro for the Samsung Camera app: a smali patcher that routes `CaptureRequest.Builder.build()` and repeating-request calls through `Q.java`, which adds a live panel for detail (Qualcomm sharpness 0-6), portrait depth scaling and manual focus. Also includes byte patchers for the Samsung model table (fixes the Portrait crash) and for JPEG quality 100 in the CHI override. No Samsung binaries are included. |
| [`systemui`](userspace/systemui) | Replaces the infinite charging animation of the battery icon with short sweeps. It had kept the status bar redrawing at 120 Hz for the whole charge. |
| [`scripts`](userspace/scripts) | Boot scripts: SurfaceFlinger early-phase durations at 120 Hz, and speed compilation of launcher and SystemUI. |

## Hardware verification

[Verified results and known limits](RESULTS.md) covers Wi-Fi and hotspot, camera startup, video decoding, and display checks. Q5Q Hub is the ROM's device-control and diagnostics interface. It helps collect evidence for hardware regressions. The project keeps a separately verified Linux 5.15 baseline for comparisons and rollback.

PixelOS, Samsung, and Qualcomm are named to identify the relevant software and hardware. Q5Q is an independent project.
