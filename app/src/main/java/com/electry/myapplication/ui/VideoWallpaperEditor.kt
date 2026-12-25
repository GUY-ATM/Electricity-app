@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
package com.electry.myapplication.ui

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Animation
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.electry.myapplication.ui.component.LocalBottomBarInset
import com.electry.myapplication.wallpaper.*
import com.sukisu.ultra.ui.component.material.*
import kotlinx.coroutines.*
import kotlin.math.roundToInt

private fun videoQuality(q:Int)=if(q==VideoPack.LOSSLESS) "RGB565 无损" else "JPEG Q$q"
private fun time(ms:Int)="%02d:%02d.%02d".format(ms/60000,ms/1000%60,ms/10%100)

@Composable
internal fun VideoWallpaperEditor(src:VideoSource,connected:Boolean,transfer:WallpaperTransfer,close:()->Unit,pick:()->Unit,refresh:suspend ()->Unit) {
    val ctx=LocalContext.current
    val scope=rememberCoroutineScope()
    var edit by remember { mutableStateOf(VideoEdit(src)) }
    var output by remember { mutableStateOf<VideoResult?>(null) }
    var detected by remember(connected) { mutableStateOf<VideoPack.Caps?>(null) }
    // Preview always uses the original URI, independently of the encoded package.
    var work by remember { mutableStateOf<Job?>(null) }
    var sending by remember { mutableStateOf(false) }
    var percent by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("") }
    var seek by remember { mutableIntStateOf(0) }
    val locked=work!=null || sending
    fun exit() { if(!sending) { work?.cancel();close() } }
    BackHandler { exit() }
    fun change(e:VideoEdit) {
        if(locked || edit==e) return
        edit=e;output=null;status="";percent=0
    }
    fun build() {
        val snapshot=edit
        percent=0;status="正在准备视频"
        work=scope.launch(start=CoroutineStart.LAZY) {
            try {
                val caps=if(connected) {
                    status="正在确认小e的播放能力"
                    VideoPack.capabilities(com.electry.myapplication.ble.BleManager.videoWallpaperCaps())
                        ?: error("未能确认设备能力，请重试或断开后离线生成 JPEG")
                } else VideoPack.offline
                detected=caps
                val result=VideoWallpaper.encode(ctx,snapshot,caps) { p,f,q ->
                    percent=p;status=if(f==0) "正在抽样分析画面 · $p%" else "正在生成 · $f FPS · ${videoQuality(q)} · $p%"
                }
                ensureActive();output=result;status="壁纸已生成"
            } catch (ex:CancellationException) {status="已取消生成";throw ex}
            catch(ex:Exception) { status=ex.message ?: "视频处理失败，请检查编码" }
            finally { work=null }
        }
        work?.start()
    }
    fun upload(result:VideoResult) {
        sending=true;percent=0;status="正在检查设备支持情况"
        scope.launch {
            try {
                val r=transfer.send(result.pkg,stage={status=it}) { percent=(it*100).roundToInt();status="正在上传 · $percent%" }
                status=r.message
                if(r.ok) {
                    WallpaperHistory.record(ctx,result.pkg,edit.transform,src.name,null,src.width,src.height,
                        edit.to-edit.from,result.pkg.fps,origin=edit.originCover(ctx),landscape=edit.wide,
                        videoUri=src.uri.toString(),clipStartMs=edit.from)
                    refresh();status="上传成功，已保存到最近上传"
                }
            } catch(ex:CancellationException) {throw ex}
            catch(ex:Exception) {status=ex.message ?: "上传或记录失败"}
            finally {sending=false}
        }
    }
    val current by rememberUpdatedState(edit)
    val full=edit.rates.firstOrNull()
    val limit=detected?.bytes ?: VideoPack.LIMIT
    val capacity="%.2f MiB".format(limit/1048576.0)
    val result=output
    val scroll=rememberScrollState()
    ExpressiveScaffold(topBar={
        TopAppBar(title={Text(src.name,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleMedium)},
            navigationIcon={TopBarBackButton(onClick={exit()})},colors=expressiveTopAppBarColors())
    }) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).verticalScroll(scroll).padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Box(Modifier.fillMaxWidth().heightIn(max=320.dp),contentAlignment=Alignment.Center) {
                val frame=Modifier.aspectRatio(edit.width.toFloat()/edit.height,matchHeightConstraintsFirst=!edit.wide)
                    .clip(RoundedCornerShape(16.dp)).background(Color.Black)
                VideoView(edit,seek,frame.pointerInput(locked) {
                    if(!locked) detectTransformGestures { _,pan,z,_ ->
                        val e=current;change(e.move(pan.x*e.width/size.width,pan.y*e.height/size.height,z))
                    }
                }) { status="预览失败，请确认手机支持此视频编码" }
            }
            TonalCard {
                Column(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=8.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Text("截取片段  ·  ${time(edit.to-edit.from)}",Modifier.weight(1f))
                        TextButton(enabled=!locked,onClick={change(edit.copy(from=0,to=src.ms));seek=0}) {Text("完整视频")}
                    }
                    Box(contentAlignment=Alignment.Center) {
                        VideoStrip(src,work==null)
                        RangeSlider(value=edit.from.toFloat()..edit.to.toFloat(),valueRange=0f..src.ms.toFloat(),enabled=!locked,
                            onValueChange={range ->
                                val start=range.start.roundToInt();val end=range.endInclusive.roundToInt()
                                if(end-start>=minOf(250,src.ms)) {
                                    seek=if(start!=edit.from) start else (end-34).coerceAtLeast(start)
                                    change(edit.copy(from=start,to=end))
                                }
                            },onValueChangeFinished={seek=edit.from})
                    }
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {Text(time(edit.from));Text(time(edit.to))}
                }
            }
            val rates=listOf(0,8,10,12,15,20,24,25,30).filter { src.fps<=0 || it<=src.fps.roundToInt() }
            val qualities=listOf(0,60,75,85,90,95,98,VideoPack.LOSSLESS)
            SegmentedColumn(content=listOf<@Composable ()->Unit>(
                { transfer.Selector(locked) },
                { SegmentedDropdownItem(icon=Icons.Rounded.Animation,title="显示方向",summary="按设备摆放方向选择",items=listOf("竖屏","横屏"),selectedIndex=if(edit.wide) 1 else 0,onItemSelected={change(edit.copy(wide=it==1,transform=WallpaperTransform.Default))}) },
                { SegmentedDropdownItem(icon=Icons.Rounded.HighQuality,title="视频画质",summary="连接新版小e后，短片优先无损；长片抽样选画质",items=listOf("自动","省空间 · Q60","标准 · Q75","高清 · Q85","极清 · Q90","超清 · Q95","原画 · Q98","无损 · RGB565"),selectedIndex=qualities.indexOf(edit.quality),onItemSelected={change(edit.copy(quality=qualities[it]))}) },
                { SegmentedDropdownItem(icon=Icons.Rounded.Animation,title="播放帧率",summary="自动优先保留完整时长",items=rates.map {if(it==0) "自动" else "$it FPS"},selectedIndex=rates.indexOf(edit.rate),onItemSelected={change(edit.copy(rate=rates[it]))}) }
            ))
            TonalCard {
                Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    val p=result?.pkg
                    Text(when { p!=null -> "${p.frames} 帧 · ${p.fps} FPS · ${videoQuality(result.quality)}"
                        full==null -> "超过 2048 帧，请缩短片段或降低帧率"
                        edit.rate==0 -> if(connected) "生成时按设备能力和片段选帧率" else "离线生成 JPEG · 最高 24 FPS"
                        else -> "预计 ${VideoPack.count(edit.to-edit.from,full)} 帧 · $full FPS" })
                    Text(if(p==null) "上限 $capacity · 25/30 FPS 仅限无损短片" else if(transfer.wifi) "%.2f / $capacity · Wi-Fi 直传".format(p.sizeKb/1024) else "%.2f / $capacity · 预计上传 %.0f 秒".format(p.sizeKb/1024,p.secondsAt(51200)),style=MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(progress={if(locked) percent/100f else (p?.sizeKb?:0f)/(limit/1024f)},modifier=Modifier.fillMaxWidth())
                    Text(status.ifEmpty {if(!connected) "可离线生成，上传前请连接小e" else "上传将替换设备上的原壁纸"},minLines=2,maxLines=2,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
                    OutlinedButton(modifier=Modifier.fillMaxWidth(),enabled=!sending && full!=null,onClick={ if(work!=null) work?.cancel() else build() }) {Text(if(work!=null) "取消生成" else "生成壁纸")}
                    Button(modifier=Modifier.fillMaxWidth(),enabled=connected && !locked && result!=null,onClick={result?.let {upload(it)}}) {Text(if(sending) "上传中 $percent%" else "上传到设备")}
                }
            }
            TextButton(onClick=pick,enabled=!locked,modifier=Modifier.fillMaxWidth()) { Text("换素材") }
            Spacer(Modifier.height(LocalBottomBarInset.current+16.dp))
        }
    }
}

@Composable
private fun VideoStrip(src:VideoSource,enabled:Boolean) {
    val ctx=LocalContext.current
    val frames=remember(src){mutableStateListOf<Bitmap>()}
    LaunchedEffect(src,enabled) {
        if(!enabled || frames.size==10) return@LaunchedEffect
        try {
            withContext(Dispatchers.IO) {
                MediaMetadataRetriever().use { m ->
                    m.setDataSource(ctx,src.uri)
                    for(i in frames.size until 10) {
                        ensureActive()
                        val b=m.getScaledFrameAtTime((2*i+1)*src.ms.toLong()*50,MediaMetadataRetriever.OPTION_CLOSEST,112,96) ?: break
                        withContext(Dispatchers.Main) {frames.add(b)}
                    }
                }
            }
        } catch(ex:CancellationException){throw ex} catch(_:Exception) { /* slider remains usable */ }
    }
    Row(Modifier.fillMaxWidth().height(46.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
        repeat(10) { i -> val b=frames.getOrNull(i);val m=Modifier.weight(1f).fillMaxHeight()
            if(b==null) Spacer(m) else Image(b.asImageBitmap(),null,m,contentScale=ContentScale.Crop) }
    }
}

// Only the expanded card plays. Do not restart on progress or usedAt changes.
@Composable
internal fun HistoryVideo(entry: WallpaperHistoryEntry) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var fallback by remember { mutableStateOf(entry.videoUri == null) }
    var clip by remember { mutableStateOf<VideoEdit?>(null) }
    var cached by remember { mutableStateOf<WallpaperPackage?>(null) }
    LaunchedEffect(fallback) {
        if (fallback) {
            cached = WallpaperHistory.loadPackage(ctx, entry)
        } else {
            try {
                val src = withContext(Dispatchers.IO) { VideoSource.open(ctx, android.net.Uri.parse(entry.videoUri)) }
                val start = entry.clipStartMs
                val end = start + entry.durationMs
                require(start in 0 until end && end <= src.ms && src.width == entry.srcWidth && src.height == entry.srcHeight)
                clip = VideoEdit(src, entry.landscape, start, end, WallpaperTransform(entry.scale, entry.offsetX, entry.offsetY))
            } catch (ex: CancellationException) { throw ex }
            catch (_: Exception) { fallback = true }
        }
    }
    if (fallback) cached?.let { DevicePreview(it, entry.landscape, Modifier.fillMaxSize()) }
    else clip?.let { VideoView(it, it.from, Modifier.fillMaxSize()) { fallback = true } }
}

@Composable
internal fun VideoView(e:VideoEdit,seek:Int,modifier:Modifier,error:()->Unit) {
    var player by remember {mutableStateOf<MediaPlayer?>(null)}
    var active by remember {mutableStateOf<MediaPlayer?>(null)}
    AndroidView(modifier=modifier,factory={ ctx ->
        TextureView(ctx).apply {
            isOpaque=false
            surfaceTextureListener=object:TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(t:SurfaceTexture,w:Int,h:Int) {
                    val p=MediaPlayer();active=p
                    try {
                        val s=Surface(t);try {p.setSurface(s)} finally {s.release()}
                        p.setVolume(0f,0f);p.setDataSource(ctx,e.src.uri)
                        p.setOnPreparedListener {if(active===it) player=it}
                        p.setOnErrorListener { _,_,_ ->player=null;error();true }
                        p.prepareAsync()
                    } catch(_:Exception){error()}
                }
                override fun onSurfaceTextureDestroyed(t:SurfaceTexture):Boolean {player=null;active?.release();active=null;return true}
                override fun onSurfaceTextureSizeChanged(t:SurfaceTexture,w:Int,h:Int)=Unit
                override fun onSurfaceTextureUpdated(t:SurfaceTexture)=Unit
            }
        }
    },update={view ->
        fun applyRect() {
            val r=e.rect();val k=view.width.toFloat()/e.width;val l=view.height.toFloat()/e.height
            view.setTransform(Matrix().apply {setScale(r.width()/e.width,r.height()/e.height);postTranslate(r.left*k,r.top*l)})
        }
        applyRect();view.post {applyRect()}
    })
    DisposableEffect(Unit) {onDispose {active?.release();active=null;player=null}}
    LaunchedEffect(player,seek,e.from,e.to) {
        val p=player?:return@LaunchedEffect
        if(p===active) p.seekTo(seek.coerceIn(e.from,e.to-1).toLong(),MediaPlayer.SEEK_CLOSEST)
    }
    LaunchedEffect(player,e.from,e.to) {
        val p=player?:return@LaunchedEffect
        if(p!==active) return@LaunchedEffect
        val entire=e.from==0 && e.to==e.src.ms
        p.isLooping=entire
        p.start()
        if(entire) return@LaunchedEffect
        while(isActive) {
            delay(32)
            if(p!==active || p!==player) break
            if(p.currentPosition>=e.to || !p.isPlaying) {p.seekTo(e.from.toLong(),MediaPlayer.SEEK_CLOSEST);p.start()}
        }
    }
}
