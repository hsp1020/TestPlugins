package com.hsp1020.elevate

import android.content.Context
import android.content.res.Resources
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Process
import androidx.media3.common.C
import androidx.media3.common.Player
import com.hsp1020.elevate.audio.SileroVad
import com.hsp1020.elevate.audio.SileroVadWeights
import com.hsp1020.elevate.audio.SpeechAnalyzer
import com.hsp1020.elevate.audio.SpeechTimeline
import java.io.File
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Read-only source, separate software audio decoder. Never binds a player sink,
 * changes media items, requests network data or accesses a missing cache span. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class AudioSubtitleReference(private val resources: Resources) {
    data class Track(val id:String?,val mime:String,val language:String?,val channels:Int,val rate:Int)
    data class Profile(val track:Track,val probabilities:FloatArray,val referenceKey:String)

    private val worker=Dispatchers.IO.limitedParallelism(1)
    private var weights:SileroVadWeights?=null
    private fun weights():SileroVadWeights {
        weights?.let{return it}
        val id=resources.getIdentifier("elevate_silero_v5","raw","com.example")
        require(id!=0)
        return resources.openRawResource(id).use(SileroVadWeights::read).also{weights=it}
    }
    companion object {
        fun selected(player:Player?):Track? {
            val tracks=player?.currentTracks?:return null
            val selected=tracks.groups.flatMap{g->
                if(g.type!=C.TRACK_TYPE_AUDIO)emptyList()
                else (0 until g.length).filter(g::isTrackSelected).map(g::getTrackFormat)
            }.singleOrNull()?:return null
            return Track(selected.id,selected.sampleMimeType?:return null,selected.language,
                selected.channelCount,selected.sampleRate)
        }
        private fun local(location:String):Boolean {
            val scheme=Uri.parse(location).scheme
            return scheme=="file"||scheme=="content"||(scheme==null&&location.startsWith("/"))
        }
    }

    suspend fun available(location:String,track:Track?):Boolean=withContext(worker){
        if(track==null||Build.VERSION.SDK_INT<29)return@withContext false
        if(local(location))return@withContext true
        if(!Uri.parse(location).scheme.orEmpty().let{it=="http"||it=="https"})return@withContext false
        ElevateHostAccess.cachedAudioSource(location)?.use{true}?:false
    }

    suspend fun align(starts:LongArray,ends:LongArray,p:FloatArray):AutomaticSubtitleSync.Fit? =
        withContext(worker) {
            val priority=Process.getThreadPriority(Process.myTid())
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                currentCoroutineContext().ensureActive()
                AudioSubtitleAlignment.align(starts,ends,p)
            } finally {
                runCatching { Process.setThreadPriority(priority) }
            }
        }

    suspend fun read(context:Context,location:String,track:Track,expectedDurationMs:Long):Profile? =
        withContext(worker){
            if(Build.VERSION.SDK_INT<29||expectedDurationMs !in 32_000L..10_800_000L)return@withContext null
            withTimeoutOrNull(180_000L){
                val tid=Process.myTid();val priority=Process.getThreadPriority(tid)
                var extractor:MediaExtractor?=null
                var source:MediaDataSource?=null
                var codec:MediaCodec?=null
                try{
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                    val ex=MediaExtractor().also{extractor=it}
                    if(local(location)){
                        val uri=Uri.parse(location)
                        if(uri.scheme==null)ex.setDataSource(File(location).absolutePath)
                        else ex.setDataSource(context,uri,null)
                    }else{
                        source=ElevateHostAccess.cachedAudioSource(location)?:return@withTimeoutOrNull null
                        ex.setDataSource(source)
                    }
                    val candidates=(0 until ex.trackCount).map{it to ex.getTrackFormat(it)}.filter{(_,f)->
                        f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true
                    }
                    fun int(f:MediaFormat,k:String)=if(f.containsKey(k))f.getInteger(k)else -1
                    fun language(value:String?):String? {
                        val tag=value?.takeIf{it.isNotBlank()&&it!="und"}?:return null
                        val locale=java.util.Locale.forLanguageTag(tag.replace('_','-'))
                        return runCatching{locale.isO3Language}.getOrNull()?.takeIf{it.isNotBlank()}?:locale.language
                    }
                    fun compatible(f:MediaFormat)=f.getString(MediaFormat.KEY_MIME)==track.mime&&
                        (track.channels<=0||int(f,MediaFormat.KEY_CHANNEL_COUNT)==track.channels)&&
                        (track.rate<=0||int(f,MediaFormat.KEY_SAMPLE_RATE)==track.rate)
                    val matched=candidates.filter{compatible(it.second)}
                    // Definite container track ID wins. Otherwise require a unique
                    // compatible audio track; never guess which language to analyse.
                    val chosen=matched.singleOrNull{(_,f)->int(f,MediaFormat.KEY_TRACK_ID).toString()==track.id}
                        ?:matched.filter{(_,f)->
                            val a=language(track.language);val b=language(f.getString(MediaFormat.KEY_LANGUAGE))
                            a==null||b==null||a==b
                        }.singleOrNull()?:return@withTimeoutOrNull null
                    val (index,format)=chosen
                    if(format.containsKey(MediaFormat.KEY_DURATION)){
                        val duration=format.getLong(MediaFormat.KEY_DURATION)/1000
                        if(kotlin.math.abs(duration-expectedDurationMs)>maxOf(2000L,expectedDurationMs/100))return@withTimeoutOrNull null
                    }
                    val mime=format.getString(MediaFormat.KEY_MIME)?:return@withTimeoutOrNull null
                    // Never allocate a hardware decoder used by active playback.
                    val decoder=MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull{info->
                        !info.isEncoder&&info.isSoftwareOnly&&info.supportedTypes.any{it.equals(mime,true)}
                    }?:return@withTimeoutOrNull null
                    ex.selectTrack(index)
                    val dec=MediaCodec.createByCodecName(decoder.name).also{codec=it}
                    dec.configure(format,null,null,0);dec.start()
                    val timeline=SpeechTimeline();val analyser=SpeechAnalyzer(SileroVad(weights()),timeline)
                    val bufferInfo=MediaCodec.BufferInfo()
                    var inputDone=false;var outputDone=false;var formatOut=format
                    var mono=FloatArray(4096)
                    var firstPts=-1L;var endPts=0L;var stalls=0
                    val job=currentCoroutineContext()
                    while(!outputDone){
                        job.ensureActive()
                        var progress=false
                        if(!inputDone){
                            val i=dec.dequeueInputBuffer(5000)
                            if(i>=0){
                                val b=dec.getInputBuffer(i)?:return@withTimeoutOrNull null
                                b.clear()
                                val time=ex.sampleTime
                                val count=if(time<0)-1 else ex.readSampleData(b,0)
                                if(count<0){
                                    dec.queueInputBuffer(i,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);inputDone=true
                                }else{
                                    if(count>b.capacity() || ex.sampleFlags and (MediaExtractor.SAMPLE_FLAG_ENCRYPTED or MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME)!=0)return@withTimeoutOrNull null
                                    dec.queueInputBuffer(i,0,count,time,0);ex.advance()
                                }
                                progress=true
                            }
                        }
                        val out=dec.dequeueOutputBuffer(bufferInfo,5000)
                        if(out==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){formatOut=dec.outputFormat;progress=true}
                        else if(out>=0){
                            try{
                                if(bufferInfo.size>0&&bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0){
                                    val data=dec.getOutputBuffer(out)?.duplicate()?.order(ByteOrder.LITTLE_ENDIAN)
                                        ?:return@withTimeoutOrNull null
                                    val sampleRate=int(formatOut,MediaFormat.KEY_SAMPLE_RATE)
                                    val channels=int(formatOut,MediaFormat.KEY_CHANNEL_COUNT)
                                    val pcm=if(formatOut.containsKey(MediaFormat.KEY_PCM_ENCODING))int(formatOut,MediaFormat.KEY_PCM_ENCODING)
                                        else AudioFormat.ENCODING_PCM_16BIT
                                    val bytes=when(pcm){AudioFormat.ENCODING_PCM_16BIT->2;AudioFormat.ENCODING_PCM_FLOAT->4;else->return@withTimeoutOrNull null}
                                    if(sampleRate !in 8000..192000||channels !in 1..16||
                                        bufferInfo.offset<0||bufferInfo.size>data.capacity()-bufferInfo.offset||
                                        bufferInfo.size%(bytes*channels)!=0)return@withTimeoutOrNull null
                                    data.position(bufferInfo.offset);data.limit(bufferInfo.offset+bufferInfo.size)
                                    val count=bufferInfo.size/(bytes*channels)
                                    if(count>262144)return@withTimeoutOrNull null
                                    if(count>mono.size)mono=FloatArray(count)
                                    for(j in 0 until count){
                                        var value=0f
                                        repeat(channels){value+=if(bytes==2)data.short/32768f else data.float}
                                        mono[j]=(value/channels).coerceIn(-1f,1f)
                                    }
                                    val pts=bufferInfo.presentationTimeUs
                                    if(pts<0)return@withTimeoutOrNull null
                                    if(firstPts<0)firstPts=pts
                                    endPts=pts+count*1_000_000L/sampleRate
                                    analyser.accept(mono,count,sampleRate,pts)
                                }
                                outputDone=bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0
                            }finally{dec.releaseOutputBuffer(out,false)}
                            progress=true
                        }
                        if(progress)stalls=0 else if(++stalls>300)return@withTimeoutOrNull null
                    }
                    if(firstPts !in 0..512_000||kotlin.math.abs(endPts/1000-expectedDurationMs)>maxOf(2000L,expectedDurationMs/100))
                        return@withTimeoutOrNull null
                    val p=timeline.snapshot()
                    val first=p.indexOfFirst{it.isFinite()};val last=p.indexOfLast{it.isFinite()}
                    if(first<0||first>16||p.lastIndex-last>16||(first..last).any{!p[it].isFinite()})return@withTimeoutOrNull null
                    // Identity is proven by the actual audio likelihood sequence rather
                    // than an expiring link. Different audio tracks are not conflated.
                    val digest=MessageDigest.getInstance("SHA-256")
                    digest.update("audio-vad-v1|${track.id}|${track.mime}|${track.language}|${track.channels}|${track.rate}".toByteArray())
                    for(v in p)digest.update(if(v.isFinite())(1+(kotlin.math.sqrt(v)*254+.5f).toInt()).toByte()else 0.toByte())
                    Profile(track,p,digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)})
                }finally{
                    runCatching{codec?.stop()};runCatching{codec?.release()};runCatching{extractor?.release()};runCatching{source?.close()}
                    runCatching{Process.setThreadPriority(priority)}
                }
            }
        }
}
