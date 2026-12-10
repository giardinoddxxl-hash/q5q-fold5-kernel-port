#!/usr/bin/env python3
"""Q5Q M492: fa riconoscere il Galaxy Z Fold5 alle librerie Ritratto/Live focus Samsung.

Le librerie leggono ro.boot.em.model (SM-F946B) e ro.product.name (custom_q5q su questa ROM) e cercano
il prefisso in una tabella di modelli da 0x60 byte per voce (nome a +0, ID a +92). Sul port nessuna voce
combacia, l'ID resta 0 e libDualCamBokehCapture va in crash a ogni foto Ritratto. La voce "SC-55D"
(Fold5 docomo, ID 0x1011 come "q5q") viene rinominata "SM-F946": stesso ID, nessun'altra modifica.

Uso: patch_device_table.py originale.so uscita.so
Testato su libDualCamBokehCapture.camera.samsung.so, liblivefocus_capture_engine.so e
liblivefocus_preview_engine.so dell'immagine stock F946B.
"""
import struct
import sys

src, dst = sys.argv[1], sys.argv[2]
d = bytearray(open(src, "rb").read())
if d.count(b"SC-55D\0") != 1 or d.count(b"q5q\0") < 1:
    sys.exit("tabella modelli non trovata o ambigua: libreria diversa da quella attesa")
i, j = d.find(b"SC-55D\0"), d.find(b"q5q\0")
if (i - j) % 0x60 or struct.unpack_from("<I", d, i + 92)[0] != 0x1011:
    sys.exit("struttura della tabella diversa da quella attesa")
d[i:i + 8] = b"SM-F946\0"
open(dst, "wb").write(d)
print("ok: SC-55D -> SM-F946 (ID 0x1011)")
