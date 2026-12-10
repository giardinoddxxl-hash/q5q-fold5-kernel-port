#!/system/bin/sh
# Fold OS M497: RAW/DNG della modalita' Pro. Il passaggio "ProRgbConversion" della Samsung Camera usa
# libAIQSolution_MPISingleRGB40, che carica libMPISingleRGB40 (+Tuning): mancando nella ROM, ogni foto RAW
# veniva scartata ("onPostProcessingError") e restava solo il JPEG. Le due librerie (firmware stock F946B)
# vengono aggiunte a /system/lib64 con un overlay in sola lettura; il sistema non viene modificato.
# Se la M434 (tutte le librerie fotocamera) e' attiva, le contiene gia' e questo script non fa nulla.
# Protezione: se l'avvio dopo il montaggio non si completa, al riavvio successivo si disattiva da sola.
# Spegnere: touch /data/misc/q5q/camraw497.off
Q=/data/misc/q5q; L=$Q/mod/camraw497
[ -f $Q/camraw497.off ] && exit 0
[ -f $L/libMPISingleRGB40.camera.samsung.so ] || exit 0
[ -r /system/lib64/libMPISingleRGB40.camera.samsung.so ] && exit 0
if [ -f $Q/camraw497.prova ]; then
  rm -f $Q/camraw497.prova; touch $Q/camraw497.off
  echo "<3>Q5Q-M497: l'avvio precedente non si e' completato: librerie RAW disattivate" > /dev/kmsg; exit 0
fi
chown -R 0:0 $L; chmod 755 $L; chmod 644 $L/*.so
chcon u:object_r:system_lib_file:s0 $L $L/*.so 2>/dev/null
echo 1 > $Q/camraw497.prova
mount -t overlay q5qraw -o ro,lowerdir=$L:/system/lib64 /system/lib64 || { rm -f $Q/camraw497.prova; echo "<4>Q5Q-M497: overlay non montato" > /dev/kmsg; exit 0; }
if [ ! -r /system/lib64/libc++.so ] || [ ! -r /system/lib64/libMPISingleRGB40.camera.samsung.so ]; then
  umount -l /system/lib64; rm -f $Q/camraw497.prova; echo "<4>Q5Q-M497: verifica fallita, overlay tolto" > /dev/kmsg; exit 0
fi
echo "<5>Q5Q-M497: librerie RAW/DNG aggiunte" > /dev/kmsg
( while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 3; done; rm -f $Q/camraw497.prova ) > /dev/null 2>&1 < /dev/null &
exit 0
