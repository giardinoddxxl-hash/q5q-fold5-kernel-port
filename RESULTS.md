# Verified Galaxy Z Fold5 results

The tests below describe specific builds on one Galaxy Z Fold5. They do not imply support across firmware revisions or other devices.

| Area | Build | Observed result and limits |
| --- | --- | --- |
| Wi-Fi client | M189 #297 | wlan0 enumerated, scan returned 16 results, association and IPv4 succeeded. The tested series delivered 10/10 pings to the gateway and 9/10 to an internet host. |
| Hotspot | M189 #297 | Two 2.4 GHz WPA2 starts reached Android TetheredState after the AP WMM change, with no new firmware crash dumps. External-client DHCP, NAT and traffic were not tested in this run. |
| Camera startup | #349 | With the CPAS change, Android enumerated 12 camera devices and opened the main preview. The verification reported zero CPAS handshake failures in its test window. |
| Iris AVC 4K60 decode | #349 | A synthetic 25-second clip decoded all 1,500 frames in repeated runs before and after a reboot. Separate Gallery playback reported 10 dropped frames and does not establish flawless frame pacing. |
| Display profiles | #349 | The wide-color profile was active on the tested display configuration. Android reported Display P3 and sRGB modes during verification. This was a mode check, not a colorimeter calibration. |
| Camera recording baseline | #349 | After rolling back an experimental zoom change, the main camera saved a photo and a 10.927-second 4K AVC clip with 326 frames. |

The 2× preview stutter remains open. Both Linux 5.15 and #349 reproduced a Camera Serial Interface Decoder PPP overflow during the sensor mode change. One clock experiment eliminated the observed preview overflows but did not pass longer recording tests. It was reverted. Recording stability during zoom transitions remains a separate verification requirement.
