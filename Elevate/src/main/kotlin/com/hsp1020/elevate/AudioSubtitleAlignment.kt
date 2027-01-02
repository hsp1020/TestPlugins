package com.hsp1020.elevate

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Timestamp-only audio evidence; the native subtitle-reference solver remains unchanged.
 * Both constant and drifting paths use the same likelihood and monotone DP.
 * The bounds protect the playback process, not the media provider. */
internal object AudioSubtitleAlignment {
    private const val STEP = 100
    private const val RANGE = 120_000
    private const val GRID = RANGE * 2 / STEP + 1
    private const val PENALTY = 2.8
    private const val MAX_CUES = 2048
    private val speeds = intArrayOf(0,4,3,2,1).map { AutomaticSubtitleSync.rates[it] }
    private fun delta(i: Int) = i * STEP - RANGE

    private class Evidence(prob: FloatArray) {
        val n = prob.size
        private val sums = DoubleArray(n+1)
        init { for (i in prob.indices) sums[i+1] = sums[i] + if(prob[i].isFinite()) prob[i].toDouble() else 0.0 }
        private fun mass(t: Double): Double {
            val f = (t/32).coerceIn(0.0,n.toDouble())
            val j = f.toInt()
            return if(j==n) sums[n]*32 else (sums[j]+(sums[j+1]-sums[j])*(f-j))*32
        }
        fun score(a: Double,b: Double): Double {
            val width=(b-a).coerceAtLeast(1.0)
            val g=min(900.0,width*.35)
            val inside=(mass(b)-mass(a))/width
            val edge=(mass(a)-mass(a-g)+mass(b+g)-mass(b))/(2*g).coerceAtLeast(1.0)
            return (inside-.65*edge).toFloat().toDouble()
        }
    }
    private data class Path(val rate: Double,val offsets: ShortArray,val value: Double) {
        fun time(a:Long,i:Int)=a*rate+delta(offsets[i].toInt())
        fun score(a:Long,b:Long,i:Int,e:Evidence,extra:Int=0)=
            e.score(a*rate+delta(offsets[i].toInt()+extra), b*rate+delta(offsets[i].toInt()+extra))
    }
    private data class Valid(val rate:Double,val times:DoubleArray)

    /** Floating score rows roll; only a compact index per state/cue is retained.
     * A monotonic prefix maximum allows jumps without a quadratic transition matrix.
     * Sliding maximum deques implement the bounded linear drift transition. */
    private suspend fun solve(a:LongArray,b:LongArray,e:Evidence,rate:Double,smooth:Boolean):Path {
        val n=a.size
        val trace=ShortArray(n*GRID)
        var old=DoubleArray(GRID){i->e.score(a[0]*rate+delta(i),b[0]*rate+delta(i))}
        var next=DoubleArray(GRID)
        val left=IntArray(GRID);val right=IntArray(GRID)
        val prefix=IntArray(GRID);val queue=IntArray(GRID)
        val cost=.035
        val ctx=currentCoroutineContext()
        for(i in 1 until n){
            if(i%16==0)ctx.ensureActive()
            var best=0
            for(k in 0 until GRID){
                if(old[k]>=old[best])best=k
                prefix[k]=best
            }
            val gap=((a[i]-a[i-1])*rate).coerceAtLeast(0.0)
            val limit=(gap/STEP).toInt().coerceAtMost(GRID-1)
            if(smooth){
                val w=ceil(.08*gap/STEP).toInt().coerceIn(1,16)
                var h=0;var t=0
                for(k in 0 until GRID){
                    while(h<t && queue[h]<k-w)h++
                    val score=old[k]+cost*k
                    while(h<t && old[queue[t-1]]+cost*queue[t-1]<score)t--
                    queue[t++]=k;left[k]=queue[h]
                }
                h=0;t=0;var add=0
                val rw=min(w,limit)
                for(k in 0 until GRID){
                    while(add<GRID && add<=k+rw){
                        val score=old[add]-cost*add
                        while(h<t && old[queue[t-1]]-cost*queue[t-1]<score)t--
                        queue[t++]=add++
                    }
                    while(h<t && queue[h]<k)h++
                    right[k]=queue[h]
                }
            }
            // Constant model keeps a delay or admits a penalized offset jump. The final
            // time-order check rejects nonmonotone paths as in the existing reference solver.
            var global=0
            if(!smooth)for(k in 1 until GRID)if(old[k]>old[global])global=k
            for(k in 0 until GRID){
                var pick=if(smooth)prefix[min(GRID-1,k+limit)] else global
                var value=old[pick]-PENALTY
                if(smooth){
                    val l=left[k];val r=right[k]
                    val lv=old[l]-cost*abs(l-k)
                    if(lv>value){value=lv;pick=l}
                    val rv=old[r]-cost*abs(r-k)
                    if(rv>value){value=rv;pick=r}
                }else if(old[k]>=value){pick=k;value=old[k]}
                next[k]=(value+e.score(a[i]*rate+delta(k),b[i]*rate+delta(k))).toFloat().toDouble()
                trace[i*GRID+k]=pick.toShort()
            }
            val swap=old;old=next;next=swap
        }
        var k=0
        for(j in 1 until GRID)if(old[j]>old[k])k=j
        val value=old[k]
        val path=ShortArray(n)
        for(i in n-1 downTo 0){path[i]=k.toShort();if(i!=0)k=trace[i*GRID+k].toInt()}
        return Path(rate,path,value)
    }
    private suspend fun fit(a:LongArray,b:LongArray,e:Evidence,smooth:Boolean):Path{
        var best:Path?=null
        for(r in speeds){val p=solve(a,b,e,r,smooth);if(best==null||p.value>best.value)best=p}
        return best!!
    }
    private fun quantile(values:DoubleArray,p:Double):Double{
        val v=values.sortedArray();val k=(v.lastIndex*p);val j=k.toInt()
        return v[j]+(v[min(v.lastIndex,j+1)]-v[j])*(k-j)
    }
    private fun monotone(p:DoubleArray)=p.all{it.isFinite()&&it>=0}&&(1 until p.size).all{p[it]>=p[it-1]}
    private fun cuts(a:LongArray,p:Path,smooth:Boolean):IntArray{
        val out=ArrayList<Int>();out.add(0)
        for(i in 1 until a.size){
            val jump=abs(delta(p.offsets[i].toInt())-delta(p.offsets[i-1].toInt()))
            val allowed=if(smooth)min(1600.0,max(100.0,ceil(.08*(a[i]-a[i-1])*p.rate/100)*100)) else 0.0
            if(jump>allowed)out.add(i)
        }
        out.add(a.size)
        return out.toIntArray()
    }
    private suspend fun regionSupport(a:LongArray,b:LongArray,e:Evidence,p:Path,cut:IntArray,smooth:Boolean):Boolean{
        val ctx=currentCoroutineContext()
        for(q in 0 until cut.lastIndex){
            val st=cut[q];val en=cut[q+1]
            if(en-st<4)return false
            for(parity in 0..1){
                val ids=(st+parity until en step 2).toList()
                if(ids.isEmpty())return false
                val low= -ids.minOf{p.offsets[it].toInt()}
                val high=GRID-1-ids.maxOf{p.offsets[it].toInt()}
                var best=Double.NEGATIVE_INFINITY;var at=0
                var far=Double.NEGATIVE_INFINITY;var current=0.0
                for(d in low..high){
                    if(d%256==0)ctx.ensureActive()
                    val score=ids.sumOf{p.score(a[it],b[it],it,e,d)}/ids.size
                    if(score>best){best=score;at=d}
                    if(abs(d)>=20&&score>far)far=score
                    if(d==0)current=score
                }
                if(abs(at)>8&&(!smooth||best-current>.02))return false
                if(current-far<.025)return false
            }
        }
        return true
    }
    private suspend fun smoothSupport(a:LongArray,b:LongArray,e:Evidence,p:Path,times:DoubleArray,cut:IntArray):Boolean{
        // Compare the chosen path with shifted controls on both interleaved sets.
        for(parity in 0..1){
            val ids=(parity until a.size step 2).toList()
            val values=DoubleArray(ids.size){j->val i=ids[j];p.score(a[i],b[i],i,e)}
            if(quantile(values,.5)<.45||quantile(values,.15)<.12)return false
            var alternative=Double.NEGATIVE_INFINITY
            for(d in -150..150 step 5){
                if(abs(d)<20||ids.any{p.offsets[it].toInt()+d !in 0 until GRID})continue
                alternative=max(alternative,ids.sumOf{p.score(a[it],b[it],it,e,d)}/ids.size)
            }
            if(values.average()-alternative<.20)return false
        }
        if(cut.size>2)return regionSupport(a,b,e,p,cut,true)
        // Continuous drift: independent refits with omitted cues, then predict those
        // cues from the neighbors. Never use the full-path result as the holdout fit.
        for(parity in 0..1){
            val ia=(parity until a.size step 2).toList()
            val ib=(1-parity until a.size step 2).toList()
            val ta=LongArray(ia.size){a[ia[it]]}; val tb=LongArray(ia.size){b[ia[it]]}
            val train=fit(ta,tb,e,true)
            val delay=DoubleArray(ta.size){train.time(ta[it],it)-ta[it]}
            var agrees=0
            for(i in ib){
                val found=ta.binarySearch(a[i])
                val r=(if(found>=0)found else -found-1).coerceIn(1,ta.lastIndex)
                val l=r-1;val dt=(ta[r]-ta[l]).coerceAtLeast(1L)
                val w=((a[i]-ta[l]).toDouble()/dt).coerceIn(0.0,1.0)
                val x=if(abs(delay[r]-delay[l])>max(1600.0,.08*dt)) {
                    if(w<.5)delay[l]else delay[r]
                }else delay[l]+(delay[r]-delay[l])*w
                if(abs(a[i]+x-times[i])<=1000)agrees++
            }
            if(agrees.toDouble()/ib.size<.75)return false
        }
        return true
    }
    private suspend fun validate(a:LongArray,b:LongArray,e:Evidence,smooth:Boolean):Valid?{
        val p=fit(a,b,e,smooth)
        val times=DoubleArray(a.size){p.time(a[it],it)}
        if(!monotone(times))return null
        val cut=cuts(a,p,smooth)
        if(cut.size-1>a.size/4)return null
        val minRegion=(1 until cut.size).minOf{cut[it]-cut[it-1]}
        if(minRegion<(if(smooth)3 else 4))return null
        val scores=DoubleArray(a.size){p.score(a[it],b[it],it,e)}
        if(smooth){if(!smoothSupport(a,b,e,p,times,cut))return null}
        else{
            if(!regionSupport(a,b,e,p,cut,false))return null
            if(quantile(scores,.5)<.45||quantile(scores,.15)<.12)return null
        }
        val raw= a.indices.sumOf{e.score(a[it].toDouble(),b[it].toDouble())}/a.size
        if(scores.average()-raw<.045)return Valid(1.0,DoubleArray(a.size){a[it].toDouble()})
        return Valid(p.rate,times)
    }

    /** Null means unsupported/unverified; no speculative output. Full speech
     * coverage required, apart from a small warm-up/end boundary. */
    suspend fun align(starts:LongArray,ends:LongArray,probabilities:FloatArray):AutomaticSubtitleSync.Fit?{
        if(starts.size!=ends.size||starts.size !in 10..MAX_CUES||probabilities.size !in 1..337500)return null
        if(starts.any{it<0}||(1 until starts.size).any{starts[it]<starts[it-1]}||starts.indices.any{ends[it]<=starts[it]})return null
        val first=probabilities.indexOfFirst{it.isFinite()}
        val last=probabilities.indexOfLast{it.isFinite()}
        if(first<0||first>16||probabilities.lastIndex-last>16||(first..last).any{!probabilities[it].isFinite()})return null
        // Ignore nearly coincident styled cues when voting, as the native solver
        // does. Map every original cue against the selected anchor afterwards.
        val anchors=ArrayList<Long>();val tails=ArrayList<Long>();val map=IntArray(starts.size)
        for(i in starts.indices){
            if(anchors.isEmpty()||starts[i]-anchors.last()>=300){anchors.add(starts[i]);tails.add(ends[i])}
            else tails[tails.lastIndex]=max(tails.last(),ends[i])
            map[i]=anchors.lastIndex
        }
        if(anchors.size<10)return null
        val a=anchors.toLongArray();val b=tails.toLongArray();val e=Evidence(probabilities)
        val smooth=validate(a,b,e,true);val fixed=validate(a,b,e,false)
        fun changed(v:Valid?)=v!=null&&a.indices.any{abs(v.times[it]-a[it])>100}
        // Reuse Astra's projection and minimum observed/predicted quality rule.
        // This is a candidate-quality score, never the evidence/acceptance gate.
        fun quality(v:Valid):Double{
            val t=LongArray(a.size){v.times[it].roundToLong()}
            return SubtitleAlignment.predictionQuality(a,t){ mapped->
                a.indices.sumOf{j->e.score(mapped[j].toDouble(),mapped[j].toDouble()+b[j]-a[j])}/a.size
            }
        }
        val v=when{
            changed(smooth)&&changed(fixed)->if(quality(fixed!!)>quality(smooth!!)+1e-9)fixed else smooth
            changed(smooth)->smooth
            changed(fixed)->fixed
            else->smooth?:fixed
        }?:return null
        val anchorTimes=LongArray(a.size){v.times[it].roundToLong()}
        val native=starts.indices.map{i->
            val j=map[i]
            val predicted=anchorTimes[j]+((starts[i]-a[j])*v.rate).roundToLong()
            if(j==a.lastIndex)predicted else min(predicted,anchorTimes[j+1])
        }
        if(native.any{it<0}||(1 until native.size).any{native[it]<native[it-1]})return null
        val shifts=LongArray(starts.size){native[it]-(starts[it]*v.rate).roundToLong()}
        val score=quality(v).coerceIn(0.0,1.0)
        return AutomaticSubtitleSync.Fit(v.rate,score,shifts)
    }
}
