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

/** Import the author’s public WinPNG viewer output, manually or during verified post discovery. */
internal object AnissiaWinPng {
    data class Download(val file: File, val name: String)
    private const val CHUNK = 48 * 1024
    private val extensions = setOf("sami", "smi", "srt", "ass", "ssa", "vtt", "zip", "7z", "rar")

    // Use the author's public viewer, not a separate decoder. Only one detached viewer at a time.
    private val viewerLock = kotlinx.coroutines.sync.Mutex()
    fun publicPost(value: String): String? = runCatching {
        val u = URI(value)
        val path = u.path.replaceFirst(Regex("^/m/"), "/")
        if (u.scheme != "https" || !u.host.equals("harne1.tistory.com", true) ||
            u.rawUserInfo != null || u.port !in listOf(-1, 443) || !Regex("/[0-9]+/?").matches(path))
            null else "https://harne1.tistory.com" + path.trimEnd('/')
    }.getOrNull()

    suspend fun collect(ctx: Context, address: String, event: (String) -> Unit,
        consume: suspend (Download) -> Unit) {
        val page = publicPost(address) ?: return
        viewerLock.lock()
        try { withContext(Dispatchers.Main.immediate) {
            val web = WebView(ctx)
            var failed = false
            var dialog = false
            fun active() = !failed && publicPost(web.url.orEmpty()) == page
            suspend fun eval(js: String): String? = withTimeoutOrNull(5_000L) {
                suspendCancellableCoroutine<String?> { c ->
                    web.evaluateJavascript(js) { raw -> if (c.isActive) c.resume(raw) }
                }
            }
            fun json(raw: String?): JSONObject? = runCatching {
                JSONObject(JSONTokener(raw ?: "null").nextValue() as String)
            }.getOrNull()
            suspend fun state(): JSONObject? {
                if (!active()) return null
                return json(eval("""(function(){
                    const list=document.querySelector('#viewFileList'),root=document.querySelector('#winPNG');
                    if(!list||!root||typeof window.downloadZip!=='function')return JSON.stringify({ready:false});
                    const entries=[];
                    for(const a of list.querySelectorAll('a[data-href]')){
                        const row=a.closest('li')||a.parentElement;
                        for(const v of [a.getAttribute('data-ass'),a.getAttribute('data-smi'),a.getAttribute('data-href')]){
                            if(!v||!v.startsWith('blob:'+location.origin+'/'))continue;
                            const direct=Array.from(row.querySelectorAll('a[download]')).find(x=>x.href===v);
                            const name=direct?direct.download:(v===a.getAttribute('data-href')?a.download:'');
                            if(/\.(?:smi|sami|srt|ass|ssa|vtt|zip|7z|rar)$/i.test(name))entries.push({url:v,name:name});
                        }
                    }
                    const images=Array.from(document.querySelectorAll('#content img')).filter(i=>{
                        try{return new URL(i.src).pathname.toLowerCase().endsWith('.png')}catch(e){return false}
                    });
                    return JSON.stringify({ready:true,busy:root.classList.contains('progress')||!!list.querySelector('a.processing'),
                        images:images.length,entries:entries});
                })()"""))
            }
            try {
                web.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    javaScriptCanOpenWindowsAutomatically = false
                    setSupportMultipleWindows(false)
                    userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                }
                web.webViewClient = object : android.webkit.WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean =
                        request.isForMainFrame && publicPost(request.url.toString()) != page
                    override fun onReceivedError(view: WebView, request: android.webkit.WebResourceRequest, error: android.webkit.WebResourceError) {
                        if(request.isForMainFrame) { failed=true; event("page_error code=" + error.errorCode) }
                    }
                    override fun onReceivedHttpError(view: WebView, request: android.webkit.WebResourceRequest, response: android.webkit.WebResourceResponse) {
                        if(request.isForMainFrame) { failed=true; event("page_http code=" + response.statusCode) }
                    }
                    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                        failed=true; event("renderer_gone"); return true
                    }
                }
                web.webChromeClient = object : android.webkit.WebChromeClient() {
                    override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String, result: android.webkit.JsPromptResult): Boolean {
                        dialog=true; result.cancel(); return true
                    }
                    override fun onJsAlert(view: WebView, url: String, message: String, result: android.webkit.JsResult): Boolean {
                        dialog=true; result.confirm(); return true
                    }
                    override fun onJsConfirm(view: WebView, url: String, message: String, result: android.webkit.JsResult): Boolean {
                        dialog=true; result.cancel(); return true
                    }
                }
                // Detached WebViews have no layout by default.
                web.measure(android.view.View.MeasureSpec.makeMeasureSpec(1280, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(900, android.view.View.MeasureSpec.EXACTLY))
                web.layout(0,0,1280,900)
                event("page_start")
                web.loadUrl(page)
                val images = withTimeoutOrNull(25_000L) {
                    while(!failed) {
                        val snap=state()
                        if(snap?.optBoolean("ready")==true && snap.optInt("images")>0) return@withTimeoutOrNull snap.optInt("images")
                        delay(250)
                    }
                    0
                } ?: 0
                event("viewer_ready images=$images")
                val used=hashSetOf<String>()
                for(index in 0 until images) {
                    if(!active())break
                    dialog=false
                    if(eval("""(function(){
                        const list=document.querySelector('#viewFileList');
                        const images=Array.from(document.querySelectorAll('#content img')).filter(i=>{
                            try{return new URL(i.src).pathname.toLowerCase().endsWith('.png')}catch(e){return false}
                        });
                        if(!list||!images[$index])return false;
                        list.replaceChildren();images[$index].click();return true;
                    })()""")!="true")break
                    val files=withTimeoutOrNull(60_000L) {
                        while(active()&&!dialog) {
                            val snap=state()
                            val entries=snap?.optJSONArray("entries")
                            if(snap?.optBoolean("busy")==false && entries!=null && entries.length()>0)
                                return@withTimeoutOrNull entries
                            delay(250)
                        }
                        null
                    }
                    if(files==null) { event("image_result index=$index dialog=$dialog success=false"); if(dialog)continue else break }
                    event("image_result index=$index entries=" + files.length())
                    for(i in 0 until files.length()) {
                        if(!active())break
                        val item=files.optJSONObject(i)?:continue
                        val url=item.optString("url")
                        if(!used.add(url))continue
                        val rendered=web.url?:break
                        val result=download(ctx,web,url,rendered,null,{active()&&!dialog},event)?:continue
                        try { consume(result) } finally { withContext(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.NonCancellable) { result.file.delete() } }
                    }
                }
            } finally {
                runCatching { web.stopLoading() }
                runCatching { web.destroy() }
                event("page_end")
            }
        } } finally { viewerLock.unlock() }
    }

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
