package com.electry.myapplication.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import com.sukisu.ultra.ui.component.material.SegmentedDropdownItem
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Wifi
import com.electry.myapplication.wallpaper.*
import kotlinx.coroutines.CompletableDeferred

internal class WallpaperTransfer(val ctx:Context, val permission:suspend ()->Boolean) {
    private val prefs=ctx.getSharedPreferences("wallpaper_transfer",Context.MODE_PRIVATE)
    var wifi by mutableStateOf(prefs.getBoolean("wifi",true))
    var status by mutableStateOf("")
    // Wi-Fi progress is local to this transfer. Never overwrite BLE's device acknowledgements.
    var wifiProgress by mutableStateOf<com.electry.myapplication.ble.WpProgress?>(null)
        private set
    @Composable fun Selector(locked:Boolean) {
        SegmentedDropdownItem(icon=Icons.Rounded.Wifi,enabled=!locked,title="传输方式",summary=if(locked && status.isNotBlank()) status else "Wi-Fi 直传通过蓝牙开启临时热点",
            items=listOf("Wi-Fi 直传","蓝牙"),selectedIndex=if(wifi) 0 else 1,onItemSelected={
                if(!locked) { wifi=it==0; prefs.edit().putBoolean("wifi",wifi).apply() }
            })
    }
    suspend fun send(pkg:WallpaperPackage,stage:(String)->Unit={},progress:(Float)->Unit={}):WallpaperUploadResult {
        val useWifi=wifi
        val total=pkg.bytes.size
        fun report(f:Float) {
            if(useWifi) {
                val sent=(f.coerceIn(0f,1f)*total+0.5).toInt().coerceIn(0,total)
                wifiProgress=com.electry.myapplication.ble.WpProgress("rx",sent,total)
            }
            progress(f)
        }
        status="正在检查设备"
        if(useWifi) report(0f)
        try {
            if(useWifi && !permission()) return WallpaperUploadResult(false,"需要附近设备或本地网络权限，可改用蓝牙上传")
            return WallpaperUploader.upload(pkg,pkg.animated,::report,if(useWifi) ctx else null) { status=it;stage(it) }
        } finally { status="";wifiProgress=null }
    }
}

@Composable internal fun rememberWallpaperTransfer():WallpaperTransfer {
    val ctx=LocalContext.current.applicationContext
    var pending by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    val launcher=rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        pending?.complete(grants.isNotEmpty() && grants.values.all { it })
    }
    return remember(ctx) { WallpaperTransfer(ctx) {
        val required=buildList {
            add(android.Manifest.permission.NEARBY_WIFI_DEVICES)
            if(Build.VERSION.SDK_INT>=37) add("android.permission.ACCESS_LOCAL_NETWORK")
        }.filter { ctx.checkSelfPermission(it)!=PackageManager.PERMISSION_GRANTED }
        if(required.isEmpty()) true else {
            val result=CompletableDeferred<Boolean>();pending=result
            try { launcher.launch(required.toTypedArray());result.await() } finally {pending=null}
        }
    } }
}
