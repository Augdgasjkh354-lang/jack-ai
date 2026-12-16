(function(G){'use strict';
const W=G.ShWorld,S=G.ShSim,KEY='kavi.shuangliu.fusheng.1',GAME='shuangliu-life';
const eq=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
const sameKeys=(v,src)=>v&&typeof v==='object'&&!Array.isArray(v)&&eq(Object.keys(v).sort(),Object.keys(src).sort());
const num=(n,max=999999999,min=0)=>Number.isSafeInteger(n)&&n>=min&&n<=max;
const text=x=>typeof x==='string'&&x.length<=480;
const known=(o,k)=>typeof k==='string'&&Object.prototype.hasOwnProperty.call(o,k);
function valid(s){
 if(!sameKeys(s,S.start())||!known(W.origins,s.origin)||!known(W.areas,s.area))return false;
 if(!num(s.day,2)||!num(s.month)||!num(s.revision)||!num(s.hp,12)||!num(s.good,100)||!num(s.estate,3))return false;
 if(!Object.keys(W.names).every(k=>num(s[k]))||!Object.keys(W.ranks).every(k=>num(s[k],3))||S.count(s)>S.cap(s))return false;
 if(!sameKeys(s.bonds,W.friends)||!Object.values(s.bonds).every(n=>num(n,12)))return false;
 if(!['newsAt','caseAt','supportAt','examAt'].every(k=>num(s[k],s.month,-1)))return false;
 if(s.letter!==null&&(!sameKeys(s.letter,{to:0,until:0})||!known(W.areas,s.letter.to)||!num(s.letter.until,s.month+1,s.month)))return false;
 return text(s.last)&&Array.isArray(s.log)&&s.log.length<=40&&s.log.every(x=>Array.isArray(x)&&x.length===3&&num(x[0],s.month)&&num(x[1],2)&&text(x[2]));
}
function pack(state){
 if(!valid(state))throw Error('进度校验失败');
 let h=2166136261;const t=JSON.stringify(state);
 for(let i=0;i<t.length;i++)h=Math.imul(h^t.charCodeAt(i),16777619);
 return {game:GAME,v:1,state,checksum:(h>>>0).toString(16)};
}
function open(env,trial=false){
 const native=!!(env.jack||env.kaviFull||env.JackBridge||/\.jack\.local$/.test(env.location&&env.location.hostname||''));
 let memory=null;
 function read(){
   if(trial)return memory;
   if(native){if(!env.jack||typeof env.jack.load!=='function'||typeof env.jack.save!=='function')throw Error('接口缺失');return env.jack.load();}
   const raw=env.localStorage.getItem(KEY);
   if(raw===null)return null;
   const data=JSON.parse(raw);if(data===null)throw Error('无有效记录');return data;
 }
 let saved=read();
 if(saved!==null&&(!saved||saved.game!==GAME||saved.v!==1||!eq(pack(saved.state),saved)))throw Error('存档无效或来自其他版本');
 return {mode:trial?'临时模式，不存档':native?'Kavi 自动存档':'浏览器本地存档',
   restore:()=>saved?saved.state:S.start(),
   commit(next){
    if(next.revision!==(saved?saved.state.revision:0)+1)throw Error('错误的版本序号');
    const record=pack(next);
    if(!eq(saved,read()))throw Error('其他窗口已有新进度');
    if(trial)memory=record;
    else if(native){if(env.jack.save(record)!==true)throw Error('宿主拒绝保存');}
    else env.localStorage.setItem(KEY,JSON.stringify(record));
    if(!eq(record,read()))throw Error('未确认保存');saved=record;return next;
   }};
}
G.ShSave={open,valid,pack,KEY};
})(globalThis);
