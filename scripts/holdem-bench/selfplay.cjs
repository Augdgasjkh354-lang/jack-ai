// 德州扑克规则 AI 自对战评测（不进 CI，手动跑）：
//   node scripts/holdem-bench/selfplay.cjs [手数=2000] [场次=expert]
// 复式对局：同一副牌打两遍——一遍五个座位全用旧 AI，一遍随机一个座位换成新 AI（aiV2），
// 比这个座位两遍的输赢差，抵掉牌运。结果是新 AI 每 100 手多赢多少个大盲（bb/100），带 95% 置信区间。
// 新旧开关是页面里的 aiV2(index)，这里按座位改写它。
const fs=require('fs'),vm=require('vm');
const HANDS=+process.argv[2]||2000,ROOM=process.argv[3]||'expert';
const html=fs.readFileSync(process.env.HOLDEM_HTML||__dirname+'/../../app/src/main/assets/games/texas-holdem.html','utf8');
let script=html.match(/<script>\s*([\s\S]*?)<\/script>/)[1];
script=script.replaceAll('if(players[0].stack<=0){game.matchOver=true','if(!globalThis.SIM&&players[0].stack<=0){game.matchOver=true');
const nodes=new Map(),storage=new Map(),timers=[];
function el(){return{classList:{add(){},remove(){},contains(){return false},toggle(){}},style:{},dataset:{},value:'40',innerHTML:'',textContent:'',addEventListener(){},setAttribute(){},querySelectorAll(){return[]},querySelector(){return null},appendChild(){},closest(){return null}}}
const c=vm.createContext({SIM:true,crypto:require('node:crypto').webcrypto,console,location:{protocol:'file:'},document:{body:el(),getElementById:id=>{if(!nodes.has(id))nodes.set(id,el());return nodes.get(id)},querySelectorAll:()=>[],addEventListener(){},createElement:el},window:{matchMedia:()=>({matches:true})},localStorage:{getItem:k=>storage.get(k)||null,setItem:(k,v)=>storage.set(k,v),removeItem:k=>storage.delete(k)},setTimeout:f=>{timers.push(f);return timers.length},setInterval:()=>0,clearInterval(){},clearTimeout(){},confirm:()=>true,alert(){},Event:function(){},performance});
vm.runInContext(html.match(/<script id="poker-math">([\s\S]*?)<\/script>/)[1],c);
vm.runInContext(script.slice(0,script.lastIndexOf('  updateSoundButton();\n  updateHistoryButton();')),c);
const run=s=>vm.runInContext(s,c);
run(`updateUI=()=>{};playSound=()=>{};showResultFx=()=>{};renderLog=()=>{};updateHistoryButton=()=>{};updateEconomyUI=()=>{};takeAiTurn=()=>{};checkpoint=()=>{};
startDealAnimation=()=>{game.dealing=false;continueFlow(game.bbIndex)};recordBotPublicAction=()=>{};recordBotCompletedHand=()=>{};maybeBanter=()=>{};speak=()=>{};
addLog=()=>{};finalizeHandHistory=()=>{};
var V2=new Set();if(typeof aiV2==='function')aiV2=i=>V2.has(i);
var rngState=1;function rng(){rngState=(Math.imul(rngState,1664525)+1013904223)>>>0;return rngState/4294967296}
var mrState=1;Math.random=()=>{mrState^=mrState<<13;mrState>>>=0;mrState^=mrState>>>17;mrState^=mrState<<5;mrState>>>=0;return mrState/4294967296};
shuffle=arr=>{for(let i=arr.length-1;i>0;i--){const j=Math.floor(rng()*(i+1));[arr[i],arr[j]]=[arr[j],arr[i]]}return arr};
const r=ROOMS['${ROOM}'];setup={mode:'cash',room:r.id,stack:r.bb*100,sb:r.sb,bb:r.bb,blindInterval:8,difficulty:r.difficulty};game.mode='cash';
CASH_BUYIN=r.bb*100;CASH_SB=r.sb;CASH_BB=r.bb;SMALL_BLIND=r.sb;BIG_BLIND=r.bb;tutorial.active=true;botReads=emptyBotReads();`);
// 教程开关只为了不碰存档和资金；规则 AI 的难度看 setup.difficulty
run(`isTraining=()=>true;useBank=()=>false;`);
const recording=run('typeof currentHistory')!=='undefined';
async function playHand(seed,dealer,v2seat){
  run(`rngState=${seed};mrState=(${seed}^0x9e3779b9)>>>0||1;V2=new Set(${v2seat?`[${v2seat}]`:''});players.forEach(p=>{p.stack=p.seat===0?0:BIG_BLIND*100});players[0].isHero=true;game.handOver=true;game.dealerIndex=${dealer};game.handNo=${seed%100000};aiEquityCache=null;newHand()`);
  let guard=0;
  while(!run('game.handOver')){
    if(++guard>400)throw new Error('stuck');
    if(timers.length){timers.shift()();continue}
    const i=run('game.actorIndex');if(i===null||i===undefined){if(timers.length)continue;throw new Error('no actor')}
    run(`if(game.street>0)aiEquityCache={key:equityKey(${i}),value:PokerMath.equity(equitySnapshot(${i},Math.round(220*aiDifficulty().samples)))}`);
    const m=run(`(()=>{const m=decideAI(${i});return JSON.stringify(m)})()`);const mv=JSON.parse(m);
    await run(`applyAction(${i},'${mv.type}',${mv.target??'undefined'})`);
  }
  while(timers.length)timers.shift()();
  return run('players.map(p=>p.stack)');
}
(async()=>{
  const bb=run('BIG_BLIND'),start=bb*100,diffs=[];let t0=Date.now();
  for(let h=0;h<HANDS;h++){
    const seed=(h*2654435761+12345)>>>0,dealer=1+(h%5),k=1+Math.floor(((h*7919)%997)/997*5);
    const base=await playHand(seed,dealer,0),test=await playHand(seed,dealer,k);
    diffs.push(((test[k]-start)-(base[k]-start))/bb);
    if((h+1)%500===0)report(h+1);
  }
  report(HANDS,true);
  function report(n,final){const d=diffs.slice(0,n),m=d.reduce((a,b)=>a+b,0)/n,sd=Math.sqrt(d.reduce((a,b)=>a+(b-m)**2,0)/(n-1)),ci=1.96*sd/Math.sqrt(n);
    console.log(`${final?'结果':'进度'} ${n} 手（${ROOM}）：新 AI 比旧 AI 多赢 ${(m*100).toFixed(1)} bb/100，95% 区间 ±${(ci*100).toFixed(1)}（${((Date.now()-t0)/1000).toFixed(0)} 秒）`)}
})().catch(e=>{console.error(e);process.exit(1)});
