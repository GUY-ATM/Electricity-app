package com.electry.myapplication.wallpaper

import android.content.Context
import android.graphics.*
import android.media.*
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import kotlin.math.*

internal data class VideoSource(val uri: Uri, val name: String, val width: Int, val height: Int, val ms: Int, val fps: Float) {
    companion object {
        fun open(ctx: Context, uri: Uri): VideoSource {
            val name = ctx.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: "视频.mp4"
            return MediaMetadataRetriever().use { m ->
                m.setDataSource(ctx,uri)
                fun number(k:Int) = m.extractMetadata(k)?.toIntOrNull() ?: 0
                val w=number(18); val h=number(19); val t=number(9)
                require(w>0 && h>0 && t>0) { "无法读取视频尺寸或时长" }
                val swap=number(24)%180!=0
                val fps=(number(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)*1000f/t).takeIf { it>0 } ?: MediaExtractor().let { ex ->
                    try {
                        ex.setDataSource(ctx,uri,null)
                        (0 until ex.trackCount).map { ex.getTrackFormat(it) }
                            .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/")==true }
                            ?.getNumber(MediaFormat.KEY_FRAME_RATE)?.toFloat() ?: 0f
                    } finally { ex.release() }
                }
                VideoSource(uri,name,if(swap) h else w,if(swap) w else h,t,fps)
            }
        }
    }
}

internal data class VideoEdit(val src: VideoSource, val wide:Boolean=src.width>src.height,
    val from:Int=0,val to:Int=src.ms,val transform:WallpaperTransform=WallpaperTransform.Default,
    val quality:Int=0,val rate:Int=0) {
    val width get()=if(wide) 320 else 172
    val height get()=if(wide) 172 else 320
    val rates get()=VideoPack.rates(to-from,src.fps,rate)
    fun rect():RectF {
        val sx=width.toFloat()/src.width; val sy=height.toFloat()/src.height
        val k=max(sx,sy)*transform.scale
        val w=k*src.width; val h=k*src.height
        val x=(width-w)/2+transform.offsetX; val y=(height-h)/2+transform.offsetY
        return RectF(x,y,x+w,y+h)
    }
    // Extract from the source URI, before JPEG/RGB565 conversion and device rotation.
    suspend fun originCover(ctx:Context):Bitmap? = withContext(Dispatchers.IO) {
        try {
            MediaMetadataRetriever().use { m ->
                m.setDataSource(ctx,src.uri)
                val timeUs=from*1000L+(to-from)*500L
                val frame=m.getScaledFrameAtTime(timeUs,MediaMetadataRetriever.OPTION_CLOSEST,1280,1280)
                    ?: return@withContext null
                try {
                    val cover=Bitmap.createBitmap(width*2,height*2,Bitmap.Config.ARGB_8888)
                    Canvas(cover).apply {
                        scale(2f,2f)
                        drawBitmap(frame,null,rect(),Paint(Paint.FILTER_BITMAP_FLAG))
                    }
                    cover
                } finally { frame.recycle() }
            }
        } catch (ex:CancellationException) { throw ex }
        catch (_:Exception) { null }
    }
    fun move(dx:Float,dy:Float,zoom:Float):VideoEdit {
        val next=copy(transform=WallpaperTransform((transform.scale*zoom).coerceIn(1f,6f)))
        val r=next.rect()
        fun limit(v:Float,d:Float)=v.coerceIn(-max(0f,d/2),max(0f,d/2))
        return next.copy(transform=next.transform.copy(offsetX=limit(transform.offsetX+dx,r.width()-width),
            offsetY=limit(transform.offsetY+dy,r.height()-height)))
    }
}

internal data class VideoResult(val pkg:WallpaperPackage,val quality:Int)
internal object VideoWallpaper {
    suspend fun encode(ctx:Context,e:VideoEdit,caps:VideoPack.Caps,progress:(Int,Int,Int)->Unit):VideoResult = withContext(Dispatchers.Default) {
        val ms=e.to-e.from
        val plans=VideoPack.plans(ms,e.src.fps,e.rate,e.quality,caps)
        require(plans.isNotEmpty()) { when {
            e.rates.isEmpty() -> "超出源帧率或帧数上限，请缩短片段或降低帧率"
            e.quality==VideoPack.LOSSLESS && caps.raw==0 -> "请连接支持无损视频的新固件后生成"
            e.quality==VideoPack.LOSSLESS -> "无损视频最多 ${(caps.bytes-32)/(VideoPack.RAW_BYTES+4)} 帧，请缩短片段或降低帧率"
            e.rate>caps.jpeg -> "当前帧率需要可容纳的无损短片，请降低帧率或缩短片段"
            else -> "设备容量或帧数不足，请缩短片段"
        } }
        val samples=mutableMapOf<Int,MutableList<Int>>()
        if(plans.first().q!=VideoPack.LOSSLESS && plans.size>1 && plans.any { it.q>0 }) {
            val qs=plans.map { it.q }.distinct().filter { it>0 }
            val buf=ByteArrayOutputStream(16384)
            val sampleCount=minOf(12,VideoPack.count(ms,plans.first().fps))
            var i=0
            progress(0,0,0)
            decode(ctx,e,sampleCount) { bmp ->
                for(q in qs) {
                    ensureActive();buf.reset();check(bmp.compress(Bitmap.CompressFormat.JPEG,q,buf))
                    samples.getOrPut(q){mutableListOf()}.add(buf.size())
                }
                progress(++i*100/sampleCount,0,0);true
            }
        }
        for ((fps,q) in VideoPack.rank(plans,ms,caps,samples,e.quality==0)) {
            val raw=q==VideoPack.LOSSLESS
            val pixels=if(raw) IntArray(172*320) else null
            ensureActive()
            val n=VideoPack.count(e.to-e.from,fps)
            val frames=ArrayList<ByteArray>(n)
            var size=32+4*n
            val buffer=ByteArrayOutputStream(16384)
            progress(0,fps,q)
            val complete=decode(ctx,e,n) { bmp ->
                val data=if(pixels!=null) {
                    bmp.getPixels(pixels,0,172,0,0,172,320)
                    WallpaperEncoder.rgb565(pixels)
                } else {
                    buffer.reset(); check(bmp.compress(Bitmap.CompressFormat.JPEG,q,buffer))
                    buffer.toByteArray()
                }
                size+=data.size
                if(size>caps.bytes || (!raw && data.size>VideoPack.FRAME_LIMIT)) false else {
                    frames.add(data); progress(frames.size*100/n,fps,q); true
                }
            }
            if(!complete) continue
            check(frames.size==n)
            val bytes=VideoPack.build(frames,fps,raw)
            check(VideoPack.valid(bytes)) { "视频包校验失败" }
            val preview=if(raw) Bitmap.createBitmap(172,320,Bitmap.Config.RGB_565).apply {
                copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(frames[0]))
            } else BitmapFactory.decodeByteArray(frames[0],0,frames[0].size,BitmapFactory.Options().apply { inPreferredConfig=Bitmap.Config.RGB_565 }) ?: error("无法读取首帧")
            return@withContext VideoResult(WallpaperPackage(bytes,true,n,fps,(size-32-4*n)/n,preview,WallpaperQuality.LOSSLESS,false),q)
        }
        error("超过设备容量 %.2f MiB 或 JPEG 单帧 64 KiB，请缩短片段或降低画质".format(caps.bytes/1048576.0))
    }

    // No suspension while the EGL context is current: codec, GL and readback share one thread.
    private suspend fun decode(ctx:Context,e:VideoEdit,n:Int,emit:(Bitmap)->Boolean):Boolean {
        val job=currentCoroutineContext()
        val ex=MediaExtractor()
        try {
            ex.setDataSource(ctx,e.src.uri,null)
            val track=(0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/")==true }
            ex.selectTrack(track)
            val fmt=ex.getTrackFormat(track)
            val start=ex.sampleTime.coerceAtLeast(0)+e.from*1000L
            val span=(e.to-e.from)*1000L
            ex.seekTo(start,MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            VideoSurface().use { gl ->
                gl.open(e)
                val codec=MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
                try {
                    codec.configure(fmt,gl.surface,null,0);codec.start()
                    val info=MediaCodec.BufferInfo()
                    var eof=false; var out=0; var stalls=0
                    while(out<n) {
                        job.ensureActive()
                        if(!eof) {
                            val id=codec.dequeueInputBuffer(2000)
                            if(id>=0) {
                                val buf=codec.getInputBuffer(id)!!;buf.clear()
                                val len=ex.readSampleData(buf,0)
                                if(len<0) { codec.queueInputBuffer(id,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);eof=true }
                                else { codec.queueInputBuffer(id,0,len,ex.sampleTime,0);ex.advance() }
                            }
                        }
                        val id=codec.dequeueOutputBuffer(info,10000)
                        if(id<0) { check(++stalls<800) { "解码超时，请尝试其他视频" };continue }
                        stalls=0
                        val pts=info.presentationTimeUs
                        // Nearest source frame, with a half-frame tolerance for rounded container timestamps.
                        val tolerance=if(e.src.fps>0) minOf((500000.0/e.src.fps).toLong(),span/(2*n)) else 0L
                        val due=info.size>0 && pts>=start && pts+tolerance>=start+out*span/n && pts<start+span
                        codec.releaseOutputBuffer(id,due)
                        if(due) {
                            val img=gl.read()
                            do { job.ensureActive(); if(!emit(img)) return false;out++ }
                            while(out<n && pts+tolerance>=start+out*span/n)
                        }
                        if(pts>=start+span || info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                    check(out>0 && out>=n-max(2,n/20)) { "片段解码不完整，请调整截取范围" }
                    while(out<n) { job.ensureActive();if(!emit(gl.bitmap)) return false;out++ }
                    return true
                } finally { codec.release() }
            }
        } finally { ex.release() }
    }
}
