#!/system/bin/sh
# Q5Q M480: Fold Reflex (latenza bassa nei giochi Vulkan, anche GLES via ANGLE).
#   sh /data/misc/q5q/fix.d/07-reflex.sh stato        -> resoconto in /sdcard/Q5Q_reflex.txt
#   ... qualita | efficienza | normale                -> texture: anisotropico 8x / LOD +0.5 / come il gioco
#   ... aggiungi <pacchetto> | togli <pacchetto>      -> forza o esclude un gioco
#   ... off | on                                      -> spegne / riaccende Fold Reflex
#   ... tutte | solo-giochi                           -> Reflex su qualunque app / solo sui giochi riconosciuti
Q=/data/misc/q5q; R=$Q/reflex; D=/data/local/debug/vulkan; L=$Q/logs
CONF=$D/fold_reflex.conf; G=$D/fold_reflex_giochi.txt; E=$R/esclusi.txt; DE=$D/fold_reflex_esclusi.txt
mkdir -p $L $R

prepara() {
  mkdir -p /data/local/debug $D
  chmod 0751 /data/local 2>/dev/null; chmod 0755 /data/local/debug $D
  if [ -f $R/libVkLayer_fold_latency.so ] && ! cmp -s $R/libVkLayer_fold_latency.so $D/libVkLayer_fold_latency.so; then
    cp $R/libVkLayer_fold_latency.so $D/libVkLayer_fold_latency.so.tmp && mv -f $D/libVkLayer_fold_latency.so.tmp $D/libVkLayer_fold_latency.so
  fi
  chmod 0644 $D/libVkLayer_fold_latency.so 2>/dev/null
  [ -f $CONF ] || printf '# Fold Reflex: opzioni per tutti i giochi (mailbox nopacing lod=0.5 aniso=8 margine=1.5)\nmargine=1.5\n' > $CONF
  grep -qx "margine=1.0" $CONF 2>/dev/null && sed -i "s/^margine=1.0$/margine=1.5/" $CONF
  touch $G $E; chmod 0644 $CONF $G $E
  [ -f $R/tutte.prima ] || { grep -qx '\*' $G || echo '*' >> $G; touch $R/tutte.prima; }   # M484: tutte le app di serie
  cp -f $E $DE; chmod 0644 $DE
  chcon u:object_r:system_file:s0 $D/libVkLayer_fold_latency.so 2>/dev/null
}

opz() {   # sostituisce la riga delle opzioni globali
  prepara
  printf '# Fold Reflex: opzioni per tutti i giochi (mailbox nopacing lod=0.5 aniso=8 margine=1.5)\n%s\n' "$1" > $CONF; chmod 0644 $CONF
  echo "Opzioni: $1 (valgono dal prossimo avvio del gioco)"
}

case "$1" in
  stato)
    O=/sdcard/Q5Q_reflex.txt
    {
      echo "== Fold Reflex (Q5Q M484) $(date '+%d/%m %H:%M:%S')"
      [ -e $Q/reflex.off ] && echo "SPENTO (reflex.off)"
      echo "proprietà debug.vulkan.layers = '$(getprop debug.vulkan.layers)'"
      ls -la $D 2>&1
      echo; echo "== stato regista"; cat $L/reflex.txt 2>/dev/null
      echo; echo "== opzioni"; cat $CONF 2>/dev/null
      echo; echo "== giochi"; cat $G 2>/dev/null
      echo; echo "== esclusi"; cat $E 2>/dev/null
      grep -qx '\*' $G 2>/dev/null && echo "(modalita' TUTTE LE APP attiva)"
      echo; echo "== diario"; tail -n 60 $L/reflex.log 2>/dev/null
      echo; echo "== misure del layer (ogni 10 s per gioco)"; logcat -d -s FoldReflex:I 2>/dev/null | tail -n 60
    } > $O 2>&1
    cat $O; exit 0;;
  qualita) opz "aniso=8 margine=1.5"; exit 0;;
  efficienza) opz "lod=0.5 margine=1.5"; exit 0;;
  normale) opz "margine=1.5"; exit 0;;
  aggiungi)
    [ -n "$2" ] || { echo "uso: aggiungi <pacchetto>"; exit 1; }
    prepara; grep -v "^$2\$" $E > $E.n; mv -f $E.n $E
    grep -q "^$2\( \|\$\)" $G || echo "$2" >> $G; chmod 0644 $G $E; cp -f $E $DE; echo "$2 aggiunto"; exit 0;;
  togli)
    [ -n "$2" ] || { echo "uso: togli <pacchetto>"; exit 1; }
    prepara; grep -v "^$2\( \|\$\)" $G > $G.n; mv -f $G.n $G
    grep -q "^$2\$" $E || echo "$2" >> $E; chmod 0644 $G $E; cp -f $E $DE; echo "$2 escluso"; exit 0;;
  tutte) prepara; grep -qx '\*' $G || echo '*' >> $G; chmod 0644 $G
    echo "Reflex forzato su qualunque app (tranne sistema, anti-cheat ed esclusi). Vale per le app aperte da adesso."; exit 0;;
  solo-giochi) prepara; grep -vx '\*' $G > $G.n; mv -f $G.n $G; chmod 0644 $G
    echo "Reflex solo sui giochi riconosciuti. Vale dal prossimo avvio delle app."; exit 0;;
  aggiorna)
    # M494: installa una nuova versione del layer SENZA sovrascrivere il file in uso. Le app che hanno gia'
    # caricato il layer tengono la copia vecchia (inode diverso) fino alla chiusura: niente crash.
    [ -s "$2" ] || { echo "uso: aggiorna <file.so>"; exit 1; }
    head -c 4 "$2" | grep -q "ELF" || { echo "non e' una libreria ELF"; exit 1; }
    for dd in $R $D; do
      cp "$2" $dd/libVkLayer_fold_latency.so.nuovo && chmod 0644 $dd/libVkLayer_fold_latency.so.nuovo &&
      chcon u:object_r:system_file:s0 $dd/libVkLayer_fold_latency.so.nuovo 2>/dev/null
      mv -f $dd/libVkLayer_fold_latency.so.nuovo $dd/libVkLayer_fold_latency.so || { echo "ERRORE in $dd"; exit 1; }
    done
    echo "layer aggiornato (sostituzione atomica): $(sha256sum $D/libVkLayer_fold_latency.so | cut -c1-16)"; exit 0;;
  off) touch $Q/reflex.off; setprop debug.vulkan.layers ""; pkill -f q5q_reflex; echo "Fold Reflex spento"; exit 0;;
  on) rm -f $Q/reflex.off; echo "Fold Reflex acceso: riavvia o esegui: sh $0"; sh $0; exit 0;;
esac

if [ -n "$1" ] && [ "$1" != giro ]; then
  echo "comando sconosciuto: '$1'"; echo "usa: stato | tutte | solo-giochi | qualita | efficienza | normale | aggiungi <pacchetto> | togli <pacchetto> | aggiorna <file.so> | off | on"; exit 1
fi
[ -e $Q/reflex.off ] && { setprop debug.vulkan.layers ""; exit 0; }
[ -x $R/q5q_reflex ] || exit 0
[ "$1" = giro ] || { setsid sh "$0" giro > /dev/null 2>&1 < /dev/null & exit 0; }
echo 0 > /sys/fs/cgroup/cgroup.procs 2>/dev/null
PF=/dev/q5q_reflex.pid; [ -f $PF ] && kill -0 "$(cat $PF)" 2>/dev/null && exit 0; echo $$ > $PF
[ -f $L/reflex.log ] && [ $(wc -c < $L/reflex.log) -gt 80000 ] && mv -f $L/reflex.log $L/reflex.log.1
while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done
prepara
setprop debug.vulkan.layers ""
while [ ! -e $Q/reflex.off ]; do
  $R/q5q_reflex
  echo "Q5Q-M480: q5q_reflex uscito ($?), riparte" > /dev/kmsg; setprop debug.vulkan.layers ""; sleep 3
done
setprop debug.vulkan.layers ""
