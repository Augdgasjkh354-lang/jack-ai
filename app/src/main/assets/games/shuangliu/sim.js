(function(G){'use strict';
const W=G.ShWorld,has=(o,k)=>Object.prototype.hasOwnProperty.call(o,k);
const keys=Object.keys(W.names);
const set=(s,d)=>{for(const [k,v] of Object.entries(d)){
 if(!has(W.names,k)||!Number.isSafeInteger(v))throw Error('数值错误');
 s[k]=Math.min(({hp:12,good:100})[k]||999999999,s[k]+v);if(s[k]<0)throw Error('数值不足');
}};
const blank=ks=>Object.fromEntries(ks.map(k=>[k,0]));
function start(origin='common'){
 if(!has(W.origins,origin))throw Error('身世无效');
 const s={...blank(keys),origin,area:'city',month:0,day:0,revision:0,coin:18,rice:5,hp:12,good:50,fund:8,
   bonds:blank(Object.keys(W.friends)),newsAt:-1,caseAt:-1,supportAt:-1,examAt:-1,letter:null,last:'',log:[]};
 set(s,W.origins[origin][2]);return s;
}
function date(s){
 const m=s.month%12;
 return {year:Math.floor(s.month/12)+1,season:Math.floor(m/3),month:m+1,age:18+Math.floor(s.month/12),
   label:'第'+(Math.floor(s.month/12)+1)+'年 · '+W.months[m]+' · '+['上','中','下'][s.day]+'旬'};
}
const count=s=>s.cloth+s.tea+s.herb;
const cap=s=>6+s.merchant*3;
const price=(s,g,area=s.area)=>{
 const base={tea:[7,2],cloth:[3,8],herb:[5,2]}[g][area==='city'?0:1], i=Object.keys(W.goods).indexOf(g);
 const adjustment=(s.month*(i+2)+Math.floor(s.month/3)+i)%3-1;
 const buy=Math.max(2,base+adjustment);
 return {buy,sell:buy-1};
};
const signed=(k,v)=>W.names[k]+(v>0?' +':' −')+Math.abs(v);
const effects=d=>Object.entries(d).filter(x=>x[1]).map(([k,v])=>signed(k,v)).join(' · ');
const stock=s=>({tea:s.tea,cloth:s.cloth,herb:s.herb});
const nextExam=s=>s.school===3?[]:[[2,8],[4,10],[6,12]][s.school];
function news(s){
 if(s.newsAt===s.month)return null;
 if(s.month%4===0&&!s.letter)return 'letter';
 if(s.healing>=4&&s.month%5===3)return 'doctor';
 if(s.area==='vale'&&s.month%3===1)return 'flood';
 return ['fair','poem','auction','play','flood','fair','play'][(s.month+Math.floor(s.month/12))%7];
}
function titles(s){return Object.keys(W.ranks).filter(k=>s[k]>0).map(k=>W.ranks[k][s[k]]);}
function promotion(s,k){
 const r=s[k];if(r>=3)return null;
 const need=(msg,yes)=>yes?'':msg;
 if(k==='school'){
   const n=[4,10,18][r],m=nextExam(s),level=['县试','乡试','会试'][r];
   return {id:'exam',title:level+' · 取'+W.ranks[k][r+1],target:'学识 '+n+'，每年 '+m.join('、')+' 月',fee:2,
     reason:need('已参加本月考试',s.examAt!==s.month)||need(m.join('、')+' 月开考',m.includes(s.month%12+1))||need('学识需 '+n,s.study>=n)};
 }
 if(k==='office'){
   const n=[4,12,24][r],book=[0,4,8][r],score=[0,45,55][r];
   return {id:'office',title:'应选 · '+W.ranks[k][r+1],target:'公绩 '+n+(r?'，学识 '+book+'，民心 '+score:''),fee:0,
      reason:need('公绩需 '+n,s.service>=n)||need('学识需 '+book,s.study>=book)||need('民心需 '+score,s.good>=score)};
 }
 if(k==='merchant'){
   const n=[4,12,24][r],fee=[8,18,32][r];return {id:'licence',title:'置业 · '+W.ranks[k][r+1],target:'卖出 '+n+' 件，投资 '+fee+' 贯',fee,reason:need('须售出 '+n+' 件',s.sold>=n)};
 }
 const n=[4,8,14][r],care=[0,3,8][r];return {id:'doctor',title:'出师 · '+W.ranks[k][r+1],target:'医理 '+n+'，诊次 '+care,fee:1,
   reason:need('医理需 '+n,s.healing>=n)||need('诊次需 '+care,s.care>=care)};
}
function reason(s,d){
 if(count(s)+(d.tea||0)+(d.herb||0)+(d.cloth||0)>cap(s))return '背篓已满';
 for(const [k,v] of Object.entries(d))if(s[k]+v<0)return W.names[k]+'需 '+(-v);
 return '';
}
function options(s,p){
 if(!W.areas[s.area].places.includes(p))return [];
 const m=date(s),isTown=s.area==='city',person=W.places[p][3],out=[];
 const add=(id,title,d={},why='',info='',meta={})=>out.push({id,title,d,why:why||reason(s,d),info,...meta});
 const promote=k=>{const x=promotion(s,k);if(x)add(x.id,x.title,{coin:-x.fee,[k]:1},x.reason,x.target);};
 if(p==='academy'){
   add('read','入堂听讲',{study:2,coin:-1,hp:-1});
   add('tutor','代写书信',{coin:3,hp:-1});
   const e=promotion(s,'school');
   if(e)add('exam',e.title,{coin:-2},e.reason,e.target,{question:W.tests[s.school][(m.year+m.month+s.school)%3]});
   if(s.school)add('teach','开课授徒',{coin:3+s.school*2,study:1,good:s.school>=2?1:0,hp:-2},'','生员以上可授课');
   if(s.school===3)add('schoolFund','开办公学',{coin:-5,service:4,good:5},'','有了功名，便可为乡里办学');
 }
 if(p==='home'){
   add('rest','休息陪家人',{hp:7,rice:1});
   add('piece','缝衣贴补家计',{coin:4,hp:-1});
   add('grocery','采买口粮',{coin:-3,rice:4});
   if(s.estate<3)add('estate',['修整菜圃','添置织机','扩建宅院'][s.estate],{coin:-[12,24,40][s.estate],estate:1},'',['此后每月米 +1','每月另得钱 +3','每月家业共得钱 +6'][s.estate]);
   else add('banquet','办家宴',{coin:-3,good:4,hp:4});
 }
 if(p==='court'||p==='village'){
   add('serve',isTown?'抄录公牍':'走访乡里',{service:2,coin:2+s.office,good:1,hp:-2});
   if(isTown)promote('office');else add('bridge','带人修桥',{coin:-3,service:3,good:4,hp:-2});
   if(s.office)add('hearing','开堂议事',{},s.caseAt===s.month?'本月已议事':'','每月一次，决定钱与民心的去处',{question:W.hearings[(s.month+s.office)%3]});
   if(s.office>=2)add('tax','整顿市税',{fund:4,good:-2,service:2,hp:-1},'','可调度公帑，注意民心');
   if(s.office>=3)add('grant','设贫户义仓',{fund:-5,good:8,rice:-1,service:3});
 }
 if(p==='market'||p==='fair'){
   for(const [g,n] of Object.entries(W.goods)){
     const {buy,sell}=price(s,g),away=price(s,g,W.areas[s.area].other);
     const q=Math.min(3+s.merchant,cap(s)-count(s),Math.floor(s.coin/buy)),nSell=s[g];
     add('buy.'+g,'买'+n+' × '+(q||1),{coin:-buy*(q||1),[g]:q||1},'','单价 '+buy+' · 对岸现收 '+away.sell);
     add('sell.'+g,'卖'+n+' × '+nSell,{coin:nSell*sell,[g]:-nSell,sold:nSell},nSell?'':'无现货','单价 '+sell+' · 全部出售');
   }
   if(isTown)promote('merchant');
   add('odd','帮人照看铺面',{coin:3,hp:-1});
   if(s.merchant)add('supply','经营自家铺面',{coin:3+s.merchant*2,hp:-1},'','月末另有铺面进项');
 }
 if(p==='clinic'){
   add('learn','跟师辨药',{healing:2,coin:-1,hp:-1});
   add('mix','购入两份草药',{herb:2,coin:-5});
   promote('doctor');
   if(s.doctor)add('treat','坐堂接诊',{herb:-1,care:1,coin:4+s.doctor*2,good:1,hp:-1});
   if(s.doctor>=2)add('free','义诊半日',{herb:-2,care:3,good:5,service:2,hp:-2});
 }
 if(p==='hill'){
   add('herb','跟药师采药',{herb:Math.min(3,Math.max(1,cap(s)-count(s))),healing:1,hp:-2});
   add('walk','踏勘旧道',{study:1,service:1,hp:-1});
   add('spring','山泉小憩',{hp:6});
 }
 if(p==='grove'){
   add('pick','采制新茶',{tea:Math.min(m.season===0?4:2,Math.max(1,cap(s)-count(s))),hp:-2});
   add('pack','替人包茶',{coin:5,hp:-2});add('teaBreak','听乡老讲学',{study:1,hp:2});
 }
 if(p==='field'){
   add('harvest','帮收庄稼',{rice:m.season===2?6:3,coin:1,hp:-2});
   add('garden','照看家田',{rice:2,hp:3});
   add('lease','代管佃田',{rice:1,coin:s.estate+3,hp:-1});
 }
 if(p==='ferry'||p==='ford'){
   if(s.letter&&s.letter.to===s.area)add('deliver','把家书交给收信人',{coin:9,good:3},'','按约送达，收下谢礼');
   add('travel','乘渡去'+W.areas[W.areas[s.area].other].name,{},'','用一旬，行囊随身，渡船免费');
   add('workBoat','帮人搬货',{coin:5,hp:-2});add('nap','在船边歇脚',{hp:5});
 }
 add('friend','拜访'+W.friends[person][0],{hp:1},'','情分 +'+Math.min(2,12-s.bonds[person])+' · 在「故交」中托人帮忙',{friend:person});
 add('relax','就地歇脚',{hp:5});
 return out;
}
function turn(s){
 s.day++;
 if(s.day<3)return '';
 s.day=0;s.month++;
 const needed=Math.max(0,1-s.rice);
 const income=s.merchant+s.office+(s.estate>=2?(s.estate===2?3:6):0);
 const ri=s.estate>=1?1:0;
 const bill=needed*3+s.debt;
 const pay=Math.min(s.coin+income,bill);
 const weekly={coin:income-pay,rice:ri-(1-needed),debt:needed*3-pay,hp:3,fund:s.office?1:0};
 set(s,weekly);
 let msg='月结：'+(needed?'缺米赊 3 贯':'米 −1')+(ri?'，菜圃米 +1':'')+(income?'，进账 '+income+' 贯':'')+(pay?'，还款 '+pay+' 贯':'')+'，体力 +3';
 if(s.month%12===0)msg='新岁，年长一岁。'+msg;
 if(s.letter&&s.month>s.letter.until){s.letter=null;msg+='。家书委托已过期';}
 return msg;
}
function action(s,cmd){
 const {id,p,answer}=cmd;
 let d={},label='',detail='',cost=1,choice='';
 const a={...s,bonds:{...s.bonds},letter:s.letter?{...s.letter}:null,log:[...s.log]};
 if(id==='origin'){
   if(s.revision!==0)throw Error('已开始');
   const b=start(answer);b.revision=1;b.last='以'+W.origins[answer][0]+'启程。';return b;
 }else if(id==='endMonth'){
   label='歇到下月';cost=3-s.day;d={hp:cost*3};
 }else if(id==='ignore'||id==='news'){
   const n=news(s);if(!n||n!==answer)throw Error('见闻已过');
   a.newsAt=s.month;
   const e=W.news[n];label=(id==='ignore'?'略过 · ':'')+e[0];cost=id==='ignore'||n==='letter'?0:1;
   if(id==='news'){d=e[3];if(n==='letter'){a.letter={to:W.areas[s.area].other,until:s.month+1};detail='送至'+W.areas[a.letter.to].name+'渡口';}}
 }else if(id==='ask'){
   if(!has(W.friends,answer)||s.bonds[answer]<3||s.supportAt===s.month)throw Error('情分不足');
   const f=W.friends[answer];label='请'+f[0]+'相助';d={[f[3]]:f[4]};cost=0;a.supportAt=s.month;a.bonds[answer]-=3;
 }else{
   const opt=options(s,p).find(v=>v.id===id);
   if(!opt||opt.why)throw Error('此处不可执行');
   d={...opt.d};label=opt.title;
   if(opt.question&&(!Number.isInteger(answer)||answer<0||answer>=3))throw Error('须选择');
   if(id==='travel'){a.area=W.areas[s.area].other;}
   if(id==='deliver'){a.letter=null;}
   if(id==='friend'){const f=opt.friend;a.bonds[f]=Math.min(12,a.bonds[f]+2);detail=W.friends[f][2];}
   if(id==='exam'){
     a.examAt=s.month;
     if(opt.question[2]===answer){d.school=1;detail='榜上有名，成为'+W.ranks.school[s.school+1];}
     else {d.study=1;detail='落榜。先生批注：'+opt.question[1][opt.question[2]]+'。下期再考';}
   }
   if(id==='hearing'){a.caseAt=s.month;choice=opt.question[1][answer];d=hearingEffects(s)[answer];detail=choice;}
 }
 const err=reason(s,d);if(err)throw Error(err);
 const before={...a};set(a,d);
 const summary=effects(Object.fromEntries(Object.keys(d).map(k=>[k,a[k]-before[k]])));
 const advances=[];for(let i=0;i<cost;i++){const line=turn(a);if(line)advances.push(line);}
 a.revision++;a.last=[label,summary,detail,...advances].filter(Boolean).join(' · ');
 a.log.push([s.month,s.day,a.last]);if(a.log.length>40)a.log.shift();
 return a;
}
function hearingEffects(s){return [{fund:-3,good:5,service:3},{coin:-2,good:3,service:2},{study:1,service:1,hp:-1}];}
G.ShSim={start,date,action,options,price,cap,count,effects,stock,nextExam,news,titles,promotion,reason,hearingEffects};
})(globalThis);
