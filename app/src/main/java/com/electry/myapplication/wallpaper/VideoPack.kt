package com.electry.myapplication.wallpaper

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.roundToInt

/** WPAK v2: format 4 = baseline JPEG; 5 = indexed little-endian RGB565, not strip RLE. */
internal object VideoPack {
    const val LIMIT = 0xCF0000 - 4096
    const val MAX_FRAMES = 2048
    const val FRAME_LIMIT = 65536
    const val RAW = 5
    const val RAW_BYTES = 172*320*2
    const val LOSSLESS = -1
    val qualities = listOf(98,95,90,85,80,75,70,60)
    data class Caps(val bytes:Int, val frames:Int, val jpeg:Int=24, val raw:Int=0)
    val offline = Caps(LIMIT,MAX_FRAMES)
    fun capabilities(msg:String?):Caps? {
        if(msg=="jpeg1") return Caps(6*1024*1024,512)
        val f=msg?.split(':') ?: return null
        val v3=f[0]=="vid3" && f.size==5
        if(!v3 && !(f[0]=="jpeg2" && f.size==3)) return null
        val a=f.drop(1).map { it.toIntOrNull() ?: return null }
        if(a[0]<96 || a[1]<=0 || (v3 && (a[2] !in 1..24 || a[3] !in 0..30))) return null
        return Caps(minOf(LIMIT,a[0]), minOf(MAX_FRAMES,a[1]), if(v3) a[2] else 24, if(v3) a[3] else 0)
    }
    fun count(ms:Int,fps:Int)=(ms*fps.toDouble()/1000).roundToInt().coerceAtLeast(1)
    fun rates(ms:Int,source:Float,manual:Int):List<Int> {
        val ceiling=if(source>0) source.roundToInt().coerceIn(1,30) else 24
        val options=if(manual>0) listOf(manual) else (listOf(30,25,24,20,15,12,10,8)+ceiling).distinct().sortedDescending()
        return options.filter { it in 1..ceiling && count(ms,it)<=MAX_FRAMES }
    }
    data class Plan(val fps:Int,val q:Int)
    fun plans(ms:Int,source:Float,manual:Int,quality:Int,caps:Caps):List<Plan> = buildList {
        for(f in rates(ms,source,manual)) {
            val n=count(ms,f)
            if(n>caps.frames) continue
            if(quality<=0 && f<=caps.raw && 32+n*(RAW_BYTES+4)<=caps.bytes) add(Plan(f,LOSSLESS))
            if(quality!=LOSSLESS && f<=caps.jpeg) {
                for(q in if(quality==0) qualities else listOf(quality)) add(Plan(f,q))
            }
        }
    }
    // Prefer good quality at full rate. Avoid overloading fast2 on dense, high-detail clips.
    // The byte budget is a heuristic, never a claim about the device's measured decode time.
    fun rank(plans:List<Plan>,ms:Int,caps:Caps,samples:Map<Int,List<Int>>,autoQuality:Boolean):List<Plan> {
        fun score(p:Plan):Int {
            if(p.q==LOSSLESS) return 0
            val sizes=samples[p.q] ?: return 0
            val n=count(ms,p.fps)
            val avg=sizes.average()
            if(sizes.max()>FRAME_LIMIT || 32+n*(4+avg)>caps.bytes) return 3
            if(autoQuality && avg*p.fps>400*1024) return 2
            return if(autoQuality && p.q<75) 1 else 0
        }
        val ranked=plans.groupBy(::score)
        val likely=(0..2).flatMap { ranked[it].orEmpty() }
        // If estimates all overflow, still try the cheapest legal choice against real bytes.
        return (likely+listOfNotNull(plans.lastOrNull())).distinct()
    }
    private fun crc(b:ByteArray)=CRC32().apply { update(b,32,b.size-32) }.value.toInt()
    fun build(frames:List<ByteArray>,fps:Int,raw:Boolean=false):ByteArray {
        require(frames.size in 1..MAX_FRAMES && fps in 1..(if(raw) 30 else 24))
        require(frames.all { if(raw) it.size==RAW_BYTES else it.size in 4..FRAME_LIMIT })
        val size=32+4*frames.size+frames.sumOf { it.size }
        require(size<=LIMIT)
        val b=ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("WPAK".toByteArray()).put(2).put(1).put((if(raw) RAW else 4).toByte()).put(0)
        b.putShort(172).putShort(320).putShort(fps.toShort()).putShort(frames.size.toShort()).putInt(size-32)
        b.position(32+4*frames.size)
        frames.forEachIndexed { i,frame -> b.putInt(32+i*4,b.position()-32); b.put(frame) }
        b.putInt(20,crc(b.array()))
        return b.array()
    }
    fun valid(bytes:ByteArray):Boolean {
        if(bytes.size !in 40..LIMIT) return false
        val b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val n=b.getShort(14).toInt()
        val raw=bytes[6].toInt()==RAW
        if(b.getInt(0)!=0x4b415057 || b.getInt(4)!=(if(raw) 0x00050102 else 0x00040102) || b.getShort(8).toInt()!=172 ||
            b.getShort(10).toInt()!=320 || b.getShort(12).toInt() !in 1..(if(raw) 30 else 24) || n !in 1..MAX_FRAMES ||
            b.getInt(16)!=bytes.size-32 || b.getInt(20)!=crc(bytes) || 32+n*4>=bytes.size || b.getInt(32)!=4*n) return false
        return (0 until n).all { i ->
            val a=b.getInt(32+i*4)
            val z=if(i+1==n) bytes.size-32 else b.getInt(36+i*4)
            if(a<4*n || z<=a || z>bytes.size-32) false
            else if(raw) z-a==RAW_BYTES
            else z-a in 4..FRAME_LIMIT && bytes[32+a].toInt()==-1 && bytes[33+a].toInt()==-40 &&
                bytes[30+z].toInt()==-1 && bytes[31+z].toInt()==-39
        }
    }
}
