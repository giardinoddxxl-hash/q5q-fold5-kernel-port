#!/system/bin/sh
# Q5Q M502: encoder hardware Iris funzionanti con ingresso da superficie.
# 1) libv4l2_codec2_v4l2.so: QBUF con lunghezza dmabuf >= sizeimage del driver 6.18 (prima: EINVAL).
# 2) libv4l2_codec2_components.so + v4l2: 6 fotogrammi in volo invece di 2 (latenza firmware ~120 ms).
# 3) elenco codec: encoder AVC Iris allineato 16x16 (il firmware non produce dati con larghezze non
#    multiple di 16), fino a 4096x4096 con al massimo 36864 macroblocchi (livello 5.2: 4K anche verticale).
# Interruttore: /data/misc/q5q/iris502.off
q=/data/misc/q5q; m=$q/mod/v4l502; D=/dev/q5q-iris-vp9
log() { echo "Q5Q-M502: $*"; }
case "$(uname -r)" in 6.*) ;; *) exit 0 ;; esac
[ -e $q/iris502.off ] && exit 0
[ -d $D ] || exit 0
ok=1
for pair in libv4l2_codec2_v4l2:f7daa1d4a38d8db3 libv4l2_codec2_components:9d753f4820b76992; do
  n=${pair%%:*}; h=${pair##*:}
  [ -s $m/$n.b.so ] && [ "$(sha256sum $m/$n.b.so | cut -c1-16)" = "$h" ] || { log "$n assente o diversa: salto tutto"; ok=0; }
done
[ $ok = 1 ] || exit 0
for n in libv4l2_codec2_v4l2 libv4l2_codec2_components; do
  chcon "$(ls -Z $D/$n.so | cut -d' ' -f1)" $m/$n.b.so 2>/dev/null
  mount -o bind $m/$n.b.so $D/$n.so || { log "mount $n fallito"; exit 0; }
done
log "librerie encoder Iris M502 attive"
X=/vendor/etc/media_codecs_kalama.xml; N=/dev/q5q_codecs_m502.$$.xml
# file sempre nuovo: mai scrivere su un file gia' montato sopra $X (lo si leggerebbe troncato)
[ "$(grep -c '</MediaCodecs>' $X)" = 1 ] || { log "elenco codec di partenza non valido: non tocco"; exit 0; }
grep -q 'c2.v4l2.avc.encoder' $X || exit 0
awk '
/<MediaCodec name="c2.v4l2.avc.encoder"/ {inb=1}
inb && /<Limit name="size"/ {sub(/max="[0-9]+x[0-9]+"/, "max=\"4096x4096\"")}
inb && /<Limit name="block-count"/ {next}
inb && /<Limit name="alignment"/ {sub(/value="[0-9]+x[0-9]+"/, "value=\"16x16\""); print; print "            <Limit name=\"block-count\" range=\"1-36864\" />"; next}
inb && /<\/MediaCodec>/ {inb=0}
{print}' $X > $N
if grep -q 'value="16x16"' $N && grep -q 'range="1-36864"' $N && grep -q '</MediaCodecs>' $N && [ $(wc -c < $N) -gt 10000 ]; then
  chmod 644 $N; chcon u:object_r:vendor_configs_file:s0 $N 2>/dev/null
  mount -o bind $N $X && log "AVC Iris: allineamento 16x16, fino a 4096x4096 (36864 macroblocchi)"
fi
exit 0
