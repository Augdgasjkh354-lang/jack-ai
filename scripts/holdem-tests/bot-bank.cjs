const fs=require('fs'),vm=require('vm'),assert=require('assert');
const harness=fs.readFileSync(__dirname+'/regression.cjs','utf8').split('const run=')[0];
eval(harness+String.raw`
const run=s=>vm.runInContext(s,c);
let checks=0;function check(name,fn){fn();checks++;console.log('PASS',name)}
run("updateUI=()=>{};playSound=()=>{};renderLog=()=>{};updateHistoryButton=()=>{};takeAiTurn=()=>{};startDealAnimation=()=>{};tutorial.active=false;practice.active=false;");
const sit=()=>run("setup={mode:'cash',room:'novice',stack:1000000,sb:5000,bb:10000,blindInterval:8,difficulty:'casual'};game.mode='cash';CASH_BUYIN=1000000;startMatch()");

check('opponents sit down with twice the standard buy-in taken from 1000亿 savings',()=>{
  sit();
  for(let i=1;i<6;i++){const st=run('players['+i+'].stack+players['+i+'].totalBet');assert.equal(st,2000000);assert.equal(run('bank.savings['+i+']'),100000000000-2000000)}
  assert.equal(run('game.handNo'),1);
});
check('hand numbers and opponent stacks carry over to the next session',()=>{
  run("game.handOver=true;players[2].stack=3500000;players[2].totalBet=0;saveBotStacks();bank.hands=game.handNo=57;saveBank();bank=loadBank()");
  sit();
  assert.equal(run('game.handNo'),58);assert.equal(run('players[2].stack+players[2].totalBet'),3500000);
});
check('a busted opponent tops up to the target, a short one only sometimes',()=>{
  run("game.handOver=true;players.forEach(resetPlayerForHand);players[3].stack=0;players[4].stack=900000;var oldR=Math.random;Math.random=()=>.9;autoRebuyBots();Math.random=oldR");
  assert.equal(run('players[3].stack'),2000000);assert.equal(run('players[4].stack'),900000);
  run("var oldR=Math.random;Math.random=()=>.1;autoRebuyBots();Math.random=oldR");assert.equal(run('players[4].stack'),2000000);
});
check('model opponents are told the hand number and that they are rich',()=>{
  run("mindHand={}");const t=run('handIntro(1)');assert.match(t,/第 \d+ 手/);assert.match(t,/储蓄账户还有 \d+(\.\d+)?亿/);
  assert.match(run('MIND_GUIDE'),/1000 亿/);
});
check('training never touches the bank',()=>{
  const before=run('JSON.stringify(bank)');run("tutorial.active=true;setup={mode:'cash',stack:1000,sb:10,bb:20,blindInterval:8,difficulty:'casual'};game.mode='cash';CASH_BUYIN=1000;startMatch();tutorial.active=false");
  assert.equal(run('JSON.stringify(bank)'),before);assert.equal(run('game.handNo'),1);
});
console.log(checks+' bot bank groups passed');
`);
