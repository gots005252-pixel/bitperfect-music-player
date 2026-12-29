package jp.tokan.bitperfect

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** 選んだ Bluetooth 機器（車など）につながったら、前回の続きを自動で再生する（版191）。選んでいない機器では何もしない。 */
@SuppressLint("MissingPermission") // どの呼び出しも granted を確かめてから
object AutoResume {
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("auto_resume", Context.MODE_PRIVATE)
    fun devices(ctx: Context): Set<String> = prefs(ctx).getStringSet("devices", null) ?: emptySet()
    fun set(ctx: Context, address: String, on: Boolean) =
        prefs(ctx).edit().putStringSet("devices", if (on) devices(ctx) + address else devices(ctx) - address).apply()

    fun granted(ctx: Context) = Build.VERSION.SDK_INT < 31 || ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** 音の出力先の名前と照合する名前（機器の名前と、利用者が付けた別名）。 */
    fun names(d: BluetoothDevice): Array<String> = listOfNotNull(d.name, if (Build.VERSION.SDK_INT >= 30) d.alias else null).distinct().toTypedArray()

    /** 登録済みの音楽用の機器。 */
    fun bonded(ctx: Context): List<BluetoothDevice> = if (!granted(ctx)) emptyList() else
        runCatching { ctx.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty()
            .filter { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO }.sortedBy { it.name.orEmpty() } }.getOrDefault(emptyList())
}

/** Bluetooth 機器がつながったとき（アプリが動いていなくても OS から届く）。 */
class BtConnectReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        when (i.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {}
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> if (i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) != BluetoothProfile.STATE_CONNECTED) return
            else -> return
        }
        val chosen = AutoResume.devices(ctx)
        if (chosen.isEmpty() || !AutoResume.granted(ctx)) return
        @Suppress("DEPRECATION") val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
        if (d.address !in chosen) return
        DiagLog.init(ctx)
        PlaybackService.resumeOn(ctx, AutoResume.names(d))
    }
}

/** 機器ごとのオン・オフ。 */
@SuppressLint("MissingPermission")
@Composable
fun AutoResumeSheet() {
    val ctx = LocalContext.current
    var ok by remember { mutableStateOf(AutoResume.granted(ctx)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok = it }
    LaunchedEffect(Unit) { if (!ok && Build.VERSION.SDK_INT >= 31) ask.launch(Manifest.permission.BLUETOOTH_CONNECT) }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
        SheetTitle("Resume when connected")
        Text("Starts playing where you left off when the phone connects to a device you turn on here, such as your car.", Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!ok) SettingRow(Icons.Bluetooth, "Allow access to Bluetooth devices", tr("If nothing happens, allow “Nearby devices” in the app’s settings."),
            onClick = { if (Build.VERSION.SDK_INT >= 31) ask.launch(Manifest.permission.BLUETOOTH_CONNECT) }) { Chevron() }
        val list = remember(ok) { AutoResume.bonded(ctx) }
        if (ok && list.isEmpty()) Text("No paired audio devices.", Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
        list.forEach { d ->
            var on by remember(d.address) { mutableStateOf(d.address in AutoResume.devices(ctx)) }
            SwitchRow(Icons.Bluetooth, AutoResume.names(d).lastOrNull() ?: d.address, null, on) { on = it; AutoResume.set(ctx, d.address, it) }
        }
    }
}
