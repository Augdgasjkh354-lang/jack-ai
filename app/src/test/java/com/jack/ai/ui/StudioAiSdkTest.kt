package com.jack.ai.ui

import com.jack.ai.bench.BenchChrome
import com.jack.ai.bench.BenchTab
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File

/** 真正的 SDK，模拟 WebView 的消息通道。无模型、无网络。 */
class StudioAiSdkTest {
    private val js = listOf(File("src/main/assets/games"), File("app/src/main/assets/games")).first { it.isDirectory }
    private val ai = File(js, "ai-v1.js").readText()
    private val game = File(js, "sdk-v1.js").readText()

    private fun withTab(test: suspend (BenchTab) -> Unit) = runBlocking {
        val chrome = BenchChrome.startOrNull()
        assumeNotNull(chrome)
        requireNotNull(chrome).use { browser -> browser.open("about:blank").use { test(it) } }
    }

    @Test fun sdkRoutesEventsAndNeverReissuesAnUncertainCall() = withTab { tab ->
        assertEquals("0|本地", tab.string("""
            (async()=>{
              window.jack={};
              $ai;
              const list=await jack.ai.models();
              const answer=await jack.ai.generate({fallback:()=>'本地'});
              return list.models.length+'|'+answer.text
            })()
        """.trimIndent()))
        assertEquals(
            "甲乙|2|8|offline|ambiguous|cancelled:false|cancelled:false|cancelled:true|" +
                "generate,generate,generate,generate,cancel,generate,cancel,generate,cancel",
            tab.string("""

            (async()=>{
              const sent=[], host=window.KaviAiNative={postMessage:s=>sent.push(JSON.parse(s))};
              $ai;
              $game;
              const grace=[], set=window.setTimeout.bind(window);
              window.setTimeout=(fn,ms)=>ms===750?(grace.push(fn),0):set(fn,ms);
              const options={model:'chosen',messages:[{role:'user',content:'库存',save:'不外发'}],
                requestKey:'trade_0000000001',fallback:()=>({text:'离线建议'})};
              function emit(id,msg){host.onmessage({data:JSON.stringify({id,...msg})})}
              let text='';
              const p=KaviGame.ai.generate({...options,onDelta:s=>text+=s});
              const req=sent[0];
              if(req.model!==options.model||req.requestKey!==options.requestKey||'save' in req.messages[0]||req.wantsDeltas!==true)throw Error('请求字段');
              emit(req.id,{type:'delta',text:'甲'});emit(req.id,{type:'delta',text:'乙'});
              emit(req.id,{type:'done',result:{toolCalls:[{name:'suggest',arguments:{count:2}}],usage:{totalTokens:8}}});
              emit(req.id,{type:'delta',text:'忽略'});
              const result=await p;
              const a=KaviAI.generate({...options,requestKey:undefined});
              emit(sent[1].id,{type:'error',error:{code:'offline'}});
              const b=jack.ai.generate({...options,requestKey:undefined});
              emit(sent[2].id,{type:'error',error:{code:'ambiguous',possibleCharge:true}});
              const c=jack.ai.generate({...options,requestKey:undefined,onDelta:s=>text+=s});
              c.cancel();c.cancel();
              emit(sent[3].id,{type:'delta',text:'停止后忽略'});
              emit(sent[3].id,{type:'error',error:{code:'cancelled',possibleCharge:false}});
              const notSent=jack.ai.generate({...options,requestKey:undefined});
              notSent.cancel();
              emit(sent[5].id,{type:'error',error:{code:'offline',possibleCharge:false}});
              const d=jack.ai.generate({...options,requestKey:undefined});
              d.cancel();
              grace.pop()(); // 没有宿主回执，不等真实计时器
              if(sent[3].id!==sent[4].id||sent[1].requestKey===sent[2].requestKey||sent[1].wantsDeltas!==false)throw Error('请求串线');
              const stopped=e=>e.code+':'+e.possibleCharge;
              return [text,result.toolCalls[0].arguments.count,result.usage.totalTokens,(await a).reason,
                await b.catch(e=>e.code), await c.catch(stopped),await notSent.catch(stopped),await d.catch(stopped),sent.map(v=>v.action)].join('|')
            })()
        """.trimIndent()))
    }

    @Test fun errorBeforeDeepPayloadAndGrantsOnlyOnExplicitSelection() = withTab { tab ->
        assertEquals("invalid_request:false|合法|grant_expired|1|generate,generate,models", tab.string("""
            (async()=>{
              const sent=[], host=window.KaviAiNative={postMessage:s=>sent.push(JSON.parse(s))};
              window.jack={};
              $ai;
              function emit(i,msg){host.onmessage({data:JSON.stringify({id:sent[i].id,...msg})})}
              function schema(n){
                let p={type:'object'};
                while(n--)p={type:'object',properties:{a:p}};
                return [{name:'suggest',parameters:p}];
              }
              const options={model:'chosen',messages:[{role:'user',content:String.fromCharCode(92,34)+'{['}],
                fallback:()=>'不会自动重试'};
              const blocked=await jack.ai.generate({...options,tools:schema(11)}).catch(e=>e.code+':'+e.possibleCharge);
              if(sent.length)throw Error('过深参数已发到宿主');
              const accepted=jack.ai.generate({...options,tools:schema(10)});
              emit(0,{type:'done',result:{text:'合法'}});
              const expired=jack.ai.generate(options);
              emit(1,{type:'error',error:{code:'grant_expired',possibleCharge:false}});
              const reason=await expired.catch(e=>e.code);
              if(sent.length!==2)throw Error('过期后 SDK 不应自动授权');
              const chosen=jack.ai.models({reselect:true});
              if(sent[2].reselect!==true)throw Error('没有转发明确重选要求');
              emit(2,{type:'done',result:{models:[{id:'new'}]}});
              return [blocked,(await accepted).text,reason,(await chosen).models.length,sent.map(v=>v.action)].join('|');
            })()
        """.trimIndent()))
    }

    @Test fun roleAdviceRequiresExplicitModelKeyAndFilterWithoutRestoringLegacyCalls() = withTab { tab ->
        assertEquals("离线|invalid_request|补货|离线|denied|1|generate,generate,generate", tab.string("""
            (async()=>{
              const sent=[], host=window.KaviAiNative={postMessage:s=>sent.push(JSON.parse(s))};
              let legacy=0;
              window.jack={ask(){legacy++;return Promise.reject(Error('旧接口已关闭'))}};
              $ai;
              $game;
              function emit(i,msg){host.onmessage({data:JSON.stringify({id:sent[i].id,...msg})})}
              const actor={name:'商人',privateNote:'不发送'}, world={stock:2,save:'不发送'}, local='离线';
              const prior=await KaviGame.speak(actor,world,local);
              const filter=(a,w)=>({name:a.name,stock:w.stock}), options={model:'chosen',requestKey:'restock_00000001',filter};
              const invalid=await KaviGame.speak(actor,world,local,{...options,requestKey:undefined}).catch(e=>e.code);
              const advice=KaviGame.speak(actor,world,local,options);
              const req=sent[0];
              if(req.requestKey!==options.requestKey||req.model!==options.model||
                req.messages[1].content!==JSON.stringify({name:'商人',stock:2}))throw Error('角色接口没有过滤数据');
              emit(0,{type:'done',result:{text:'补货'}});
              const offline=KaviGame.speak(actor,world,local,{...options,requestKey:'restock_00000002'});
              emit(1,{type:'error',error:{code:'offline',possibleCharge:false}});
              const denied=KaviGame.speak(actor,world,local,{...options,requestKey:'restock_00000003'});
              emit(2,{type:'error',error:{code:'denied',possibleCharge:false}});
              return [prior,invalid,await advice,await offline,await denied.catch(e=>e.code),legacy,sent.map(v=>v.action)].join('|');
            })()
        """.trimIndent()))
    }
}
