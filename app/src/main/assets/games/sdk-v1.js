// Kavi Game 1 · 独立应用的离线运行库
(() => {
  'use strict'
  const host = window.KaviDevice
  const clone = v => JSON.parse(JSON.stringify(v))
  const stats = {fps:0, slow:0, frames:0, assets:0, scene:'', paused:false}
  let sound, muted=false, current, frame, previous, elapsed=0, carry=0, samples=0, over=0
  let hidden=document.hidden, suspended=false
  const shared = new Map()
  function release(item) {
    item.data?.close?.()
    if (item.data instanceof HTMLImageElement) item.data.removeAttribute('src')
    shared.delete(item.key)
    stats.assets=shared.size
  }
  function trim(){
    for(const item of shared.values()) if(!item.refs)release(item)
    current?.scene.trim?.()
  }
  // 带引用计数的场景资源。切场景后才完成的加载也必须释放。
  function resources(){
    const used=new Set(), controllers=new AbortController()
    function load(type,path){
      const key=type+':'+path
      if(controllers.signal.aborted) return Promise.reject(Error('场景已卸载'))
      let item=shared.get(key)
      if(!item){
        item={key,refs:0}
        shared.set(key,item)
        stats.assets=shared.size
        item.promise=(async()=>{
          if(type==='image'){
            const img=new Image()
            img.src=path
            await img.decode()
            item.data=img
          }else{
            const res=await fetch(path)
            if(!res.ok)throw Error('资源加载失败 '+path)
            if(type==='sound') item.data=await audio().decodeAudioData(await res.arrayBuffer())
            else item.data=await res.json()
          }
          if(!item.refs && shared.get(key)===item)release(item)
          return item.data
        })().catch(e=>{if(shared.get(key)===item)release(item);throw e})
      }
      if(!used.has(item)){used.add(item);item.refs++}
      return item.promise
    }
    return {
      signal:controllers.signal,
      image:p=>load('image',p), json:p=>load('json',p), sound:p=>load('sound',p),
      close(){
        controllers.abort()
        for(const item of used)if(--item.refs===0 && item.data && shared.get(item.key)===item)release(item)
        used.clear()
      }
    }
  }
  function audio(){
    if(!sound)sound=new AudioContext()
    if(sound.state==='suspended'&&!stats.paused)sound.resume()
    return sound
  }
  const voices=new Set()
  function play(note,seconds=.14,volume=.07){
    if(muted||stats.paused||!window.AudioContext||voices.size>=12)return
    const ctx=audio(), gain=ctx.createGain(), t=ctx.currentTime
    const source=typeof note==='number'?ctx.createOscillator():ctx.createBufferSource()
    if(typeof note==='number')source.frequency.value=note
    else {source.buffer=note;seconds=note.duration}
    gain.gain.value=Math.min(1,Math.max(.0001,volume))
    gain.gain.exponentialRampToValueAtTime(.0001,t+seconds)
    source.connect(gain).connect(ctx.destination)
    voices.add(source)
    source.onended=()=>{voices.delete(source);source.disconnect();gain.disconnect()}
    source.start();source.stop(t+seconds)
  }
  function stopVoices(){for(const voice of voices)voice.stop();voices.clear()}
  function pauseState(){
    const paused=hidden||suspended
    if(stats.paused===paused)return
    stats.paused=paused
    previous=undefined
    if(paused){stopVoices();current?.scene.pause?.();trim()}
    else current?.scene.resume?.()
  }
  addEventListener('kaviPause',()=>{suspended=true;pauseState()})
  addEventListener('kaviResume',()=>{suspended=false;pauseState()})
  addEventListener('kaviTrim',trim)
  document.addEventListener('visibilitychange',()=>{hidden=document.hidden;pauseState()})
  const buttons=new Set()
  function input(){
    const pad=Array.from(navigator.getGamepads?.()||[]).find(Boolean)
    const next=new Set()
    pad?.buttons.forEach((b,i)=>{if(b.pressed)next.add(i)})
    for(const i of next)if(!buttons.has(i))current?.scene.button?.(i)
    buttons.clear();next.forEach(i=>buttons.add(i))
    return pad
  }
  function loop(t){
    frame=requestAnimationFrame(loop)
    if(stats.paused||!current)return
    const dt=previous===undefined?0:Math.max(0,t-previous)
    previous=t
    samples++;stats.frames++;elapsed+=dt
    if(dt>34)over++
    if(elapsed>=1000){
      stats.fps=Math.round(samples*1000/elapsed);stats.slow=over
      elapsed=samples=over=0
    }
    carry+=Math.min(dt,100)
    const owner=current, pad=input()
    while(carry>=1000/60&&current===owner){
      carry-=1000/60
      owner.scene.step?.(1/60,pad)
    }
    if(current===owner)owner.scene.draw?.(t,carry*60/1000)
  }
  function scene(name,init){
    current?.scene.exit?.()
    current?.assets.close()
    stopVoices()
    const assets=resources()
    current={assets,scene:{}}
    stats.scene=name
    carry=0
    previous=undefined
    current.scene=init(assets)||{}
    if(!frame)frame=requestAnimationFrame(loop)
  }
  function canvas(node,w,h){
    const scale=Math.min(2,devicePixelRatio||1)
    node.width=Math.round(w*scale);node.height=Math.round(h*scale)
    const ctx=node.getContext('2d')
    ctx.scale(node.width/w,node.height/h)
    ctx.imageSmoothingEnabled=false
    return {ctx,point(e){
      const r=node.getBoundingClientRect()
      return {x:(e.clientX-r.left)*w/r.width,y:(e.clientY-r.top)*h/r.height}
    }}
  }
  function particles(limit=128){
    const items=[]
    return {
      emit(x,y,vx,vy,life){
        if(items.length<limit)items.push({x,y,vx,vy,life})
      },
      clear(){items.length=0},
      step(dt,gravity=0){
        for(let i=items.length-1;i>=0;i--){
          const p=items[i]
          p.life-=dt
          if(p.life<=0){items.splice(i,1);continue}
          p.vy+=gravity*dt;p.x+=p.vx*dt;p.y+=p.vy*dt
        }
      },
      draw(ctx,color){
        ctx.fillStyle=color
        for(const p of items)ctx.fillRect(Math.round(p.x),Math.round(p.y),2,2)
      }
    }
  }
  function saves(){
    const data=jack.load()||{}
    const slots=data.kaviSlots||(data.kaviSlots={})
    return {
      read(id='auto'){return slots[id]?clone(slots[id].state):null},
      time(id='auto'){return slots[id]?.time||0},
      write(state,id='auto'){
        if(!['auto','1','2','3'].includes(String(id)))throw Error('存档编号无效')
        const prior=slots[id]
        slots[id]={time:Date.now(),state:clone(state)}
        if(!jack.save(data)){slots[id]=prior;return false}
        return true
      }
    }
  }
  function remember(actor,event){
    actor.memory=[...(actor.memory||[]),String(event).slice(0,180)].slice(-8)
  }
  async function speak(actor,world,fallback){
    try{
      const answer=await jack.ask(JSON.stringify({name:actor.name,history:actor.memory,world}),
        {keep:false,max:100,system:'扮演商港的居民。根据自己的历史与行情给船长一句建议，中文不超过45字，不要虚构价格。'})
      return answer.trim().slice(0,100)||fallback
    }catch{return fallback}
  }
  // 实际绘制带深度测试的三角形并回读中心像素，释放临时上下文。
  function probe3D(){
    const c=document.createElement('canvas');c.width=c.height=16
    const gl=c.getContext('webgl2',{antialias:false})
    if(!gl)return false
    try{
      const p=gl.createProgram()
      for(const [type,src] of [[gl.VERTEX_SHADER,'in vec3 pos;void main(){gl_Position=vec4(pos,1.0);}'],
        [gl.FRAGMENT_SHADER,'precision mediump float;out vec4 color;void main(){color=vec4(0.,1.,0.,1.);}']]){
        const s=gl.createShader(type)
        gl.shaderSource(s,'#version 300 es\n'+src);gl.compileShader(s);gl.attachShader(p,s)
      }
      gl.linkProgram(p);if(!gl.getProgramParameter(p,gl.LINK_STATUS))return false
      gl.useProgram(p);gl.enable(gl.DEPTH_TEST)
      gl.bindBuffer(gl.ARRAY_BUFFER,gl.createBuffer())
      gl.bufferData(gl.ARRAY_BUFFER,new Float32Array([-1,-1,0,1,-1,.3,0,1,-.3]),gl.STATIC_DRAW)
      const binding=gl.getAttribLocation(p,'pos')
      gl.enableVertexAttribArray(binding);gl.vertexAttribPointer(binding,3,gl.FLOAT,false,0,0)
      gl.clear(gl.COLOR_BUFFER_BIT|gl.DEPTH_BUFFER_BIT);gl.drawArrays(gl.TRIANGLES,0,3)
      const pixel=new Uint8Array(4)
      gl.readPixels(8,8,1,1,gl.RGBA,gl.UNSIGNED_BYTE,pixel)
      return pixel[1]===255
    }finally{gl.getExtension('WEBGL_lose_context')?.loseContext()}
  }
  window.KaviGame=Object.freeze({
    version:1,scene,canvas,particles,saves,remember,speak,play,probe3D,
    mute(value){muted=value;if(value)stopVoices()},
    haptic(){if(!stats.paused)host?.tick()},
    stats:()=>({...stats,heap:host?.heapMiB()??null}),
    move(body,dt){body.vx+=(body.ax||0)*dt;body.vy+=(body.ay||0)*dt;body.x+=body.vx*dt;body.y+=body.vy*dt},
    touches:(a,b)=>a.x<b.x+b.w&&a.x+a.w>b.x&&a.y<b.y+b.h&&a.y+a.h>b.y
  })
})()
