package com.wow.mictv

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import com.wow.tv.local.LocalHttpServer
import com.wow.tv.local.LocalSignalHub
import com.wow.tv.mic.MicEngine
import com.wow.tv.mic.SignalClient
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.KeyPairGenerator
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * 只负责手机麦：
 *  - 明文 HTTP（默认 18081）承载 /ws/signal，给原生麦克风协议用；
 *  - 自签 HTTPS（默认 18443）承载同一个信令 + 网页麦页面（浏览器只在安全上下文里给麦克风权限）。
 *
 * 两个服务都挂在同一个 [LocalSignalHub] 上，电视自己是信令客户端（连本机 127.0.0.1），
 * 手机连进来后通过 WebRTC DataChannel 把 PCM 送到 [MicEngine]，混音后直接进电视输出。
 */
class PhoneMicServer(private val ctx: Context) {

    companion object {
        private const val TAG = "MicTV"
        const val HTTP_PORT = 18081
        const val WEB_PORT = 18443
        private const val KEY_ALIAS = "mictv_tls"
    }

    private val signal = LocalSignalHub()
    private val http = OkHttpClient()
    private var mic = newEngine()
    private var released = false

    private fun newEngine() = MicEngine(ctx, http, ctx.getSharedPreferences("mic", Context.MODE_PRIVATE))

    private val ws: (LocalHttpServer.WsConn, LocalHttpServer.HttpRequest) -> LocalHttpServer.WsListener? =
        { _, req -> if (req.path == "/ws/signal") signal.attach(req) else null }

    private val server = LocalHttpServer({ req -> serveStatic(req, false) }, ws)
    private val web = LocalHttpServer({ req -> serveStatic(req, true) }, ws, LocalHttpServer.Options(
        serverSocketFactory = { localTls().serverSocketFactory.createServerSocket() }
    ))

    val androidPort: Int get() = server.port.takeIf { server.isRunning && it > 0 } ?: 0
    val webPort: Int get() = web.port.takeIf { web.isRunning && it > 0 } ?: 0
    val engine: MicEngine get() = mic
    val httpRunning: Boolean get() = server.isRunning
    val webRunning: Boolean get() = web.isRunning

    /** 主线程调用；[release] 之后可以再次 [start]，端口不变，手机浏览器会自动重连。 */
    fun start(volume: Int, reverb: String) {
        if (released) {
            mic = newEngine()
            released = false
        }
        mic.applySettings(volume, reverb)
        try {
            val port = freePort(HTTP_PORT)
            server.start(port)
            Log.i(TAG, "麦克风信令 HTTP 已启动：$port")
        } catch (e: Exception) {
            Log.e(TAG, "麦克风信令启动失败", e)
            return
        }
        mic.start(SignalClient.urlFor("http://127.0.0.1:${server.port}", "mictv"))
        val webPort = freePort(WEB_PORT)
        if (!startWeb(webPort)) {
            // 证书可能是在旧版本/旧系统上生成的：删掉重签一次再试
            Log.w(TAG, "网页麦启动失败，重建证书后重试")
            runCatching {
                KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS)
            }
            startWeb(webPort)
        }
    }

    private fun startWeb(port: Int): Boolean = try {
        web.start(port)
        Log.i(TAG, "网页麦 HTTPS 已启动：${web.port}")
        true
    } catch (e: Exception) {
        Log.e(TAG, "网页麦 HTTPS 启动失败：$e")
        false
    }

    fun release() {
        if (released) return
        released = true
        runCatching { mic.release() }
        runCatching { server.stop() }
        runCatching { web.stop() }
    }

    // ---- 静态页面 ----

    private val mime = mapOf(
        "index.html" to "text/html; charset=utf-8",
        "mic.js" to "application/javascript; charset=utf-8",
        "pcm-worklet.js" to "application/javascript; charset=utf-8",
        "style.css" to "text/css; charset=utf-8",
        "icon.svg" to "image/svg+xml",
    )

    private fun serveStatic(req: LocalHttpServer.HttpRequest, isHttps: Boolean): LocalHttpServer.HttpResponse {
        if (req.method != "GET" && req.method != "HEAD") {
            return LocalHttpServer.HttpResponse(status = 405)
        }
        val name = when (val p = req.path) {
            "/", "/index.html", "/phone", "/phone/", "/phone/index.html" -> "index.html"
            "/favicon.ico" -> return LocalHttpServer.HttpResponse(status = 204)
            else -> p.removePrefix("/").removePrefix("phone/")
        }
        val type = mime[name] ?: return LocalHttpServer.HttpResponse(status = 404)
        val data = try {
            ctx.assets.open("phone/$name").use { it.readBytes() }
        } catch (e: Exception) {
            return LocalHttpServer.HttpResponse(status = 404)
        }
        // 页面从 http 打开时注入 https 端口，自动跳转（浏览器只给 https 页面麦克风权限）
        val body = if (name == "index.html") {
            val port = if (!isHttps) webPort else 0
            data.decodeToString().replace("__HTTPS_PORT__", if (port > 0) port.toString() else "")
                .encodeToByteArray()
        } else data
        // 每次都要拿最新版本，避免手机浏览器缓存旧页面
        return LocalHttpServer.HttpResponse.bytes(body, type, mapOf("Cache-Control" to "no-store"))
    }

    // ---- 自签证书（每台电视一份，放在 AndroidKeyStore 里） ----

    private fun localTls(): SSLContext {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keys.containsAlias(KEY_ALIAS)) {
            val spec = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                .build()
            KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply { initialize(spec) }.generateKeyPair()
        }
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        km.init(keys, null)
        return SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
    }

    // ---- 端口：首选端口被占就 +1 递增，界面上只显示真正绑定成功的那个 ----

    private fun freePort(preferred: Int): Int {
        for (p in preferred until preferred + 20) {
            try {
                ServerSocket().use { s ->
                    s.reuseAddress = true
                    s.bind(InetSocketAddress("0.0.0.0", p))
                }
                return p
            } catch (_: Exception) {
                // 换个端口再试
            }
        }
        return 0
    }
}
