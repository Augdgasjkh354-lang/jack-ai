package com.jack.ai.ui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.net.URI
import java.util.Locale
import kotlin.math.roundToInt

/** 只注入工作室的隔离页。页面启动时监听错误，检查/授权截图期间才采样，不读取正文、存档或输入值。 */
internal object StudioDiagnostics {
    val script = """<script>
(function(){
  const errors=[], failed=[], intervals=[];
  function record(list,text){if(list.length<8 && list.indexOf(text)<0)list.push(text)}
  function path(raw){
    if(!raw)return '入口';
    try{
      const u=new URL(raw,location.href);
      if(u.protocol==='https:' && u.origin===location.origin)return u.pathname.slice(0,96);
    }catch(_){}
    return '外部或内嵌资源';
  }
  function kind(e){
    try{
      const name=e && e.name;
      if(['Error','TypeError','ReferenceError','RangeError','SyntaxError','URIError','EvalError','DOMException'].includes(name))return name;
    }catch(_){}
    return '异常';
  }
  addEventListener('error',e=>{
    const t=e.target;
    if(t && t!==window && t.tagName){
      const src=t.currentSrc||t.src||(t.href && (t.href.baseVal||t.href));
      record(failed,t.tagName.slice(0,16)+' 加载失败：'+path(src));
    }else record(errors,'JS '+kind(e.error)+' '+path(e.filename)+':'+(e.lineno||0)+':'+(e.colno||0));
  },true);
  addEventListener('unhandledrejection',e=>record(errors,'Promise 未处理：'+kind(e.reason)));
  addEventListener('securitypolicyviolation',e=>record(failed,'内容策略拦截：'+path(e.blockedURI)));
  let request=null, last=null, until=0, gl;
  function stop(){
    if(request!==null)cancelAnimationFrame(request);
    request=null;
    last=null;
  }
  function tick(t){
    if(last!==null && t>last){
      if(intervals.length===240)intervals.shift();
      intervals.push(t-last);
    }
    last=t;
    request=t<until ? requestAnimationFrame(tick) : null;
  }
  addEventListener('kaviPause',stop);
  document.addEventListener('visibilitychange',()=>{if(document.hidden)stop()});
  function start(){
    stop();
    intervals.length=0;
    until=performance.now()+12000;
    if(window.requestAnimationFrame)request=requestAnimationFrame(tick);
  }
  function probe(name){
    try{
      const c=document.createElement('canvas');
      c.width=c.height=1;
      const g=c.getContext(name);
      if(!g)return false;
      const ok=!g.isContextLost(), ext=g.getExtension('WEBGL_lose_context');
      if(ext)ext.loseContext();
      return ok;
    }catch(_){return null}
  }
  function read(){
    stop();
    if(!gl)gl=[probe('webgl'),probe('webgl2')];
    const v=window.visualViewport;
    return {w:innerWidth,h:innerHeight,vw:v && v.width,vh:v && v.height,dpr:devicePixelRatio,
      gl1:gl[0],gl2:gl[1],intervals:intervals.slice(),errors:errors.slice(),failed:failed.slice()};
  }
  Object.defineProperty(window,'__kaviStudioProbe',{value:Object.freeze({start,read})});
})();
</script>""".replace('\n', ' ') // 不额外改变草稿脚本的行号
    const val start = "window.__kaviStudioProbe && window.__kaviStudioProbe.start()"
    const val read = "window.__kaviStudioProbe && window.__kaviStudioProbe.read()"

    /** WebView 回调里只保留工作室相对路径；不回传外站、查询串、片段或 data URL。 */
    fun resource(raw: String?): String = runCatching {
        val uri = URI(raw.orEmpty().substringBefore('?').substringBefore('#').take(512))
        if (uri.scheme == "https" && uri.host?.startsWith("a-") == true && uri.host.endsWith(".jack.local"))
            uri.rawPath.take(96).ifBlank { "/" } else "外部或内嵌资源"
    }.getOrDefault("未知资源")

    class Report(val summary: String, val errors: List<String>, val failed: List<String>)

    fun parse(raw: String?): Report {
        val o = runCatching { Json.parseToJsonElement(raw.orEmpty().take(16384)) as? JsonObject }.getOrNull()
            ?: return Report("渲染诊断不可用", emptyList(), emptyList())
        fun number(key: String) = (o[key] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it > 0 }
        fun size(w: String, h: String): String {
            val width = number(w) ?: return "未知"
            val height = number(h) ?: return "未知"
            return "${width.roundToInt()}×${height.roundToInt()}"
        }
        fun gl(key: String) = when ((o[key] as? JsonPrimitive)?.booleanOrNull) {
            true -> "可用"
            false -> "无法创建"
            null -> "未知"
        }
        fun issues(key: String) = (o[key] as? JsonArray).orEmpty().take(8).mapNotNull {
            (it as? JsonPrimitive)?.content?.take(140)?.replace('\n', ' ')?.replace('\r', ' ')
        }
        val gaps = (o["intervals"] as? JsonArray).orEmpty().takeLast(240)
            .mapNotNull { (it as? JsonPrimitive)?.doubleOrNull?.takeIf { ms -> ms.isFinite() && ms > 0 } }
            .sorted()
        val timing = if (gaps.isEmpty()) "rAF 无有效帧间隔，FPS 未知" else {
            val mean = gaps.average()
            String.format(Locale.ROOT, "rAF 采样 %d 个间隔，%.1f FPS，平均 %.1f ms、P95 %.1f ms、最长 %.1f ms",
                gaps.size, 1000 / mean, mean, gaps[(gaps.size * 95 - 1) / 100], gaps.last())
        }
        val summary = "视口 ${size("w", "h")} CSS px，可见 ${size("vw", "vh")}，DPR ${number("dpr") ?: "未知"}；" +
            "WebGL 1 ${gl("gl1")}、WebGL 2 ${gl("gl2")}；$timing"
        return Report(summary, issues("errors"), issues("failed"))
    }
}
