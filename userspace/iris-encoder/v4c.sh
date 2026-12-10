# v4c.sh <percorso modulo sotto .intermediates> <nome .so>: ricompila una libreria vendor senza soong
# oggetti (tutti, o solo quelli che corrispondono a $ONLY se gia' presenti) + link con le librerie del telefono
set -e
cd /home/alex/px17; N=prebuilts/build-tools/linux-x86/bin/ninja; C=out/combined-custom_q5q.ninja
M=$1; L=$2; D=out/soong/.intermediates/$M/android_vendor_arm64_armv8-2a-dotprod_shared
W=/home/alex/v4b; Q=$W/q_$L.txt; LIBS=$W/libs
[ -s $Q ] || timeout 170 $N -f $C -t query $D/unstripped/$L > $Q
OBJS=$(awk 'NR>2 && /^ *\|/ {exit} NR>2 && !/outputs:/ {gsub(/^ +/,""); print}' $Q)
for o in $OBJS; do
  if [ -e "$o" ] && [ "${ONLY:-}" != "" ] && ! echo "$o" | grep -qE "$ONLY"; then continue; fi
  mkdir -p $(dirname $o); timeout 150 $N -f $C -t commands -s $o | tail -1 > $W/c.sh
  echo "== $(basename $o)"; bash $W/c.sh 2>&1 | grep -E "error" | head -8
  [ -e "$o" ] || { echo "MANCA $o"; exit 1; }
done
mkdir -p $D/unstripped $D/before_final_validations
R=$D/unstripped/$L.rsp; : > $R
for o in $OBJS; do echo $o >> $R; done
for b in $(grep -E '^ *\|\|' $Q | sed 's/^ *|| *//' | xargs -n1 basename); do
  [ -e $LIBS/$b ] || { echo "LIBRERIA MANCANTE $b"; exit 1; }; echo $LIBS/$b >> $R; done
for a in $(grep -E '^ *\| .*\.a$' $Q | sed 's/^ *| *//'); do [ -e $a ] && echo $a >> $R; done
for t in $D/unstripped/$L $D/before_final_validations/$L $D/$L; do
  timeout 150 $N -f $C -t commands -s $t | tail -1 > $W/c.sh
  echo "== $(basename $(dirname $t))/$L"; bash $W/c.sh 2>&1 | grep -vE "^$" | head -15
done
ls -la $D/$L; sha256sum $D/$L | cut -c1-16
