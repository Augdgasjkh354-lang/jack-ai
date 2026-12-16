/* 地图为原生矢量，地标与可操作按钮共享坐标，屏幕缩放时不漂移。 */
(function(G){'use strict';
const W=G.ShWorld;
function use(id,x,y,k=1,rot=0){return '<use href="#sl-'+id+'" transform="translate('+x+' '+y+') rotate('+rot+') scale('+k+')"/>';}
const symbols='<defs>'+
 '<pattern id="sl-grain" width="35" height="42" patternUnits="userSpaceOnUse"><path d="M3 4l3 1m12 14 4-1M10 32h2" stroke="#775830" opacity=".14" stroke-width="2"/></pattern>'+
 '<pattern id="sl-water" width="104" height="32" patternUnits="userSpaceOnUse"><path d="M4 7h26m32 11h37m-77 7h28" stroke="#fff1c5" opacity=".56" stroke-width="3"/></pattern>'+
 '<pattern id="sl-rows" width="22" height="12" patternTransform="rotate(-20)" patternUnits="userSpaceOnUse"><path d="M0 3h22" stroke="#799661" stroke-width="5"/><path d="M0 7h22" stroke="#e0c983" stroke-width="3"/></pattern>'+
 '<pattern id="sl-tiles" width="7" height="14" patternTransform="skewX(-28)" patternUnits="userSpaceOnUse"><path d="M2 0v14" stroke="#abc3ab" stroke-width="1.65"/></pattern>'+
 '<g id="sl-tree"><path d="M0 9V-29" stroke="#8d6241" stroke-width="5"/><path d="M-13-7q-11-8-3-19-4-6 4-13 9-15 22-6 9 1 10 11 8 18-7 24Q1-2-13-7Z" fill="var(--leaves,#678a57)"/><path d="M-17-27q-3-9 7-14 6-10 15-5 9 2 6 9-6 2-10 5l-7-4-4 9Z" fill="#efda89" opacity=".55"/></g>'+
 '<g id="sl-pine"><path d="M0 8V-32" stroke="#655a3b" stroke-width="5"/><path d="M0-60l-14 25 5 1-11 16h6l-8 11Q0 1 22-7l-8-11h6L9-34l5-1Z" fill="#396b55"/><path d="M0-59l-6 22-8 3 5 1-11 15h6l-8 11 14-1 4-12-3-1 9-14Z" fill="#7b9c68"/></g>'+
 '<g id="sl-peak"><path d="M-93 4q21-17 32-40l17 4 23-45 11-1 16-15 14 4 23 34 7-2 30 43 24 18Z" fill="#7d9d82"/><path d="M-92 4l33-37 18 3 20-46 10 1 13-11-18 50-18 6-12 34ZM55-43 67-7 49-9Z" fill="#b6bc85"/><path d="M-19-13 4-65l5 19-3 24L26-52 16-9Z" fill="#577d6b"/></g>'+
 '<g id="sl-hall"><path d="M-62 7h125l8 10H-72z" fill="#847556"/><path d="M-57-29H56v38H-57Z" fill="#edcb8b" stroke="#9f7144" stroke-width="1.8"/><path d="M-56-29h112v9H-56zm77 8h25v18H21zm-66 0h25v18h-25zM-11-23h22V9h-22z" fill="#70412e"/><path d="M-37-20v16m10-16v16m54-16v16m11-16v16M1-23V6" stroke="#e6b06b" stroke-width="3"/><path d="M-71-32q31-4 45-26h52q15 22 45 26l-6 7H-65Z" fill="var(--roof,#2e5350)"/><path d="M-68-32q32-6 43-23h49q12 20 43 23L54-29H-57Z" fill="url(#sl-tiles)" opacity=".7"/><path d="M-33-61q6 4 33 3t33-3M-71-33q12 6 71 5t71-5" stroke="#28453d" fill="none" stroke-width="4"/><path d="M-52-26V9m37-35V9m30-35V9m37-35V9" stroke="#9b452c" stroke-width="5"/><path d="M-15 8h30l7 10h-45Z" fill="#e2ca98"/><path d="M-16 12h31" stroke="#a98153" stroke-width="2"/></g>'+
 '<g id="sl-boat"><path d="M-60 0Q-9 11 61-1L40 14H-42Z" fill="#725031"/><path d="M-28 2q-3-35 20-34H17q16 5 13 33Z" fill="#bd8850" stroke="#745335" stroke-width="3"/><path d="M-28 2q0-25 10-29 12 5 10 29Z" fill="#423b2c"/><path d="M-6-30q11 14 7 32m8-32q11 13 7 31" stroke="#825634" stroke-width="3" fill="none"/><path d="M36-5l43-17" stroke="#705138" stroke-width="6"/></g>'+
 '<g id="sl-bridge"><rect x="-27" y="-72" width="54" height="144" fill="#b99560" stroke="#6f5b3f" stroke-width="3"/><path d="M-24-63H24M-24-49H24M-24-35H24M-24-21H24M-24-7H24M-24 7H24M-24 21H24M-24 35H24M-24 49H24M-24 63H24" stroke="#e6c282" stroke-width="5"/><path d="M-27-72V72M27-72V72" stroke="#6d452b" stroke-width="7"/></g>'+
 '<g id="sl-stall"><path d="M-33 0v-42h66V0" fill="#94613e" stroke="#5b4d31" stroke-width="4"/><path d="M-42-22l11-30h59l14 30v8h-84Z" fill="#bb5335"/><path d="M-31-15v-7l11-28h10l-5 28v7zm32 0v-35h12l3 28v7z" fill="#f8cf87"/><path d="M-36-9h72V2h-72Z" fill="#e1b06b"/></g>'+
 '<g id="sl-flag"><path d="M0 9V-57" stroke="#704e30" stroke-width="4"/><path d="M2-55q16-2 27 5l-6 8 5 9-26-2Z" fill="#b44632"/></g>'+
 '</defs>';
function landmark(type){
 const hall=(x,y,k)=>use('hall',x,y,k);
 if(type==='school')return hall(-51,1,.66)+hall(52,1,.66)+hall(0,-5,1.03)+use('tree',-67,-9,1.12);
 if(type==='office')return '<g style="--roof:#913e2b">'+hall(0,-27,.89)+hall(0,1,1.12)+use('flag',-77,-4,.93)+use('flag',78,-5,.93)+'</g>';
 if(type==='shop')return hall(0,-24,.83)+use('stall',-35,8,.87)+use('stall',36,8,.8)+use('flag',65,-28,.74);
 if(type==='clinic')return hall(0,1,1.15)+'<path d="M47-39h22V1l-11 6-11-6Z" fill="#a8422c"/><path d="M51-23h14m-7-7v15" stroke="#ffecbc" stroke-width="4"/>'+use('tree',-68,-4,.89);
 if(type==='port')return '<path d="M-95-16q64 36 137-18l23 19Q21 22-94 15Z" fill="#916f45"/>'+use('boat',8,-11,.96,-10)+use('flag',-75,-12,1.04);
 if(type==='tower')return use('peak',-3,0,1.02)+use('pine',-52,8,1.07)+use('pine',50,9,.93)+hall(0,4,.63);
 if(type==='farm')return '<path d="M-86-51l112-19 55 59-120 21-50-18Z" fill="url(#sl-rows)" stroke="#a7924d" stroke-width="5"/>'+hall(26,-4,.7);
 return hall(13,1,.93)+use('tree',-57,6,1.05)+use('tree',63,7,.72);
}
function map(s,selected){
 const town=s.area==='city',items=W.areas[s.area].places,q=G.ShSim.date(s).season;
 const fill=(town?['#e6d6a5','#d9d6a1','#e8ce90','#e3decd']:['#c7d28e','#b4c98b','#d4bc73','#d6dac8'])[q];
 const river=town?'M-40 249Q95 220 202 259T439 258T693 259Q812 274 791 389T859 538':'M-35 295Q153 198 261 255T511 288Q745 169 754 311T865 464';
 const road=town?'M-20 167Q183 151 407 130T874 181M120 533Q178 340 176 145M435 112L411 391 352 552M16 442Q102 382 320 383T776 390':'M10 132Q248 238 409 156T903 230M20 445Q244 389 416 428T822 394M400-15 451 489M173 118 169 433M660 162 579 389';
 let art=symbols+'<path d="M0 0h840v530H0z" fill="'+fill+'"/><path d="M0 0h840v530H0z" fill="url(#sl-grain)"/>';
 for(let i=0;i<8;i++)art+=use('peak',i*133-5,45+(i%3)*8,.9+(i%3)*.17);
 if(town){
   art+='<path d="M-8 37H840M0 493H840" stroke="#a59979" stroke-width="24" fill="none"/><path d="M-8 27H840M0 483H840" stroke="#625f4d" stroke-width="10" stroke-dasharray="20 9" fill="none"/>';
   for(const [x,y] of [[70,159],[52,111],[270,95],[278,168],[559,114],[565,162],[756,203],[250,331],[302,371],[522,394],[582,354],[607,383],[79,423]])art+=use('hall',x,y,.48);
 }else{
   for(const [x,y] of [[210,11],[562,152],[20,317],[236,334],[498,445],[660,380]])art+='<path d="M'+x+' '+y+'l113-19 36 65-139 34Z" fill="url(#sl-rows)" stroke="#b9a464" stroke-width="4"/>';
 }
 art+='<path d="'+road+'" fill="none" stroke="#be9a60" stroke-width="25" opacity=".74"/><path d="'+road+'" fill="none" stroke="#f4deb0" stroke-width="17"/>';
 for(const [x,y,w] of [['#9a9561',0,95],['#50918d',0,83],['url(#sl-water)',0,71]])art+='<path d="'+river+'" stroke="'+x+'" stroke-width="'+w+'" fill="none"/>';
 for(const [x,y,r] of (town?[[177,249,-4],[421,260,6]]:[[173,251,0],[434,306,-7],[595,261,18]]))art+=use('bridge',x,y,.78,r);
 art+=use('boat',town?569:316,town?251:283,.58,town?-7:14);
 for(const [x,y] of [[23,82],[52,68],[290,124],[337,84],[552,82],[610,88],[790,135],[26,395],[67,349],[239,371],[281,393],[546,365],[608,406],[822,503],[302,487],[464,429],[26,503],[28,181],[257,210],[524,199],[114,459],[691,469],[592,468],[342,459],[755,179]]){
   art+=use((x+y)%3===0?'pine':'tree',x,y,.76+x%39/79);
 }
 for(const k of items){
   const p=W.places[k],x=p[4]*8.4,y=p[5]*5.3;
   art+='<g transform="translate('+x+' '+y+')"><ellipse cy="10" rx="86" ry="17" fill="#604d2d" opacity=".19"/>'+landmark(p[2])+'</g>';
 }
 const backdrop='<svg viewBox="0 0 840 530" aria-hidden="true" class="land" style="--leaves:'+['#6e995c','#427957','#b87636','#749089'][q]+'">'+art+'</svg>';
 return '<div class="map">'+backdrop+items.map(k=>{const p=W.places[k],back=p[2]==='port';return '<button class="pin '+(selected===k?'on ':'')+(back?'exit':'')+'" data-id="place:'+k+'" aria-label="'+p[0]+'" aria-pressed="'+(selected===k)+'" style="left:'+p[4]+'%;top:'+p[5]+'%"><span>'+p[0]+(back?' ↗':'')+'</span></button>';}).join('')+'</div>';
}
G.ShAtlas={map};
})(globalThis);
