(function(G){'use strict';
const W=G.ShWorld,S=G.ShSim,A=G.ShSave,book=document.getElementById('game');
// 全屏宿主在右上角留有暂停按钮，日期不占它的触区。
if(G.kaviFull)book.classList.add('kavi-full');
const escape=t=>String(t).replace(/[&<>"']/g,k=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'})[k]);
const btn=(id,body,cls='',off=false)=>'<button type="button" data-id="'+id+'" class="'+cls+'"'+(off?' disabled':'')+'>'+body+'</button>';
const row=(id,title,sub='',off=false,cls='')=>btn(id,'<span><b>'+title+'</b>'+(sub?'<small>'+sub+'</small>':'')+'</span><i>›</i>','row '+cls,off);
const section=(name,extra='')=>'<div class="section"><b>'+name+'</b><small>'+extra+'</small></div>';
const note=t=>'<p class="note">'+t+'</p>';
const line=(name,value)=>'<div class="line"><span>'+name+'</span><b>'+value+'</b></div>';
const medallion=(k,t)=>'<div class="stat"><span>'+k+'</span><b>'+t+'</b></div>';
const current=s=>S.titles(s).join(' · ')||W.origins[s.origin][0];
let s,store,tab,spot,popup,error,lastCommit=-Infinity;
function init(demo=false){
 error=false;popup=null;spot='';tab='map';
 try{store=A.open(G,demo);s=store.restore();}catch(_){error=true;}
 render();
}
function header(){
 const d=S.date(s);
 return '<header><div class="title"><h1>双柳浮生</h1>'+btn('tab:profile',d.age+' 岁 · '+(S.titles(s)[0]||W.origins[s.origin][0])+' ›','role')+
   '<div class="date">'+W.seasons[d.season]+' · '+d.label+'</div></div><div class="bar">'+medallion('钱',s.coin+' 贯')+medallion('米',s.rice+' 袋')+
   medallion('体力',s.hp+'/12')+medallion('行囊',S.count(s)+'/'+S.cap(s))+'</div></header>';
}
function intro(){
 return '<div class="intro">'+section('想过怎样的日子？','无主线 · 兼修不限')+
 '<p>点地图上的地名，直接出发。每月三旬，远行、读书、做买卖都由你安排。</p>'+
 '<div class="tags">'+btn('origins','换个出身','primary')+btn('tab:profile','看看晋升路线','light')+'</div></div>';
}
function actionRow(x){
 const actual={...x.d};if(actual.hp>0)actual.hp=Math.min(actual.hp,12-s.hp);if(actual.good>0)actual.good=Math.min(actual.good,100-s.good);
 const stat=x.id==='exam'?'答对晋级 · 钱 −2':S.effects(actual),value=x.why?'暂不可用：'+x.why:[stat,x.info].filter(Boolean).join(' ｜ ');
 return row('act:'+x.id,x.title,value,!!x.why,x.id==='travel'||x.id==='deliver'?'strong':'');
}
function mapPanel(){
 let html='<div class="mapline"><b>'+W.areas[s.area].name+'</b><small>点击地名 · 每次行动一旬</small>'+btn('month','歇到下月 ›','month')+'</div>'+
   G.ShAtlas.map(s,spot)+'<div class="skillstrip">'+[['学识',s.study],['公绩',s.service],['医理',s.healing],['民心',s.good]].map(([k,v])=>'<span>'+k+' <b>'+v+'</b></span>').join('')+'</div>';
 let controls='';
 if(spot){
   const p=W.places[spot],opts=S.options(s,spot);
   controls=section(p[0],p[1]);
   if(spot==='market'||spot==='fair'){
     controls+='<div class="prices">对岸收价按当前月估算。每次最多购入 '+(3+s.merchant)+' 件，可整批卖出。</div>';
     for(const [g,n] of Object.entries(W.goods)){
       const px=S.price(s,g),dest=S.price(s,g,W.areas[s.area].other);
       const buy=opts.find(o=>o.id==='buy.'+g),sell=opts.find(o=>o.id==='sell.'+g);
       controls+='<div class="goods"><div><b>'+n+' × '+s[g]+'</b><small>对岸收 '+dest.sell+' 贯/件</small></div>'+
         btn('act:'+buy.id,'买 '+(buy.why?'':buy.d[g]+' 件')+'<small>'+(buy.why||-buy.d.coin+' 贯')+'</small>','deal',!!buy.why)+
         btn('act:'+sell.id,'全卖<small>'+(sell.why||'得 '+sell.d.coin+' 贯')+'</small>','deal sell',!!sell.why)+'</div>';
     }
   }
   controls+=opts.filter(x=>!x.id.includes('.')).map(actionRow).join('');
 }else if(s.revision===0)controls=intro();
 else controls='<div class="callout">'+section(W.areas[s.area].saying)+note('点上方地名查看行动。逛同一区不耗时，过河要一旬。')+
   '<div class="tags">'+btn('tab:profile','我的生涯','primary')+btn('tab:news','当地见闻','light')+'</div></div>';
 return html+'<div class="wrap">'+controls+note('每月耗米 1 袋，体力恢复 3。缺米按 3 贯结算，不足可赊。')+'</div>';
}
function profile(){
 const sites={school:['白鹭书院','功名',s.study+' 学识','生员可授课赚钱，进士可兴办公学。'],office:['县署','仕途',s.service+' 公绩','任职可领俸、开堂议事，主簿起可调度公帑。'],merchant:['长街市集','行商',s.sold+' 件已售','开铺扩充背篓，提升单次进货量和月入。'],doctor:['济安堂','行医',s.healing+' 医理 · '+s.care+' 诊次','出师可坐堂看诊，坐堂医可下乡义诊。']};
 let html=section(W.origins[s.origin][0]+'出身',S.date(s).age+' 岁 · '+W.areas[s.area].name)+note('身份可以并行。点路线前往所在建筑。若人在云溪乡，请先渡河。');
 if(s.revision===0)html+=btn('origins','行动前可更换出身','light full');
 for(const [k,[site,n,ach,desc]] of Object.entries(sites)){
   const x=S.promotion(s,k),land={school:'academy',office:'court',merchant:'market',doctor:'clinic'}[k];
   html+=btn('visit:'+land,'<div class="route-name"><b>'+n+' · '+W.ranks[k][s[k]]+'</b><small>'+ach+'</small></div><div class="ranks">'+W.ranks[k].slice(1).map((title,i)=>'<span class="'+(i<s[k]?'earned':'')+'">'+title+'</span>').join('')+'</div>'+
     '<div class="req">'+(x?'下一阶：'+x.target:'已至本卷最高阶')+'</div><small>'+desc+'</small><strong>'+site+' ›</strong>','route');
 }
 return '<div class="wrap">'+html+section('家宅与公账')+line('家业', ['旧宅','菜圃','织机','大宅'][s.estate])+line('欠款',s.debt+' 贯')+line('公帑',s.fund+' 贯')+line('背篓',Object.entries(W.goods).map(([k,v])=>v+' '+s[k]).join(' · '))+
   '<div class="tags">'+btn('visit:home','回家看看','light')+btn('tab:log','过往四十笔','light')+'</div></div>';
}
function friends(){
 return '<div class="wrap">'+section('故交',s.supportAt===s.month?'本月已托过人':'本月可托一人')+
 note('拜访一次加 2 点情分。相助不耗时，每次用 3 点。')+
 Object.entries(W.friends).map(([k,v])=>{
   const where=Object.keys(W.places).filter(p=>W.places[p][3]===k).filter(p=>!['ferry','ford'].includes(p));
   const id=where.find(p=>W.areas[s.area].places.includes(p))||where[0];
   return '<article>'+section(v[0]+' · '+v[1],'情分 '+s.bonds[k]+'/12')+'<p>“'+v[2]+'”</p>'+
     '<div class="tags">'+(id?btn('visit:'+id,W.places[id][0]+' ›','light'):btn('visit:'+ (s.area==='city'?'ferry':'ford'),'去渡头 ›','light'))+
     btn('ask:'+k,'相助 · '+W.names[v[3]]+' +'+v[4],'primary',s.bonds[k]<3||s.supportAt===s.month)+'</div></article>';
 }).join('')+'</div>';
}
function news(){
 const key=S.news(s),e=W.news[key];
 let body=section('四方见闻','可忽略 · 不影响过月');
 if(s.letter){
   body+='<article>'+section('捎一封家书','余 '+(s.letter.until-s.month+1)+' 个月，含本月')+
     '<p>到'+W.areas[s.letter.to].name+'的渡口交付，逾期自动取消，不扣钱。</p>'+
     btn('visit:'+(s.area==='city'?'ferry':'ford'),'前往渡口 ›','primary full')+'</article>';
 }
 if(e){
   const why=S.reason(s,e[3]);
   body+='<article>'+section(e[0],key==='letter'?'接单不耗时':'参与用一旬')+
     '<p>'+e[1]+'</p>'+note(why||S.effects(e[3]))+
     '<div class="tags">'+btn('news:'+key,e[2],'primary',!!why)+btn('ignore:'+key,'略过，不耗时','light')+'</div></article>';
 }else body+=note('本月已处理。继续在地图活动，下月自有新消息。');
 body+=section('行事历')+line('二、八月','县试 · 学识 4')+line('四、十月','乡试 · 学识 10')+line('六、十二月','会试 · 学识 18')+
    note('考试须逐级参加。题目答错不晋级，可在下个考期重试。')+btn('tab:log','查看个人行迹','light full');
 return '<div class="wrap">'+body+'</div>';
}
function log(){
 return '<div class="wrap">'+section('个人行迹','只记近 40 笔')+btn('tab:profile','返回生涯','light full')+
   (s.log.length?s.log.slice().reverse().map(([month,day,t])=>'<article>'+section(S.date({month,day}).label)+'<p>'+escape(t)+'</p></article>').join(''):note('尚未落笔。'))+'</div>';
}
function sheet(){
 if(!popup)return '';
 let body='';
 if(popup.id==='origins')body=section('选个出身','仅首次行动前可选')+note('出身只改开局条件，不锁定路线。选定后便以此出身开始。')+
   Object.entries(W.origins).map(([k,[n,t,d]])=>row('origin:'+k,n,t+' '+S.effects(d))).join('');
 else if(popup.id==='month')body=section('歇到下月？')+note('将用完剩下 '+(3-s.day)+' 旬，正常结算家用、收入和见闻期限。')+btn('endMonth','确认过月','primary full');
 else{
    const x=S.options(s,spot).find(o=>o.id===popup.id),question=x.question;
    body=section(x.title,popup.id==='exam'?'答题耗 2 贯':'公帑 '+s.fund+' · 民心 '+s.good)+'<p>'+question[0]+'</p>'+
       question[1].map((text,i)=>{const d=popup.id==='hearing'?S.hearingEffects(s)[i]:{};const why=S.reason(s,d);return row('answer:'+i,text,why||S.effects(d),!!why);}).join('');
 }
 return '<div class="veil"><div class="sheet" role="dialog" aria-modal="true">'+body+btn('cancel','返回，不耗时','light full')+'</div></div>';
}
function render(keep=false){
 const y=window.scrollY;
 if(error){book.innerHTML='<div class="wrap">'+section('存档暂不可用')+note('无法读取或未能核对最新进度，已暂停写入。请关闭其他窗口再重读；临时试玩不改原档。')+btn('reload','重新读档','primary full')+btn('trial','临时试玩','light full')+'</div>';return;}
 const tabs=[['map','舆图'],['profile','生涯'],['friends','故交'],['news','见闻'+(S.news(s)||s.letter?' ·':'')]];
 book.innerHTML=header()+'<div class="content">'+(s.last?'<div class="last" role="status">'+escape(s.last)+'</div>':'')+
  ({map:mapPanel,profile,friends,news,log}[tab])()+'<div class="footer">'+store.mode+(store.mode.startsWith('临时')?'':' · 每次行动后保存')+'</div></div>'+
  '<nav>'+tabs.map(([id,t])=>btn('tab:'+id,t,id===tab?'current':'')).join('')+'</nav>'+sheet();
 window.scrollTo(0,keep?y:0);
 if(popup)Array.from(book.children).filter(el=>!el.classList.contains('veil')).forEach(el=>el.inert=true);
}
function doIt(id,answer){
 const before=s,after=S.action(before,{p:spot,id,answer});
 s=store.commit(after);popup=null;lastCommit=performance.now();
 if(s.area!==before.area)spot=s.area==='city'?'ferry':'ford';
 if(id==='origin'){tab='map';spot='';}
 render();
}
function openPlace(id){
 const here=W.areas[s.area].places;
 spot=here.includes(id)?id:s.area==='city'?'ferry':'ford';tab='map';render();
}
book.addEventListener('click',e=>{
 const target=e.target.closest('[data-id]');if(!target||target.disabled||!book.contains(target))return;
 const [cmd,arg]=target.dataset.id.split(':');
 if(cmd==='reload'||cmd==='trial')return init(cmd==='trial');
 if(cmd==='tab'){tab=arg;return render();}
 if(cmd==='cancel'){popup=null;return render(true);}
 if(cmd==='origins'||cmd==='month'){popup={id:cmd};return render(true);}
 if(cmd==='place'||cmd==='visit')return openPlace(arg);
 if(e.isTrusted&&performance.now()-lastCommit<150)return;
 try{
   if(cmd==='answer')return doIt(popup.id,Number(arg));
   if(cmd==='act'){
     if(['exam','hearing'].includes(arg)){popup={id:arg};return render(true);}
     return doIt(arg);
   }
   doIt(cmd,arg);
 }catch(_){error=true;popup=null;render();}
});
document.addEventListener('keydown',e=>{if(e.key==='Escape'&&popup){popup=null;render(true);}});
init();
})(globalThis);
