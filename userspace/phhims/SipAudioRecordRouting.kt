//SPDX-License-Identifier: GPL-2.0
package me.phh.sip

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.telephony.Rlog

object SipAudioRecordRouting {
    private fun inputTypeFor(outputType: Int?): Int = when (outputType) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        AudioDeviceInfo.TYPE_BLE_HEADSET -> AudioDeviceInfo.TYPE_BLE_HEADSET
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> AudioDeviceInfo.TYPE_WIRED_HEADSET
        AudioDeviceInfo.TYPE_USB_HEADSET -> AudioDeviceInfo.TYPE_USB_HEADSET
        else -> AudioDeviceInfo.TYPE_BUILTIN_MIC
    }

    /** Q5Q M501: microfono scelto secondo il dispositivo della chiamata (BT, cuffie, telefono). */
    private fun pin(logTag: String, audioManager: AudioManager, audioRecord: AudioRecord, comm: AudioDeviceInfo?) {
        SipEchoGate.forRoute(comm?.type)
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val want = inputTypeFor(comm?.type)
        val dev = inputs.firstOrNull { it.type == want && (comm == null || want == AudioDeviceInfo.TYPE_BUILTIN_MIC || it.address == comm.address) }
            ?: inputs.firstOrNull { it.type == want }
            ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        if (dev != null) {
            // Il microfono del telefono resta fissato (evita il percorso PCM del baseband muto per l'IMS software).
            audioRecord.preferredDevice = dev
            Rlog.d(logTag, "AudioRecord preferredDevice: type=${dev.type} id=${dev.id} name=${dev.productName} call=${comm?.type}")
        } else {
            Rlog.w(logTag, "AudioRecord: nessun microfono adatto, instradamento predefinito")
        }
    }

    fun pinBuiltinMic(
        logTag: String,
        context: Context,
        audioRecord: AudioRecord,
    ): AudioManager {
        val audioManager = context.getSystemService(AudioManager::class.java)
        pin(logTag, audioManager, audioRecord, audioManager.communicationDevice)
        // Cambio di dispositivo durante la chiamata (cuffie BT collegate/scollegate, vivavoce...)
        val listener = object : AudioManager.OnCommunicationDeviceChangedListener {
            override fun onCommunicationDeviceChanged(device: AudioDeviceInfo?) {
                if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                    try { audioManager.removeOnCommunicationDeviceChangedListener(this) } catch (_: Throwable) {}
                    return
                }
                try { pin(logTag, audioManager, audioRecord, device) } catch (t: Throwable) {
                    Rlog.w(logTag, "AudioRecord re-pin failed", t)
                    try { audioManager.removeOnCommunicationDeviceChangedListener(this) } catch (_: Throwable) {}
                }
            }
        }
        try { audioManager.addOnCommunicationDeviceChangedListener(context.mainExecutor, listener) } catch (t: Throwable) {
            Rlog.w(logTag, "listener dispositivo di chiamata non registrato", t)
        }
        return audioManager
    }
}
