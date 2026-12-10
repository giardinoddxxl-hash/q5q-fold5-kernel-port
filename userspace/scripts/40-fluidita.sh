#!/system/bin/sh
# Q5Q M490: launcher e SystemUI (tendina) compilati in modo "speed" (codice nativo completo, niente
# interprete/JIT al primo trascinamento della tendina o allo scorrimento della home). Un aggiornamento del launcher
# torna a "verify": qui si ricompila una volta per avvio, solo se serve. Spegnere: touch /data/misc/q5q/fluidita.off
Q=/data/misc/q5q; L=$Q/logs/fluidita.log
[ -e $Q/fluidita.off ] && exit 0
[ "$1" = giro ] || { setsid sh "$0" giro > /dev/null 2>&1 < /dev/null & exit 0; }
echo 0 > /sys/fs/cgroup/cgroup.procs 2>/dev/null
while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 5; done
sleep 90
mkdir -p $Q/logs
for p in com.q5q.launcher com.android.systemui com.android.settings; do   # Game Space (org.q5q.profiles) gira dall APK montato: non compilabile
  st=$(dumpsys package dexopt 2>/dev/null | grep -A3 "^  \[$p\]" | grep -m1 -o "status=[a-z-]*")
  case "$st" in status=speed|status=everything) continue;; esac
  r=$(cmd package compile -m speed -f $p 2>&1 | tail -1)
  echo "$(date '+%m-%d %H:%M:%S') $p $st -> $r" >> $L
done
exit 0
