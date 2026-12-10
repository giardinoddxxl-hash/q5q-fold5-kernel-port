#!/system/bin/sh
# Q5Q M489: SystemUI con icona batteria a basso consumo (animazione di carica non piu' infinita a 120 Hz).
# Finche' la M489 non e' scritta in system_ext dallo zip, la applica qui con bind mount prima dell'avvio di SystemUI.
# Spegnere: touch /data/misc/q5q/sysui489.off
M=/data/misc/q5q/mod/sysui489; S=/system_ext/priv-app/SystemUI
[ -e /data/misc/q5q/sysui489.off ] && exit 0
[ -s $M/SystemUI.apk ] && [ -s $M/SystemUI.odex ] && [ -s $M/SystemUI.vdex ] || exit 0
[ "$(stat -c %s $S/SystemUI.apk)" = "$(stat -c %s $M/SystemUI.apk)" ] && cmp -s $S/SystemUI.apk $M/SystemUI.apk && exit 0
chmod 644 $M/SystemUI.*; chcon u:object_r:system_file:s0 $M/SystemUI.* 2>/dev/null
mount -o bind $M/SystemUI.apk $S/SystemUI.apk && mount -o bind $M/SystemUI.odex $S/oat/arm64/SystemUI.odex && mount -o bind $M/SystemUI.vdex $S/oat/arm64/SystemUI.vdex && echo "Q5Q-SYSUI489: ponte attivo" > /dev/kmsg
exit 0
