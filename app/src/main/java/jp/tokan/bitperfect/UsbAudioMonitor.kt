package jp.tokan.bitperfect

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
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

    fun currentUsbOutput(): AudioDeviceInfo? =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }

    private fun notifyCurrent() = onChanged(currentUsbOutput())

    companion object {
        fun describe(d: AudioDeviceInfo): String {
            val type = when (d.type) {
                AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
                AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
                else -> "type=${d.type}"
            }
            val rates = d.sampleRates.takeIf { it.isNotEmpty() }?.joinToString() ?: "任意(報告なし)"
            val enc = d.encodings.takeIf { it.isNotEmpty() }
                ?.joinToString { encodingName(it) } ?: "報告なし"
            val ch = d.channelCounts.takeIf { it.isNotEmpty() }?.joinToString() ?: "報告なし"
            return "${d.productName}（$type, id=${d.id}）\n対応レート: $rates\n対応形式: $enc\n対応ch数: $ch"
        }

        fun encodingName(e: Int): String = when (e) {
            AudioFormat.ENCODING_PCM_8BIT -> "PCM 8bit"
            AudioFormat.ENCODING_PCM_16BIT -> "PCM 16bit"
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM 24bit(packed)"
            AudioFormat.ENCODING_PCM_32BIT -> "PCM 32bit整数"
            AudioFormat.ENCODING_PCM_FLOAT -> "PCM float"
            else -> "encoding=$e"
        }

        fun describeFormat(f: AudioFormat): String {
            val ch = when (f.channelMask) {
                AudioFormat.CHANNEL_OUT_MONO -> "モノラル"
                AudioFormat.CHANNEL_OUT_STEREO -> "ステレオ"
                else -> "mask=0x${Integer.toHexString(f.channelMask)}"
            }
            return "${encodingName(f.encoding)} / ${f.sampleRate} Hz / $ch"
        }
    }
}
