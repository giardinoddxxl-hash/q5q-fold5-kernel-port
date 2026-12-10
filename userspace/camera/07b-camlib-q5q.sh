#!/system/bin/sh
# Q5Q M492: le librerie Samsung del Ritratto (app e HAL) non riconoscevano il Fold5 (ro.product.name = custom_q5q,
# tabella modelli senza "SM-F946") -> ID dispositivo 0 -> crash a ogni foto Ritratto e sfocatura live ridotta.
# Copie con "SM-F946" nella tabella montate sopra le originali. Spegnere: touch /data/misc/q5q/camlib492.off
M=/data/misc/q5q/mod/camlib492
[ -e /data/misc/q5q/camlib492.off ] && exit 0
[ -d $M ] || exit 0
nuove=0
monta() { # $1 file sorgente, $2 destinazione, $3 contesto
  [ -f "$1" ] && [ -f "$2" ] || return
  grep -q " $2 " /proc/mounts && return
  chmod 644 "$1"; chcon $3 "$1" 2>/dev/null
  mount -o bind,ro "$1" "$2" && { nuove=1; echo "Q5Q-M492: $(basename $2) montata" > /dev/kmsg; }
}
for f in $M/*.so; do monta "$f" /system/lib64/$(basename $f) u:object_r:system_lib_file:s0; done
for f in $M/vendor/*.so; do monta "$f" /vendor/lib64/$(basename $f) u:object_r:vendor_file:s0; done
# se il provider della fotocamera e' gia' partito con le librerie vecchie, lo si riavvia (riparte da solo)
if [ $nuove = 1 ] && [ -n "$(ls $M/vendor/*.so 2>/dev/null)" ]; then
  p=$(pidof vendor.samsung.hardware.camera.provider-service_64.real); [ -n "$p" ] && kill $p
fi
exit 0
