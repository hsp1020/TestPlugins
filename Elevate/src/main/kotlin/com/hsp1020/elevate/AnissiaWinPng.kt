package com.hsp1020.elevate

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import android.webkit.WebView
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

/** Import only a public WinPNG viewer download reported by the WebView DownloadListener. */
internal object AnissiaWinPng {
    data class Download(val file: File, val name: String)
    private const val CHUNK = 48 * 1024
    private val extensions = setOf("smi", "srt", "ass", "ssa", "vtt", "zip", "7z", "rar")

    suspend fun download(ctx: Context, web: WebView, blobUrl: String, pageUrl: String,
        fallbackZipName: String?, active: () -> Boolean, event: (String) -> Unit): Download? = withContext(Dispatchers.Main.immediate) {
        val page = runCatching { URI(pageUrl) }.getOrNull() ?: return@withContext null
        val blob = runCatching { URI(blobUrl.removePrefix("blob:")) }.getOrNull() ?: return@withContext null
        if (!blobUrl.startsWith("blob:") || page.scheme != "https" || !page.host.equals("harne1.tistory.com", true) ||
            blob.scheme != page.scheme || !blob.host.equals(page.host, true) || blob.port != page.port ||
            blob.rawUserInfo != null || page.rawUserInfo != null || !active() || web.url != pageUrl) {
            event("rejected=origin_or_page"); return@withContext null
        }
        val free = withContext(Dispatchers.IO) { ctx.cacheDir.usableSpace }
        val reserve = free / 10
        val available = free - reserve
        if (available <= 0L) { event("rejected=disk"); return@withContext null }
        val key = JSONObject.quote("__elevateWinPng_${UUID.randomUUID()}")
        val target = JSONObject.quote(blobUrl)
        val fallback = JSONObject.quote(fallbackZipName?.takeIf { it.endsWith(".zip", true) }.orEmpty())
        var temp: File? = null
        var transferred = false
        fun valid() = active() && web.url == pageUrl
        suspend fun eval(script: String): String? {
            if (!valid()) return null
            return withTimeoutOrNull(10_000L) {
                suspendCancellableCoroutine<String?> { c ->
                    web.evaluateJavascript(script) { raw -> if (c.isActive) c.resume(raw) }
                }
            }
        }
        fun decoded(raw: String?): JSONObject? = runCatching {
            val s = JSONTokener(raw ?: "null").nextValue() as? String ?: return@runCatching null
            JSONObject(s)
        }.getOrNull()
        try {
            val result = run transfer@ {
                val start = eval("""(function(){const u=$target,k=$key;
                    if(location.hostname!=='harne1.tistory.com'||!u.startsWith('blob:'+location.origin+'/'))return false;
                    const list=document.getElementById('viewFileList');
                    if(!list||typeof window.downloadZip!=='function')return false;
                    const all=Array.from(list.querySelectorAll('a'));
                    const a=all.find(x=>x.href===u&&x.download);
                    let name=a&&a.download;
                    if(!name){const x=all.find(e=>['data-href','data-ass','data-smi'].some(y=>e.getAttribute(y)===u));
                       if(x){const ext=x.getAttribute('data-ass')===u?'.ass':x.getAttribute('data-smi')===u?'.smi':null;
                       const child=ext?Array.from(x.querySelectorAll('a')).find(e=>e.download&&e.download.toLowerCase().endsWith(ext)):null;
                       name=ext?(child&&child.download):x.download;}}
                    if(!name)name=$fallback;if(!name)return false;
                    const s={status:'wait',name:name};window[k]=s;
                    fetch(u).then(r=>{if(!r.ok)throw Error();return r.blob()}).then(b=>{
                       if(b.size<=0||b.size>$available)throw Error();s.blob=b;s.status='ready';s.size=b.size;
                    }).catch(()=>s.status='error');return true;
                })()""")
                if(start!="true") { event("marker_or_anchor_missing"); return@transfer null }
                event("viewer_download_verified")
                var meta: JSONObject? = null
                val metaDeadline = SystemClock.elapsedRealtime() + 30_000L
                while(valid() && SystemClock.elapsedRealtime() < metaDeadline) {
                    val state=decoded(eval("""(function(){const s=window[$key];return JSON.stringify(s?{status:s.status,name:s.name,size:s.size}:{});})()"""))
                        ?: return@transfer null
                    when(state.optString("status")) {"ready" -> {meta=state;break}; "wait" -> delay(50); else -> return@transfer null}
                }
                val m=meta ?: return@transfer null
                val name=m.optString("name").substringAfterLast('/').substringAfterLast('\\')
                val size=m.optLong("size",0L)
                if(name.substringAfterLast('.').lowercase(Locale.ROOT) !in extensions || name.isBlank() || size <= 0 || size > available) {
                    event("unsupported_name_or_size");return@transfer null
                }
                withContext(Dispatchers.IO){temp=File.createTempFile("anissia-winpng-", ".tmp",ctx.cacheDir)}
                val output=temp ?: return@transfer null
                var offset=0L
                while(offset<size) {
                    if(!valid())return@transfer null
                    val length=minOf(CHUNK.toLong(),size-offset).toInt()
                    val started=eval("""(function(){const s=window[$key];if(!s||s.status!=='ready')return false;
                        s.part=null;s.partError=false;const r=new FileReader();r.onload=()=>{s.part=String(r.result).split(',',2)[1]};r.onerror=()=>{s.partError=true};
                        r.readAsDataURL(s.blob.slice($offset,${offset+length}));return true;})()""")
                    if(started!="true")return@transfer null
                    var chunk: ByteArray?=null
                    val partDeadline = SystemClock.elapsedRealtime() + 10_000L
                    while(valid() && SystemClock.elapsedRealtime() < partDeadline) {
                        val state=decoded(eval("""(function(){const s=window[$key];return JSON.stringify(s?{part:s.part,error:s.partError}: {error:true});})()""")) ?: return@transfer null
                        if(state.optBoolean("error"))return@transfer null
                        if(!state.isNull("part")) {chunk=runCatching{Base64.decode(state.getString("part"),Base64.DEFAULT)}.getOrNull();break};delay(20)
                    }
                    val bytes=chunk?.takeIf{it.size==length} ?: return@transfer null
                    val written=withContext(Dispatchers.IO){if(ctx.cacheDir.usableSpace < reserve+length.toLong())false else {output.appendBytes(bytes);true}}
                    if(!written)return@transfer null
                    offset+=bytes.size
                }
                if(!valid()||output.length()!=size)return@transfer null
                event("transfer_complete bytes=$size")
                Download(output,name)
            }
            transferred=result!=null
            if(result==null)event("transfer_incomplete")
            result
        } finally {
            if(valid())runCatching {web.evaluateJavascript("delete window[$key];", null)}
            if(!transferred)temp?.delete()
        }
    }
}
