package com.jack.ai.ui

import com.jack.ai.bench.BenchChrome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File

/** 真正的 SDK，模拟 WebView 的消息通道。无模型、无网络。 */
class StudioAiSdkTest {
    @Test fun sdkRoutesEventsAndNeverReissuesAnUncertainCall() = runBlocking {
        val chrome = BenchChrome.startOrNull()
        assumeNotNull(chrome)
        val js = listOf(File("src/main/assets/games"), File("app/src/main/assets/games")).first { it.isDirectory }
        val ai = File(js, "ai-v1.js").readText()
        requireNotNull(chrome).use { browser ->
            browser.open("about:blank").use { tab ->
                assertEquals("0|本地", tab.string("""
                    (async()=>{
                      window.jack={};
                      $ai;
                      const list=await jack.ai.models();
                      const answer=await jack.ai.generate({fallback:()=>'本地'});
                      return list.models.length+'|'+answer.text
                    })()
                """.trimIndent()))
                assertEquals("甲乙|2|8|offline|ambiguous|cancelled|generate,generate,generate,generate,cancel", tab.string("""
                    (async()=>{
                      const sent=[], host=window.KaviAiNative={postMessage:s=>sent.push(JSON.parse(s))};
                      $ai;
                      ${File(js, "sdk-v1.js").readText()};
                      const options={model:'chosen',messages:[{role:'user',content:'库存',save:'不外发'}],
                        requestKey:'trade_0000000001',fallback:()=>({text:'离线建议'})};
                      function emit(id,msg){host.onmessage({data:JSON.stringify({id,...msg})})}
                      let text='';
                      const p=KaviGame.ai.generate({...options,onDelta:s=>text+=s});
                      const req=sent[0];
                      if(req.model!==options.model||req.requestKey!==options.requestKey||'save' in req.messages[0])throw Error('请求字段');
                      emit(req.id,{type:'delta',text:'甲'});emit(req.id,{type:'delta',text:'乙'});
                      emit(req.id,{type:'done',result:{toolCalls:[{name:'suggest',arguments:{count:2}}],usage:{totalTokens:8}}});
                      emit(req.id,{type:'delta',text:'忽略'});
                      const result=await p;
                      const a=KaviAI.generate({...options,requestKey:undefined});
                      emit(sent[1].id,{type:'error',error:{code:'offline'}});
                      const b=jack.ai.generate({...options,requestKey:undefined});
                      emit(sent[2].id,{type:'error',error:{code:'ambiguous',possibleCharge:true}});
                      const c=jack.ai.generate({...options,requestKey:undefined});
                      c.cancel();c.cancel();
                      if(sent[3].id!==sent[4].id||sent[1].requestKey===sent[2].requestKey)throw Error('请求串线');
                      return [text,result.toolCalls[0].arguments.count,result.usage.totalTokens,(await a).reason,
                        await b.catch(e=>e.code), await c.catch(e=>e.code),sent.map(v=>v.action)].join('|')
                    })()
                """.trimIndent()))
            }
        }
    }
}
