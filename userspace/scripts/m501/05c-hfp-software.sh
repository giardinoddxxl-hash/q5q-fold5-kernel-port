#!/system/bin/sh
# Fold OS M501: chiamate con cuffie Bluetooth come sul Samsung originale: audio della chiamata sul collegamento
# Bluetooth normale (SCO via HCI, mSBC/CVSD codificati dallo stack), non sul SlimBus del DSP (sul Fold5 il chip
# BT non risponde sul SlimBus). Imposta il percorso HFP software, la policy audio BT con le porte HFP e il modulo
# audio.bluetooth con il supporto SCO. Spegnere: touch /data/misc/q5q/hfpsw.off e riavvia.
Q=/data/misc/q5q; M=$Q/mod/hfp501
[ -e $Q/hfpsw.off ] && exit 0
setprop bluetooth.sco.managed_by_audio true
setprop bluetooth.hfp.software_datapath.enabled true
lega() { [ -f "$1" ] && [ -e "$2" ] || return 1
  grep -q " $2 " /proc/mounts && umount "$2" 2>/dev/null
  chcon "$3" "$1" 2>/dev/null; chmod 0644 "$1"; mount -o bind "$1" "$2"; }
lega $M/bluetooth_audio_policy_configuration.xml /vendor/etc/bluetooth_audio_policy_configuration.xml u:object_r:vendor_configs_file:s0
lega $M/audio.bluetooth.default.so /vendor/lib64/hw/audio.bluetooth.default.so u:object_r:vendor_file:s0
echo "<5>FoldOS M501: HFP software attivo (cuffie BT in chiamata via HCI)" > /dev/kmsg
exit 0
