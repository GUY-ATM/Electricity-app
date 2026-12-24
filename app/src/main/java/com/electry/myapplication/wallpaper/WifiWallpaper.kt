package com.electry.myapplication.wallpaper

import android.content.Context
import android.net.*
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import com.electry.myapplication.ble.BleManager
import com.electry.myapplication.ble.BleProtocol
import kotlinx.coroutines.*
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

internal object WifiWallpaper {
    suspend fun send(ctx: Context, pkg: WallpaperPackage, stage: (String)->Unit, progress: (Float)->Unit): WallpaperUploadResult {
        fun fail(reason:String) = WallpaperUploadResult(false, reason)
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return fail("无法使用网络服务")
        if (ctx.getSystemService(WifiManager::class.java)?.isWifiEnabled != true) return fail("请先打开手机 Wi-Fi，再点上传")
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
        val token = key.substring(32)
        val ready = CompletableDeferred<Network?>()
        val active = AtomicReference<Socket?>()
        val callback = object: ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network:Network) { ready.complete(network) }
            override fun onUnavailable() { ready.complete(null) }
            override fun onLost(network:Network) { runCatching { active.get()?.close() } }
        }
        var registered = false
        var writing = false
        var awaitingCommit = false
        try {
            stage("正在通过蓝牙开启小e热点")
            val info = BleManager.requestWallpaperAp(key)?.split(':')
                ?: return fail("未能开启热点，请检查固件和蓝牙，或改用蓝牙上传")
            if (info.size!=3 || !info[1].matches(Regex("XiaoE-[0-9A-F]{6}")) || !InetAddresses.isNumericAddress(info[2])) return fail("热点信息异常")
            val ip = InetAddresses.parseNumericAddress(info[2])
            if (!ip.isSiteLocalAddress) return fail("热点地址无效")
            val spec = WifiNetworkSpecifier.Builder().setSsid(info[1]).setWpa2Passphrase(key.take(32)).build()
            val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(spec).build()
            stage("正在连接 ${info[1]}，请允许系统连接")
            cm.requestNetwork(req,callback,60000)
            registered = true
            val network = withTimeoutOrNull(65000L) { ready.await() } ?: return fail("连接被取消或超时，原壁纸未改动，可改用蓝牙")
            stage("热点已连接，正在确认设备")
            withContext(Dispatchers.IO) {
                val socket=network.socketFactory.createSocket()
                active.set(socket)
                // Close the socket on cancellation, including a blocked write.
                val closer=launch(Dispatchers.IO,start=CoroutineStart.UNDISPATCHED) {
                    try { delay(540000) } finally { runCatching { socket.close() } }
                }
                try {
                    socket.use { s ->
                        // Bound the unsent tail: a successful write only means queued locally.
                        s.sendBufferSize=64*1024
                        s.tcpNoDelay=true
                        s.soTimeout=15000
                        s.connect(InetSocketAddress(ip,47321),8000)
                        val out=s.getOutputStream(); val input=s.getInputStream()
                        val bytes=pkg.bytes
                        ensureActive(); writing=true
                        out.write(token.toByteArray(Charsets.US_ASCII)); out.write(bytes,0,32)
                        check(input.read()==1)
                        stage("正在发送壁纸")
                        var pos=32
                        while (pos<bytes.size) {
                            ensureActive()
                            val n=minOf(32768,bytes.size-pos)
                            out.write(bytes,pos,n); pos+=n
                            progress((pos.toFloat()/bytes.size).coerceAtMost(.99f))
                        }
                        stage("等待小e写入和校验")
                        awaitingCommit=true
                        s.soTimeout=90000
                        when (input.read()) {
                            2 -> Unit
                            0 -> error("device rejected wallpaper")
                            else -> throw java.io.EOFException()
                        }
                    }
                } finally { closer.cancel();active.set(null) }
            }
            progress(1f)
            BleManager.sendDisplay(if(pkg.animated) BleProtocol.DISP_ANIM else BleProtocol.DISP_STATIC)
            return WallpaperUploadResult(true,"Wi-Fi 上传成功")
        } catch (e:CancellationException) { throw e }
        catch (e:SecurityException) { return fail("请允许附近设备和本地网络访问，或选择蓝牙") }
        catch (e:java.net.SocketTimeoutException) { return fail(when {
            awaitingCommit -> "等待小e写入和校验超时，结果未确认"
            writing -> "设备未确认上传请求，请检查串口日志"
            else -> "连接小e热点超时"
        }) }
        catch (e:Exception) { return fail(if(writing) "传输中断或校验未确认，请检查设备并重新上传" else "无法连接小e热点，请检查 Wi-Fi 或选择蓝牙") }
        finally {
            if (registered) runCatching { cm.unregisterNetworkCallback(callback) }
            runCatching { BleManager.sendCommand("wp_close",token) }
        }
    }
}
