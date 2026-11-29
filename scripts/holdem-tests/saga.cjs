const fs=require('fs'),vm=require('vm'),assert=require('assert');
const harness=fs.readFileSync(__dirname+'/regression.cjs','utf8').split('const run=')[0];
eval(harness+String.raw`
const run=s=>vm.runInContext(s,c);
let checks=0;function check(name,fn){fn();checks++;console.log('PASS',name)}
run("updateUI=()=>{};playSound=()=>{};renderLog=()=>{};tutorial.active=false;practice.active=false;setup={mode:'cash',room:'novice',stack:1000000,sb:5000,bb:10000,blindInterval:8,difficulty:'casual'};game.mode='cash';BIG_BLIND=10000;resetSaga();");
// 一手：Mika(4) 河牌全押，River(2) 跟注，摊牌 River 赢 180 个大盲
function hand(no,winner,loser,amount){
  run("game.handNo="+no+";game.board=[{r:13,s:'♠'},{r:9,s:'♥'},{r:4,s:'♦'},{r:2,s:'♣'},{r:7,s:'♠'}];players.forEach(p=>{p.stack=2000000;p.totalBet=0});"+
    "players["+winner+"].hole=[{r:13,s:'♥'},{r:13,s:'♦'}];players["+loser+"].hole=[{r:7,s:'♣'},{r:2,s:'♦'}];"+
    "currentHistory={startStacks:players.map(p=>p.stack),events:[{kind:'action',seat:"+loser+",action:'raise',target:"+amount+",state:{street:3,players:players.map((p,k)=>({allIn:k==="+loser+"}))}},{kind:'action',seat:"+winner+",action:'call',state:{street:3,players:players.map(p=>({allIn:false}))}}]};"+
    "players["+winner+"].stack+="+amount+";players["+loser+"].stack-="+amount+";sagaRecord(["+winner+","+loser+"])");
}
check('a big pot between two players goes into their ledger and clash history',()=>{
  hand(812,2,4,1800000);
  assert.equal(run('Math.round(sagaNet(2,4))'),180);assert.equal(run('Math.round(sagaNet(4,2))'),-180);
  const t=run('sagaText(4)');
  assert.match(t,/River：交手 1 次，总账你输给他约 180 个大盲（他赢了你很多）/);
  assert.match(t,/第 812 手（新手场）：River（亮 K♥ K♦（三条））赢了 你（河牌全押，亮 7♣ 2♦（两对）） 180 个大盲/);
  assert.match(t,/最惨的一笔：第 812 手（新手场）输了 180 个大盲/);
});
check('the ledger accumulates, small pots count but are not told as stories, and it survives reloads',()=>{
  hand(813,4,2,30000);run('saga=loadSaga()');
  assert.equal(run('Math.round(sagaNet(4,2))'),-177);assert.equal(run("saga.count[pairKey(2,4)]"),2);assert.equal(run("saga.clashes[pairKey(2,4)].length"),1);
});
check('model opponents get it every hand, and the lobby panel shows the feud',()=>{
  run("mindHand={}");assert.match(run('handIntro(4)'),/你和桌上的人/);
  assert.match(run('sagaBrief(4)'),/最大的冤家 River（输给他 177 个大盲）/);
  run('resetHeroRead()');assert.equal(run('sagaText(4)'),'');
});
console.log(checks+' saga groups passed');
`);
