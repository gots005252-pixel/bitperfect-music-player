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
    /** いま使っている機器（つながっている間は、同じ種類の別の機器へ勝手に乗り換えない）。 */
    private val inUse: () -> AudioDeviceInfo? = { null },
) {
    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            DiagLog.add("device", "added: " + addedDevices.joinToString { short(it) } + " · outputs now: " + outputsText())
            notifyCurrent()
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            DiagLog.add("device", "removed: " + removedDevices.joinToString { short(it) } + " · outputs now: " + outputsText())
            notifyCurrent()
        }
    }

    fun outputsText(): String = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).joinToString { short(it) }

    fun start() {
        audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        notifyCurrent()
    }

    fun stop() = audioManager.unregisterAudioDeviceCallback(callback)

    /** 再生に使う出力機器。USB DAC を最優先し、次に有線ヘッドホン、なければ Bluetooth（音楽用の A2DP / LE Audio）。スマホのスピーカーは選ばない。 */
    /** 画面で選んだ Bluetooth 機器の名前（null＝自動。USB DAC があってもこちらを使う）。 */
    @Volatile var chosenBluetooth: String? = null

    /** つながっている Bluetooth の音楽用出力（名前の重複は除く）。 */
    fun bluetoothOutputs(): List<String> = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .filter { isBluetooth(it) }.map { it.productName.toString() }.filter { it.isNotBlank() }.distinct()

    /** 出力先を選び直して知らせる。 */
    fun refresh() = notifyCurrent()

    fun currentOutput(): AudioDeviceInfo? {
        val outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        chosenBluetooth?.let { n -> outs.filter { isBluetooth(it) && it.productName.toString() == n }
            .let { l -> l.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP } ?: l.firstOrNull() }?.let { return it } }
        val best = outs.firstOrNull { isUsb(it) } ?: outs.firstOrNull { isWired(it) } ?: outs.firstOrNull { isBluetooth(it) }
        // 使っている機器がまだあり、それより上の種類（USB > 有線 > Bluetooth）が新たに来ていなければ、そのまま使い続ける。
        // （Bluetooth の機器が 2 つ見えるとき・一覧の順番が変わったときに、別の機器と見なして止めてしまっていた）
        val cur = inUse()?.let { u -> outs.firstOrNull { it.id == u.id } }
        return if (cur != null && best != null && rank(best) >= rank(cur)) cur else best
    }

    private fun notifyCurrent() = onChanged(currentOutput())

    companion object {
        fun rank(d: AudioDeviceInfo) = when { isUsb(d) -> 0; isWired(d) -> 1; isBluetooth(d) -> 2; else -> 3 }

        /** 同じ機器か（Bluetooth は接続し直すと番号が変わるので、名前と種類で見る）。 */
        fun same(a: AudioDeviceInfo, b: AudioDeviceInfo) = a.id == b.id ||
            rank(a) == rank(b) && a.productName.toString() == b.productName.toString() &&
            addr(a).let { x -> val y = addr(b); x.isEmpty() || y.isEmpty() || x == y }

        private fun addr(d: AudioDeviceInfo): String = if (android.os.Build.VERSION.SDK_INT >= 28) d.address.orEmpty() else ""

        fun short(d: AudioDeviceInfo) = "${d.productName}(${typeName(d.type)}#${d.id})"

        fun typeName(t: Int) = when (t) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "A2DP"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "SCO(call)"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "LE-headset"
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> "LE-speaker"
            AudioDeviceInfo.TYPE_BLE_BROADCAST -> "LE-broadcast"
            AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB-headset"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired-headset"
            AudioDeviceInfo.TYPE_HDMI -> "HDMI"
            AudioDeviceInfo.TYPE_TELEPHONY -> "telephony"
            24 -> "speaker-safe"
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "mic(in)"
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "submix"
            28 -> "echo-ref(in)"
            else -> "type$t"
        }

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
