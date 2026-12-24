package com.electry.myapplication

import com.electry.myapplication.wallpaper.VideoPack
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

class VideoPackTest {
    private val frame=byteArrayOf(-1,-40,1,2,3,-1,-39)
    @Test fun sampleTimings() {
        val times=listOf(10033,15083,37067,5167,20000,30000,30150,10167,12000)
        val expected=listOf(301,452,1112,124,600,900,905,305,360)
        times.forEachIndexed { i,ms ->
            val fps=VideoPack.rates(ms,if(i==3)24f else 30f,0).first()
            assertEquals(expected[i],VideoPack.count(ms,fps))
        }
        assertEquals(listOf(15),VideoPack.rates(37067,30f,15))
        assertEquals(24,VideoPack.plans(65000,30f,0,0,VideoPack.offline).first().fps)
        assertTrue(VideoPack.rates(257000,30f,0).isEmpty())
    }
    private val device=VideoPack.Caps(VideoPack.LIMIT,2048,24,30)
    @Test fun shortClips() {
        assertEquals(device,VideoPack.capabilities("vid3:13561856:2048:24:30"))
        assertNull(VideoPack.capabilities("vid3:13561856:2048:24:31"))
        for(fps in listOf(24,25,30,60)) {
            val first=VideoPack.plans(4000,fps.toFloat(),0,0,device).first()
            assertEquals(VideoPack.Plan(minOf(fps,30),-1),first)
        }
        assertEquals(VideoPack.Plan(24,98),VideoPack.plans(4000,60f,0,0,VideoPack.offline).first())
        assertTrue(VideoPack.plans(4000,60f,30,95,device).isEmpty())
        assertTrue(VideoPack.plans(4000,24f,30,0,device).isEmpty())
        assertTrue(VideoPack.plans(6000,60f,24,-1,device).isEmpty())
        assertEquals(listOf(VideoPack.Plan(20,95)),VideoPack.plans(6000,60f,20,95,device))
    }
    @Test fun smartRanking() {
        val plans=VideoPack.plans(30000,60f,0,0,device)
        val sizes=VideoPack.qualities.associateWith { listOf(if(it>90) 29000 else 13000) }
        assertEquals(VideoPack.Plan(24,90),VideoPack.rank(plans,30000,device,sizes,true).first())
        assertTrue(VideoPack.plans(90000,60f,0,0,device).all { it.fps<=20 })
    }
    @Test fun rawLayout() {
        val rgb=ByteArray(VideoPack.RAW_BYTES){it.toByte()}
        val bytes=VideoPack.build(List(120){rgb},30,true)
        assertEquals(13210112,bytes.size);assertTrue(VideoPack.valid(bytes))
        val b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(480,b.getInt(32));assertEquals(480+110080,b.getInt(36))
        b.putInt(36,480+110079);b.putInt(20,CRC32().apply {update(bytes,32,bytes.size-32)}.value.toInt())
        assertFalse(VideoPack.valid(bytes))
        assertTrue(runCatching {VideoPack.build(List(124){rgb},30,true)}.isFailure)
        assertTrue(runCatching {VideoPack.build(listOf(frame),30,true)}.isFailure)
    }
    @Test fun limitsFromFirmware() {
        assertEquals(VideoPack.Caps(6291456,512),VideoPack.capabilities("jpeg1"))
        assertEquals(VideoPack.Caps(VideoPack.LIMIT,2048),VideoPack.capabilities("jpeg2:${0xCF0000-4096}:2048"))
        assertNull(VideoPack.capabilities("jpeg2:0:2048"))
        assertNull(VideoPack.capabilities(null))
    }
    @Test fun offsetsAndCrc() {
        val bytes=VideoPack.build(listOf(frame,frame),15)
        val b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(8,b.getInt(32));assertEquals(15,b.getInt(36));assertTrue(VideoPack.valid(bytes))
        bytes[42]=0;assertFalse(VideoPack.valid(bytes))
        b.putInt(36,7);b.putInt(20,CRC32().apply {update(bytes,32,bytes.size-32)}.value.toInt())
        assertFalse(VideoPack.valid(bytes))
    }
    @Test fun limits() {
        assertTrue(VideoPack.valid(VideoPack.build(List(2048){frame},24)))
        assertTrue(runCatching {VideoPack.build(List(2049){frame},12)}.isFailure)
        assertTrue(runCatching {VideoPack.build(listOf(ByteArray(65537)),15)}.isFailure)
        val large=ByteArray(65536).apply { this[0]=-1; this[1]=-40; this[65534]=-1; this[65535]=-39 }
        val last=VideoPack.LIMIT-32-207*4-206*65536
        val exact=List(206){large}+large.copyOf(last).apply { this[last-2]=-1;this[last-1]=-39 }
        assertTrue(VideoPack.valid(VideoPack.build(exact,20)))
        assertTrue(runCatching {VideoPack.build(exact+frame,15)}.isFailure)
    }
}
