package com.hsp1020.elevate

import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class AudioSubtitleAlignmentTest {
    private data class Fixture(val a: LongArray,val b: LongArray,val p: FloatArray)
    private fun fixture():Fixture{
        val random=Random(521)
        val a=LongArray(48);val b=LongArray(a.size)
        var t=14000L
        for(i in a.indices){a[i]=t;b[i]=t+random.nextInt(1600,4900);t=b[i]+random.nextInt(400,5200)}
        val p=FloatArray(((t+8000)/32).toInt()){.02f}
        for(i in a.indices)for(j in ((a[i]+15)/32).toInt() until (b[i]/32).toInt())p[j]=.98f
        return Fixture(a,b,p)
    }

    @Test fun constantOffsetAndCacheRoundTrip()=runBlocking{
        val f=fixture();val a=LongArray(f.a.size){f.a[it]+7250};val b=LongArray(a.size){f.b[it]+7250}
        val fit=AudioSubtitleAlignment.align(a,b,f.p)!!
        assertTrue(a.indices.all{abs(fit.time(a[it],it)-f.a[it])<=300})
        val decoded=AutomaticSubtitleSync.decodeAudioFit(AutomaticSubtitleSync.encodeAudioFit(fit),a,b)!!
        for(i in a.indices)assertEquals(fit.time(a[i],i),decoded.time(a[i],i))
        assertNotEquals(AutomaticSubtitleSync.audioReferenceKey(a,b,"audioA"),AutomaticSubtitleSync.audioReferenceKey(a,b,"audioB"))
        assertNull(AutomaticSubtitleSync.decodeAudioFit("audio-v1\n1\n1\n1",a,b))
    }

    @Test fun driftAndCutRetainOrderAndDuration()=runBlocking{
        val f=fixture()
        fun transform(t:Long,i:Int)=(t+3500+2300*sin(t.toDouble()/f.b.last()*2*Math.PI)+(if(i>=24)17000 else 0)).roundToLong()
        val a=LongArray(f.a.size){transform(f.a[it],it)};val b=LongArray(a.size){transform(f.b[it],it)}
        val fit=AudioSubtitleAlignment.align(a,b,f.p)!!
        val mapped=LongArray(a.size){fit.time(a[it],it)}
        assertTrue(mapped.indices.all{abs(mapped[it]-f.a[it])<=1000})
        assertTrue((1 until mapped.size).all{mapped[it]>=mapped[it-1]})
        assertTrue(a.indices.all{fit.time(b[it],it)>mapped[it]})
    }
    @Test fun unknownAndMissingEvidenceNeverApplied()=runBlocking{
        val f=fixture();val unknown=f.p.copyOf();unknown[unknown.size/2]=Float.NaN
        assertNull(AudioSubtitleAlignment.align(f.a,f.b,unknown))
        assertNull(AudioSubtitleAlignment.align(f.a,f.b,FloatArray(f.p.size){.01f}))
        assertNull(AudioSubtitleAlignment.align(f.a.copyOf(5),f.b.copyOf(5),f.p))
    }
    @Test fun unrelatedTimingIsNotCorrected()=runBlocking{
        val f=fixture();val r=Random(9832);var t=15000L
        val a=LongArray(f.a.size){t+=r.nextInt(2000,9000);t}
        val b=LongArray(a.size){a[it]+r.nextInt(1500,3900)}
        val fit=AudioSubtitleAlignment.align(a,b,f.p)
        assertTrue(fit==null||fit.alreadyAligned())
    }
}
