package jp.tokan.bitperfect

import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/**
 * 通信先を家庭内 LAN に限る（DLNA は暗号化なしの http なので、インターネット側へは一切つながない）。
 * 許可：プライベート IPv4（10/8・172.16/12・192.168/16）、リンクローカル（169.254/16・fe80::/10）、
 * IPv6 のユニークローカル（fc00::/7）、ループバック。名前で指定された場合は解決した全アドレスがこの範囲であること。
 * ※ 呼び出しは通信スレッドから（名前解決が起こりうるため）。
 */
object Lan {
    fun isLocal(a: InetAddress): Boolean =
        a.isSiteLocalAddress || a.isLinkLocalAddress || a.isLoopbackAddress ||
            (a is Inet6Address && (a.address[0].toInt() and 0xFE) == 0xFC)

    /** LAN 外なら IOException。 */
    fun require(url: String) {
        val u = try { URI(url) } catch (e: Exception) { throw IOException("URL が不正です: $url") }
        if (u.scheme != "http" && u.scheme != "https") return // content:// などの端末内は対象外
        val host = u.host ?: throw IOException("URL にホストがありません")
        val addrs = InetAddress.getAllByName(host)
        if (addrs.isEmpty() || !addrs.all(::isLocal)) throw IOException("家庭内 LAN 以外（$host）へは接続しません")
    }
}
