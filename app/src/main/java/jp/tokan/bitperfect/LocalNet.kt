package jp.tokan.bitperfect

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * 同じ Wi-Fi 内の機器との通信（DLNA の検索・AV アンプへの送出・アプリ内の配信サーバー）の許可。
 * Android 17 から利用者の許可（「付近のデバイス」）が必要。それより前の OS では不要（常に許可扱い）。
 */
object LocalNet {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

    fun needsRequest(): Boolean = Build.VERSION.SDK_INT >= 37

    fun granted(ctx: Context): Boolean =
        !needsRequest() || ctx.applicationInfo.targetSdkVersion < 37 || // 対象 OS を 36 としているアプリには求められない（版191）
        ctx.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
}
