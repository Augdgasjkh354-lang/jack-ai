'use strict'
const $=s=>document.querySelector(s)
const G=KaviGame, saves=G.saves()
const ports=['橘湾','松岬','蓝礁','霞浦']
const goods=['蜜橘','香木','海盐','花茶'],icons=['🍊','🪵','🧂','🍵']
const people=['阿梨','森叔','青禾','茶婆婆']
const weather=['晴朗','顺风','阵雨','晚霞'],fees=[8,4,15,8]
const tabs=['集市','航线','委托','船厂','航志'], marks=['◈','⚓','✉','⚒','☷']
const demand=[[11,32,23,40],[28,15,37,31],[24,33,13,44],[32,38,31,18]]
function start(){
  return {day:1,port:0,coins:120,hold:[0,0,0,0],level:0,sail:0,rep:0,weather:0,
    seed:17,visits:[1,0,0,0],actors:people.map((name,i)=>({name,trust:0,want:(i+1)%4,amount:2,memory:[]})),
    log:['接手小帆船，带着 120 枚金币来到橘湾。'],muted:false}
}
let s=saves.read()||start(),tab=0,busy=false,notice,saveError=false
let talking=false
const total=()=>s.hold.reduce((a,b)=>a+b,0)
const capacity=()=>6+3*s.level
const fee=()=>Math.max(0,fees[s.weather]-s.sail*3)
const price=(p,i,day=s.day)=>Math.max(6,demand[p][i]+((day*7+p*13+i*5+s.seed)%9)-4)
const sell=(i)=>price(s.port,i)-2
const target=()=>s.coins>=1000&&s.rep>=3
const unlocked=i=>i!==3||s.rep>=2
function message(t){
  $('#toast').textContent=t;$('#toast').hidden=false
  clearTimeout(notice)
  notice=setTimeout(()=>$('#toast').hidden=true,2200)
}
function record(text){
  s.log.unshift('第 '+s.day+' 天 · '+text)
  s.log.length=Math.min(36,s.log.length)
}
function store(){
  saveError=!saves.write(s)
  if(saveError)message('未能保存，请退出并重新打开')
}
function tap(){G.haptic();G.play(570,.085)}
function button(text,fn,style='',disabled=false){
  const b=document.createElement('button')
  b.textContent=text;b.disabled=disabled;b.className=style
  b.onclick=()=>{if(!busy){tap();fn()}}
  return b
}
function el(tag,cls='',html=''){
  const e=document.createElement(tag);e.className=cls;e.innerHTML=html;return e
}
function panel(title){
  const sheet=$('#sheet')
  sheet.replaceChildren(el('h2','',title))
  if(!$('dialog').open)$('dialog').showModal()
  return sheet
}
function closeSheet(){$('dialog').close()}
$('#close').onclick=closeSheet
function confirmAction(title,text,fn){
  const sheet=panel(title)
  sheet.append(el('p','',text),button('确认',()=>{closeSheet();fn()},'dark full'))
}
function padButton(i){
  if(busy)return
  const modal=$('dialog').open
  if(i===1){if(modal)closeSheet();else settings();return}
  if(!modal&&(i===14||i===15)){switchTab((tab+(i===15?1:4))%5);return}
  const choices=Array.from(document.querySelectorAll(modal?'dialog button:enabled':'article button:enabled'))
  const focus=choices.indexOf(document.activeElement)
  if(i===0){choices[Math.max(0,focus)]?.click();return}
  if(i===12||i===13)choices[focus<0?0:(focus+choices.length+(i===12?-1:1))%choices.length]?.focus()
}
function dock(){harbor($('canvas'),s.port,s.weather,s.level,false)}
function switchTab(i){tab=i;render();window.scrollTo(0,0)}
function render(){
  G.mute(s.muted)
  $('#place').textContent=ports[s.port]+' · '+(busy?'在途':'靠港')
  $('#weather').textContent=weather[s.weather]+' · 航费 '+fee()
  $('#meters').innerHTML=[['航期',s.day+' 天'],['金币',s.coins],['货舱',total()+'/'+capacity()],['声望','★ '+s.rep]]
    .map(([k,v])=>'<div><small>'+k+'</small><strong>'+v+'</strong></div>').join('')
  const goal=$('#goal')
  goal.innerHTML=saveError?'存档失败 · 请重新打开':(s.result?'自由航行 · '+s.result:'18 天内攒够 1000 金币和 3 星')+
    '<progress max="100" value="'+(Math.min(70,s.coins*.07)+Math.min(30,s.rep*10))+'"></progress>'
  goal.onclick=guide
  $('nav').replaceChildren(...tabs.map((label,i)=>{
    const b=button(label,()=>switchTab(i),i===tab?'chosen':'',busy)
    b.prepend(el('span','',marks[i]));return b
  }))
  const area=$('article')
  area.replaceChildren()
  if(busy){area.append(el('h2','','正在穿越海峡…'));return}
  ;[market,routes,orders,yard,journal][tab](area)
}
function guide(){
  const sheet=panel('航海手册')
  sheet.append(el('p','','每座港口都有便宜的特产。先在橘湾买蜜橘，再去松岬卖出。航线页列出明天的预计售价。'))
  sheet.append(el('p','','出航或打工会过去一天。阵雨航费贵，顺风便宜。每次交委托得 1 星，2 星解锁霞浦。'))
  sheet.append(el('p','','第 18 天结束时需要持有 1000 金币和 3 星声望。提前达成也能赢。结算后可以继续自由贸易。'))
  sheet.append(el('p','','每次交易、抵港和升级后自动保存。手动存档可随时回到过去。'))
}
function commit(){
  if(!s.result&&(target()||s.day>18)){
    s.result=target()?'群岛首席商人':'初航结束'
    record(s.result)
    panel(s.result).append(el('p','','你在 '+s.day+' 天里持有 '+s.coins+' 金币，赢得 '+s.rep+' 星声望。可继续自由航行或在设置中重新出发。'))
  }
  store();render()
}
function trade(i,n){
  const p=n>0?price(s.port,i):sell(i)
  if(total()+n>capacity()||s.hold[i]+n<0||s.coins-n*p<0)return
  s.coins-=p*n;s.hold[i]+=n
  const event=(n>0?'买入':'卖出')+goods[i]+' × '+Math.abs(n)+'，'+Math.abs(p*n)+' 金币'
  record(event);G.remember(s.actors[s.port],event)
  commit()
}
function market(area){
  area.append(el('h2','',ports[s.port]+'集市'))
  if(s.day===1)area.append(el('p','note','先买蜜橘，去松岬卖出。留 '+fee()+' 枚金币付航费。点目标条查看航海手册。'))
  goods.forEach((name,i)=>{
    const buy=price(s.port,i)
    const row=el('div','row card','<div class="ico">'+icons[i]+'</div><div class="grow"><h3>'+name+(i===s.port?' · 特产':'')+'</h3><small>持有 '+s.hold[i]+' 箱</small></div>')
    row.append(button('买 '+buy,()=>trade(i,1),'gold',s.coins<buy||total()>=capacity()),
      button('卖 '+sell(i),()=>trade(i,-1),'',!s.hold[i]))
    area.append(row)
  })
  area.append(button('下一站 · 查看航线',()=>switchTab(1),'dark full'))
}
function nextDay(){
  s.day++
  s.seed=(s.seed*73+19)%997
  s.weather=s.seed%4
  for(const [i,a] of s.actors.entries()){
    if(s.day%5===0&&i!==s.port){
      a.want=(i+1+(s.seed+i)%3)%4
      a.amount=2+(s.seed+i)%2
    }
  }
}
function sail(p){
  if(!unlocked(p)||s.coins<fee()||p===s.port)return
  busy=true;render()
  G.play(330,.45)
  harbor($('canvas'),s.port,s.weather,s.level,true,()=>{
    const cost=fee()
    s.coins-=cost
    s.port=p;s.visits[p]++
    nextDay()
    record('到达'+ports[p]+'，支付航费 '+cost)
    G.remember(s.actors[p],'第'+s.day+'天，第'+s.visits[p]+'次见面')
    busy=false;tab=0;dock();commit();G.play(880,.45)
  })
}
function routes(area){
  area.append(el('h2','','航线 · 每程一天'),el('small','','明日预计卖价已计入交易费，抵达后可交付当地委托。'))
  ports.forEach((port,p)=>{
    if(p===s.port)return
    const a=s.actors[p],card=el('div','card')
    const row=el('div','row','<h3>'+port+'</h3>')
    row.append(button(unlocked(p)?'出航 · '+fee():'需 2 星',()=>sail(p),'dark',!unlocked(p)||s.coins<fee()))
    const tomorrow=(s.seed*73+19)%997
    const prices=goods.map((_,i)=>icons[i]+' '+(demand[p][i]+((s.day+1)*7+p*13+i*5+tomorrow)%9-6))
    card.append(row,el('p','prices',prices.join('　')),el('small','','委托 · '+goods[a.want]+' × '+a.amount))
    area.append(card)
  })
  area.append(button('在码头打工一天 · +22 金币',()=>{
    s.coins+=22;nextDay();record('码头帮工，赚到 22 金币');dock();commit()
  },'full'))
}
function orders(area){
  const a=s.actors[s.port],i=a.want,n=a.amount,reward=(demand[s.port][i]+12)*n+a.trust*3
  const tip='我正缺'+goods[i]+'，去'+ports[i]+'买最划算。'+(a.trust?'上次的货不错，这次再加点报酬。':'')
  area.append(el('h2','',a.name+'的委托'),el('p','','第 '+s.visits[s.port]+' 次到访 · 已合作 '+a.trust+' 次'))
  const card=el('div','card','<h3>'+icons[i]+' '+goods[i]+' × '+n+'</h3><p>“'+tip+'”</p><small>船上有 '+s.hold[i]+' 箱</small>')
  card.append(button('交货 · +'+reward+' 金币 / +1 星',()=>{
    s.hold[i]-=n;s.coins+=reward;s.rep++;a.trust++
    const event='交付'+goods[i]+' × '+n+'，收入 '+reward+' 金币'
    G.remember(a,event);record(event)
    a.want=(s.port+1+(a.trust+s.seed)%3)%4;a.amount=2+(a.trust%3)
    commit()
  },'dark full',s.hold[i]<n))
  area.append(card,el('h2','','往来记录'))
  for(const text of a.memory.slice(-3).reverse())area.append(el('p','',text))
  if(!a.memory.length)area.append(el('p','','我们还没有交易过。'))
  if(window.KaviDevice?.canAsk()){
    area.append(button('请'+a.name+'给个建议 · 调用一次模型',async()=>{
      if(talking)return
      talking=true
      const sheet=panel('码头闲谈')
      const reply=el('p','','正在询问…');sheet.append(reply)
      reply.textContent=await G.speak(a,{port:ports[s.port],天气:weather[s.weather],需求:goods[i],船上:s.hold,现金:s.coins},tip)
      talking=false
    },'full'))
  }
}
function yard(area){
  area.append(el('h2','','船厂改装'))
  for(const [key,title,base,blurb] of [['level','扩建货舱',90,'每次增加 3 箱容量'],['sail','换装风帆',65,'每次减少 3 金币航费']]){
    const n=s[key],cost=base*(n+1)
    const card=el('div','card','<h3>'+title+'　'+n+' / 3</h3><p>'+blurb+'</p>')
    card.append(button(n===3?'已满级':'升级 · '+cost+' 金币',()=>{
      s.coins-=cost;s[key]++;record(title+'，花费 '+cost);dock();commit()
    },'full gold',n===3||s.coins<cost))
    area.append(card)
  }
}
function journal(area){
  area.append(el('h2','','船长航志'),el('p','note',ports.map((p,i)=>p+' '+s.visits[i]).join(' · ')))
  const log=el('div','card');log.id='log'
  for(const line of s.log)log.append(el('p','',line))
  area.append(log)
}
function settings(){
  if(busy)return
  const sheet=panel('船长室')
  const row=el('div','row')
  row.append(button(s.muted?'开启音效':'关闭音效',()=>{s.muted=!s.muted;G.mute(s.muted);store();settings()}),
    button('运行诊断',diagnostics),button('玩法',guide))
  sheet.append(row,el('h2','','手动存档'))
  for(let i=1;i<=3;i++){
    const slot=saves.read(i)
    const row=el('div','row card','<div class="grow">档位 '+i+'<br><small>'+(slot?'第 '+slot.day+' 天 · '+slot.coins+' 金':'空白')+'</small></div>')
    const write=()=>{if(saves.write(s,i))settings();else panel('保存失败').append('请检查空间和其他窗口。')}
    row.append(button('保存',()=>slot?confirmAction('覆盖档位 '+i+'？','原来的手动进度会被替换。',write):write()),
      button('读取',()=>confirmAction('读取档位 '+i+'？','将替换自动进度。',()=>{s=slot;tab=0;dock();commit()}),'dark',!slot))
    sheet.append(row)
  }
  sheet.append(el('small','',saveError?'自动保存失败':'自动保存 · '+(saves.time()?new Date(saves.time()).toLocaleString():'暂无记录')),
    button('重新开局',()=>confirmAction('重新开局？','会替换自动进度，保留三个手动档位。',()=>{s=start();tab=0;dock();commit()}),'full'))
}
function diagnostics(){
  const sheet=panel('运行诊断'),stats=G.stats()
  sheet.append(el('p','','场景 · '+stats.scene),el('p','','最近一秒 · '+stats.fps+' FPS / '+stats.slow+' 次帧间隔超过 34 毫秒'),
    el('p','','场景缓存 · '+stats.assets+' 项'),el('p','','安卓宿主 Java 堆 · '+(stats.heap==null?'不可用':stats.heap+' MiB')),
    el('small','','帧率来自网页动画回调。堆用量不含网页渲染进程和 GPU。'),button('刷新',diagnostics,'full'),
    button('测试 WebGL 2',()=>{sheet.append(el('p','',G.probe3D()?'三角形绘制及像素验证通过':'当前环境不支持，继续使用 2D 渲染'))},'full'))
}
$('#settings').onclick=settings
addEventListener('kaviPause',()=>{if(!busy&&!saveError)store()})
addEventListener('keydown',e=>{
  if(busy||$('dialog').open)return
  if(e.key==='ArrowRight'||e.key==='ArrowLeft')switchTab((tab+(e.key==='ArrowRight'?1:4))%5)
})
dock();store();render()
