// Kavi 应用工作室 AI 1。模型、授权与计费只由宿主决定；本地不会执行模型建议。
(() => {
  'use strict'
  const host=window.KaviAiNative, pending=new Map()
  function nonce(){
    return Array.from(crypto.getRandomValues(new Uint8Array(16)),n=>n.toString(16).padStart(2,'0')).join('')
  }
  if(host)host.onmessage=event=>{
    let msg
    try{msg=JSON.parse(event.data)}catch{return}
    pending.get(msg?.id)?.receive(msg)
  }
  function cancelAll(){for(const call of [...pending.values()])call.cancel()}
  addEventListener('kaviPause',cancelAll)
  addEventListener('pagehide',cancelAll)

  function request(action,options={}){
    const generate=action==='generate', {signal,onDelta,fallback}=options
    let key=options.requestKey, cancel=()=>{}
    function failure(code,message,possibleCharge=false){
      return Object.assign(new Error(message),{name:'KaviAIError',code,requestKey:key,possibleCharge})
    }
    let task=new Promise((resolve,reject)=>{
      if(signal?.aborted)return reject(failure('cancelled','已取消'))
      if(!host)return reject(failure('unavailable','此环境无法调用模型'))
      const id='a'+nonce()
      let wire
      try{
        const body={id,action}
        if(generate){
          const {model,messages,responseFormat,tools,maxOutputTokens}=options
          if(key==null)key='r'+nonce()
          // 只发送明确传入的消息和函数声明，不读取存档或携带其他选项。
          Object.assign(body,{model,requestKey:key,responseFormat,maxOutputTokens,
            messages:messages.map(({role,content})=>({role,content})),
            tools:tools?.map(({name,description,parameters})=>({name,description,parameters}))})
        }
        wire=JSON.stringify(body)
      }catch{return reject(failure('invalid_request','请检查消息与函数声明是否能转成 JSON'))}
      if(wire.length>48000)return reject(failure('invalid_request','请求过长，请精简消息与函数声明'))

      function clear(){
        if(!pending.delete(id))return false
        clearTimeout(timer)
        signal?.removeEventListener('abort',cancel)
        return true
      }
      function stop(code,message){
        if(!clear())return
        try{host.postMessage(JSON.stringify({id,action:'cancel'}))}catch{}
        reject(failure(code,message,generate))
      }
      cancel=()=>stop('cancelled','已取消')
      // 覆盖授权等待和响应等待。宿主仍有自己的硬超时，不依赖网页计时。
      const timer=setTimeout(()=>stop(generate?'ambiguous':'timeout','宿主未返回结果'),150000)
      signal?.addEventListener('abort',cancel,{once:true})
      let streamed=false
      pending.set(id,{cancel,receive(msg){
        if(msg.type==='delta'){
          streamed=true
          try{onDelta?.(msg.text)}catch{stop('callback_error','处理流式结果失败')}
          return
        }
        if(!clear())return
        if(msg.type==='done'&&msg.result)return resolve(msg.result)
        const {code='protocol_error',message='宿主没有返回有效结果',possibleCharge}=msg.error||{}
        const charged=possibleCharge??(streamed||code==='ambiguous'||code==='cancelled'||code==='protocol_error')
        reject(failure(code,message,generate&&charged))
      }})
      try{host.postMessage(wire)}catch{stop(generate?'ambiguous':'unavailable','宿主通信中断')}
    })
    // 仅在宿主确认未发出请求时走游戏自己的逻辑。失败不重发、不换模型。
    if(action==='models'||(generate&&typeof fallback==='function'))task=task.catch(async error=>{
      if(signal?.aborted||error.possibleCharge||!['unavailable','offline'].includes(error.code))throw error
      if(action==='models')return {models:[],reason:error.code}
      const value=await fallback(error)
      return {local:true,reason:error.code,text:typeof value==='string'?value:value?.text||'',
        json:value?.json,toolCalls:[],usage:null}
    })
    return Object.assign(task,{cancel,requestKey:key})
  }
  const ai=Object.freeze({
    models:()=>request('models'), usage:()=>request('usage'),
    generate:options=>request('generate',options)
  })
  window.KaviAI=ai
  if(window.jack)window.jack.ai=ai
})()
