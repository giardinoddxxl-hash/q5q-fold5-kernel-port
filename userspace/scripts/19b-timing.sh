#!/system/bin/sh
# Q5Q M490: tempi di SurfaceFlinger durante le animazioni (modo "early": tendina, aperture, rotazioni) a 120 Hz,
# su entrambi gli schermi. Prima: SurfaceFlinger 13 ms + app 11,5 ms = 24,5 ms (3 vsync) tra tocco e schermo nelle
# transizioni, contro 18 ms a riposo. Ora 9 ms + 10,5 ms = 19,5 ms: le animazioni seguono il dito senza il "ritardo
# elastico" e restano dentro il budget (la tendina disegna in 3-5 ms di GPU, 8-9 ms totali).
# Spegnere: touch /data/misc/q5q/timing490.off
[ -e /data/misc/q5q/timing490.off ] && exit 0
setprop debug.sf.early.sf.duration.120 9000000
setprop debug.sf.early.app.duration.120 10500000
echo "Q5Q-TIMING: animazioni 120 Hz a 9+10,5 ms" > /dev/kmsg
