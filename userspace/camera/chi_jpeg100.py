#!/usr/bin/env python3
"""Q5Q M491: qualita' JPEG massima nell'override CHI Samsung (com.qti.chi.override.so).

Nel ramo che scrive ANDROID_JPEG_QUALITY nei metadati della richiesta la qualita' era fissa a 85
(mov w7, #0x55) e il ramo era saltato quando un flag globale era 0 (cbz w6). La patch mette 100 e
toglie il salto. Gli offset valgono solo per la build che abbiamo sul telefono (sha256 iniziale c14b4bd9...):
lo script controlla le istruzioni prima di scrivere.

Uso: chi_jpeg100.py originale.so uscita.so
Effetto misurato: file JPEG 4000x3000 da circa 3,4 MB a circa 6,0 MB a parita' di scena.
"""
import struct
import sys

MOV_W7_85, MOV_W7_100, NOP = 0x52800AA7, 0x52800C87, 0xD503201F
OFF_MOV, OFF_CBZ = 0x4AECC8, 0x4AECC0

src, dst = sys.argv[1], sys.argv[2]
d = bytearray(open(src, "rb").read())
if struct.unpack_from("<I", d, OFF_MOV)[0] != MOV_W7_85 or (struct.unpack_from("<I", d, OFF_CBZ)[0] & 0xFF00001F) != 0x34000006:
    sys.exit("istruzioni attese non trovate: build diversa")
struct.pack_into("<I", d, OFF_MOV, MOV_W7_100)
struct.pack_into("<I", d, OFF_CBZ, NOP)
open(dst, "wb").write(d)
print("ok: JPEG quality 100")
