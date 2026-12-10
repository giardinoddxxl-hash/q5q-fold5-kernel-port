import sys,re
import os
f=os.environ['PX17']+'/frameworks/base/packages/SystemUI/src/com/android/systemui/statusbar/pipeline/battery/ui/composable/UnifiedBattery.kt'
s=open(f).read()
a=s.index('    val q5qFlow: Float =')
b=s.index('    Canvas(modifier = modifier, contentDescription = contentDescription) {', a)
new='''    // Q5Q M489: le animazioni della batteria erano infinite (rememberInfiniteTransition) -> barra di stato
    // ridisegnata 120 volte al secondo per tutta la carica (~55% di una CPU in SystemUI + SurfaceFlinger + HWC,
    // calore che rallenta la ricarica). Ora: due passaggi quando si collega il cavo e due a ogni punto
    // percentuale guadagnato, poi l'icona resta ferma (zero frame).
    val q5qFlowA = androidx.compose.runtime.remember { androidx.compose.animation.core.Animatable(-1f) }
    androidx.compose.runtime.LaunchedEffect(q5qBypass, q5qTarget) {
        if (q5qBypass) {
            repeat(2) {
                q5qFlowA.snapTo(0f)
                q5qFlowA.animateTo(
                    1f,
                    androidx.compose.animation.core.tween(
                        durationMillis = 1400,
                        easing = androidx.compose.animation.core.LinearEasing,
                    ),
                )
            }
        }
        q5qFlowA.snapTo(-1f)
    }
    val q5qFlow: Float = q5qFlowA.value
    val q5qShineA = androidx.compose.runtime.remember { androidx.compose.animation.core.Animatable(-1f) }
    androidx.compose.runtime.LaunchedEffect(q5qCharging, q5qTarget) {
        if (q5qCharging) {
            repeat(2) {
                q5qShineA.snapTo(0f)
                q5qShineA.animateTo(
                    1f,
                    androidx.compose.animation.core.tween(
                        durationMillis = 1800,
                        easing = androidx.compose.animation.core.LinearEasing,
                    ),
                )
            }
        }
        q5qShineA.snapTo(-1f)
    }
    val q5qShine: Float = q5qShineA.value
'''
s=s[:a]+new+s[b:]
open(f,'w').write(s); print("PATCH_OK")
