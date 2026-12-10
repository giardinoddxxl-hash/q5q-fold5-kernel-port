#!/system/bin/sh
# Fold OS M501: PhhIms con cancellazione d'eco corretta (riferimento continuo, cancello d'eco) e microfono che
# segue il dispositivo della chiamata (cuffie BT/cablate). Installata una volta dopo l'avvio se non lo e' gia'.
# Spegnere: touch /data/misc/q5q/ims501.off
Q=/data/misc/q5q; A=$Q/mod/ims501/PhhIms.apk
[ -f $Q/ims501.off ] && exit 0
[ "$1" = giro ] || { setsid sh "$0" giro > /dev/null 2>&1 < /dev/null & exit 0; }
while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 5; done; sleep 30
[ -f $A ] || exit 0
s=$(sha256sum $A | cut -c1-16)
[ "$(cat $Q/ims501.fatto 2>/dev/null)" = "$s" ] && exit 0
# mai durante una chiamata
for i in $(seq 1 120); do dumpsys telephony.registry | grep -q "mCallState=0" && ! dumpsys audio | grep -q "Audio mode: MODE_IN" && break; sleep 15; done
cp $A /data/local/tmp/ims501.apk; chmod 644 /data/local/tmp/ims501.apk
r=$(pm install -r -d /data/local/tmp/ims501.apk 2>&1); rm -f /data/local/tmp/ims501.apk
case "$r" in *Success*) echo $s > $Q/ims501.fatto;; esac
echo "<5>FoldOS M501: PhhIms: $r" > /dev/kmsg
exit 0
