#!/system/bin/sh
N=/sys/bus/platform/devices/qcom,slim-ngd.1/power
apri() { dmesg -c >/dev/null; ( exec 3>/dev/snd/pcmC0D42p ) 2>/dev/null; sleep 0.3
  if dmesg | grep -q "failed to get slimbus logical address"; then echo "  $1: LA RIFIUTATO"; else dmesg | grep -q "btfm_slim_hw_init" && echo "  $1: LA OK" || echo "  $1: (nessun hw_init)"; fi; }
echo "NGD: $(cat $N/runtime_status)"
apri "A in pausa, richiesta diretta"
echo on > $N/control; sleep 3; echo "NGD: $(cat $N/runtime_status)"
apri "B svegliato da 3 s"
sleep 10; apri "C svegliato da 13 s"
echo auto > $N/control; sleep 3; echo "NGD: $(cat $N/runtime_status)"
