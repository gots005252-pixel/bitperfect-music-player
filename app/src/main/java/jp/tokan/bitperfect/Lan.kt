package jp.tokan.bitperfect

import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * 通信先の制限。
 * ・https（暗号化あり）：どこへでも可（ポッドキャストの配信など）
 * ・http（暗号化なし）：家庭内 LAN（DLNA）だけ。例外は、利用者が開いたポッドキャストの配信元ホスト
 *   （古い番組は http で配信していることがあるため。公開されている音声を受け取るだけで、こちらから個人情報は送らない）
 * 家庭内 LAN＝プライベート IPv4（10/8・172.16/12・192.168/16）、リンクローカル、IPv6 ユニークローカル、ループバック。
 * ※ 呼び出しは通信スレッドから（名前解決が起こりうるため）。
 */
object Lan {
    private val publicHttpHosts = ConcurrentHashMap.newKeySet<String>()

    fun isLocal(a: InetAddress): Boolean =
        a.isSiteLocalAddress || a.isLinkLocalAddress || a.isLoopbackAddress ||
            (a is Inet6Address && (a.address[0].toInt() and 0xFE) == 0xFC)

    /** ポッドキャストの配信元として http を許すホストを登録する。 */
    fun allowPublicHttp(url: String?) {
        val host = try { URI(url ?: return).host } catch (_: Exception) { null } ?: return
        publicHttpHosts += host.lowercase()
    }

    /** 許可されない通信先なら IOException。 */
    fun require(url: String) {
        // 「|」など URI では使えない文字を含む URL（Wikipedia の API など）もあるので、ゆるく読める URL で判定する
        val u = try { java.net.URL(url) } catch (e: Exception) {
            val scheme = url.substringBefore(':', "").lowercase()
            if (scheme.isNotEmpty() && scheme != "http") return // content:// などは端末内
            throw IOException("Invalid URL: $url")
        }
        if (u.protocol != "http") return // https は暗号化あり
        val host = u.host?.takeIf { it.isNotEmpty() } ?: throw IOException("URL has no host")
        if (host.lowercase() in publicHttpHosts) return
        val addrs = InetAddress.getAllByName(host)
        if (addrs.isEmpty() || !addrs.all(::isLocal)) throw IOException("Unencrypted connections are only allowed on the home network (blocked: $host)")
    }

    /**
     * Wi-Fi（または有線 LAN）の Network。VPN やモバイルデータが既定の通信路のときも、家の機器への通信をこちらに通すために使う。
     * Wi-Fi が「インターネットに接続されていません」だと Android はモバイルデータを既定にするので、これが無いと探索が届かない。
     */
    @Volatile var homeNetwork: android.net.Network? = null

    fun findHomeNetwork(ctx: android.content.Context): android.net.Network? {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        val n = cm.allNetworks.firstOrNull { n -> cm.getNetworkCapabilities(n)?.let {
            (it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) &&
                !it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) } == true }
        homeNetwork = n
        return n
    }

    /** 家の機器への HTTP 接続（Wi-Fi が分かっていればそちらを通す）。 */
    fun open(url: java.net.URL): java.net.URLConnection = homeNetwork?.let { n -> runCatching { n.openConnection(url) }.getOrNull() } ?: url.openConnection()
}

/** URL に入れる文字の変換。 */
internal fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
