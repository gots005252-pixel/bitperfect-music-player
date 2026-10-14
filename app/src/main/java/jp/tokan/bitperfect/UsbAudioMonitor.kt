package jp.tokan.bitperfect

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * USB オーディオ出力の接続・切断を AudioDeviceCallback で監視する。
 * フレームワーク経由の再生なので UsbManager のアクセス許可は使わない。
 */
class UsbAudioMonitor(
    private val audioManager: AudioManager,
    private val onChanged: (AudioDeviceInfo?) -> Unit,
) {
    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = notifyCurrent()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = notifyCurrent()
    }

    fun start() {
        audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        notifyCurrent()
    }

    fun stop() = audioManager.unregisterAudioDeviceCallback(callback)

    /** 再生に使う出力機器。USB DAC を最優先し、次に有線ヘッドホン、なければ Bluetooth（音楽用の A2DP / LE Audio）。スマホのスピーカーは選ばない。 */
    fun currentOutput(): AudioDeviceInfo? {
        val outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outs.firstOrNull { isUsb(it) } ?: outs.firstOrNull { isWired(it) } ?: outs.firstOrNull { isBluetooth(it) }
    }

    private fun notifyCurrent() = onChanged(currentOutput())

    companion object {
        fun isUsb(d: AudioDeviceInfo) = d.type == AudioDeviceInfo.TYPE_USB_DEVICE || d.type == AudioDeviceInfo.TYPE_USB_HEADSET

        fun isWired(d: AudioDeviceInfo) = d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET

        // SCO（通話用・低音質）は除く
        fun isBluetooth(d: AudioDeviceInfo) = d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            d.type == AudioDeviceInfo.TYPE_BLE_HEADSET || d.type == AudioDeviceInfo.TYPE_BLE_SPEAKER

        fun describe(d: AudioDeviceInfo): String {
            val type = when (d.type) {
                AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
                AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headphones"
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
                AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE Audio (headset)"
                AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE Audio (speaker)"
                else -> "type=${d.type}"
            }
            val rates = d.sampleRates.takeIf { it.isNotEmpty() }?.joinToString() ?: "any (not reported)"
            val enc = d.encodings.takeIf { it.isNotEmpty() }
                ?.joinToString { encodingName(it) } ?: "not reported"
            val ch = d.channelCounts.takeIf { it.isNotEmpty() }?.joinToString() ?: "not reported"
            return "${d.productName} ($type, id=${d.id})\nSample rates: $rates\nFormats: $enc\nChannels: $ch"
        }
    }
}
