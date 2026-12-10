# M502 – encoder hardware Iris (kernel 6.18, SM8550)

## Problemi trovati
1. **QBUF rifiutato** (`EINVAL`): il HAL dichiarava `w*h*1.5`, il driver iris 6.18 richiede `sizeimage`
   (stride 128, righe 32, totale allineato a 4 KiB). Correzione in `V4L2Encoder.cpp`: lunghezza = dimensione
   reale del dmabuf, bytesused >= sizeimage.
2. **Uscita vuota con larghezze non multiple di 16**: il driver calcola gli offset di ritaglio dal formato
   allineato a 128/32 (non a 16 come il driver Qualcomm); il firmware restituisce buffer vuoti.
   Ripiego senza riavvio: elenco codec AVC con allineamento 16x16 (le app scelgono misure valide).
   La correzione vera e' nel kernel (`iris_hfi_gen2_set_crop_offsets` / `set_bitstream_resolution`).
3. **Lentezza**: solo 2 fotogrammi in volo, il firmware li restituisce dopo ~120 ms -> 6 in volo
   (`VideoEncoder.h`): 1080p da ~10 fps a oltre 40 fps.

## Non risolto
- Ingresso da superficie EGL delle app: il GPU disegna RGBA a tessere (Adreno), il FormatConverter
  lo legge lineare -> immagine a strisce. SurfaceFlinger (registrazione schermo) scrive lineare: ok.
  Aggiungere CPU_READ_* all'uso di ingresso rompe l'allocazione (-22). La Galleria resta sul software.
- HEVC hardware: funziona solo per alcune misure (1080p orizzontale); 4K perde fotogrammi.
