// 风屿的港景。远山、码头、船身与水纹分层绘制，静态层随场景回收。
function harbor(node,port,weather,level,voyage,arrive){
  const G=KaviGame
  const {ctx:c}=G.canvas(node,400,208)
  const sky=['#89d5e4','#a5ceda','#8ca9bd','#f7b890'][weather]
  const sea=['#269fa2','#3993a2','#407388','#399799'][weather]
  const roof=['#d56a40','#578c78','#4a6994','#b55241'][port]
  function paint(g){
    const box=(x,y,w,h,color)=>{g.fillStyle=color;g.fillRect(x,y,w,h)}
    const poly=(pts,col)=>{g.fillStyle=col;g.beginPath();pts.forEach(([x,y])=>g.lineTo(x,y));g.closePath();g.fill()}
    const disk=(x,y,r,col)=>{g.fillStyle=col;g.beginPath();g.arc(x,y,r,0,Math.PI*2);g.fill()}
    return {box,poly,disk}
  }
  const {box,poly,disk}=paint(c)
  function coast(){
    const bg=document.createElement('canvas')
    bg.width=800;bg.height=416
    const g=bg.getContext('2d');g.scale(2,2)
    const {box,poly,disk}=paint(g)
    let grad=g.createLinearGradient(0,0,0,123)
    grad.addColorStop(0,sky);grad.addColorStop(1,'#ffefc2')
    box(0,0,400,130,grad)
    disk(292,65,29,'#fff9ca66');disk(292,65,22,'#fff4b4')
    for(let i=0;i<3;i++){
      const x=20+i*148,y=55+(i%2)*15
      for(let j=0;j<5;j++)disk(x+j*12,y,7+(j*13)%8,'#fffbed')
      box(x-10,y,74,8,'#fffbed')
    }
    for(let i=0;i<10;i++){
      const x=i*51-20,h=44+(i*17+port*11)%36
      poly([[x-65,128],[x,142-h],[x+75,128]],'#82b6af')
      poly([[x,142-h],[x+25,126],[x+75,128]],'#72a6a4')
    }
    grad=g.createLinearGradient(0,120,0,208)
    grad.addColorStop(0,'#64c4bb');grad.addColorStop(1,sea)
    box(0,120,400,88,grad)
    const land=voyage?-110:0
    g.translate(land,0)
    poly([[0,95],[64,68],[130,89],[205,123],[0,139]],'#397b65')
    for(let i=0;i<33;i++){
      const x=i*5.6,y=95+Math.sin(i*.9)*10+i*.7
      disk(x,y,12,['#397458','#719947','#568751'][i%3])
    }
    box(0,123,202,14,'#815b42');box(0,121,204,5,'#e7bd7a')
    for(let i=0;i<9;i++){
      const x=7+i*19,y=95+(i*13+port*7)%14
      box(x,y,22,121-y,i%2?'#f9d5a1':'#fff2c9')
      poly([[x-4,y],[x+11,y-13],[x+26,y]],roof)
      box(x+4,y+3,5,7,'#345968');box(x+13,y+3,5,7,'#3b6270')
    }
    const x=154
    poly([[x-5,121],[x,68],[x+14,68],[x+20,121]],'#fff6d9')
    box(x-2,85,19,10,roof);box(x-5,67,24,4,'#3c5361')
    box(x,56,14,11,'#ffe690');box(x+5,56,3,11,'#354756')
    poly([[x-5,56],[x+7,43],[x+19,56]],roof)
    box(0,154,137,7,'#734b37');box(0,152,137,4,'#dea660')
    for(let i=0;i<6;i++){box(i*23,147,6,29,'#684437');box(i*23,146,6,3,'#f0c781')}
    for(let i=0;i<4;i++){box(13+21*i,134,19,18,'#aa6238');box(15+21*i,136,15,13,'#e49a4b');box(21+21*i,135,3,15,'#945632')}
    g.translate(-land,0)
    for(let i=0;i<20;i++){
      disk(349+i*5,126+Math.sin(i)*4,12,i%2?'#24665b':'#41805b')
      poly([[348+i*5,122],[355+i*5,89-i%5*6],[365+i*5,124]],'#31705b')
    }
    return bg
  }
  function boat(x,y){
    c.save();c.translate(x,y)
    for(let i=0;i<4;i++)box(-33+i*5,10+i*3,64-i*9,2,'#15496666')
    box(-4,-67,4,68,'#633e33')
    poly([[-2,-70],[22,-65],[-2,-60]],'#e95335')
    poly([[2,-58],[2,-9],[39,-11]],'#ffefbf')
    poly([[-7,-55],[-31,-13],[-7,-10]],'#fffbe8')
    poly([[7,-43],[7,-16],[27,-17]],roof)
    box(-34,-10,20,11,'#b86b3e')
    for(let i=0;i<level;i++)box(-31+i*10,-16,8,7,'#f2b349')
    poly([[-45,-3],[46,-3],[31,10],[-32,10]],'#593d37')
    box(-44,-4,89,4,'#ffbd65');box(-34,3,68,3,'#be6741')
    for(let i=0;i<4;i++)disk(i*12-19,4,2,'#ffdb8e')
    c.restore()
  }
  G.scene(voyage?'航行':'靠港',assets=>{
    let buoy
    assets.image('beacon.svg').then(image=>{if(!assets.signal.aborted)buoy=image})
    const spray=G.particles(30)
    let bg=coast(), t=0, done=false
    const ship={x:voyage?80:221,y:158,vx:voyage?190:0,vy:0,w:45,h:10}
    return {
      trim(){bg=null;spray.clear()},exit(){bg=null;buoy=null},
      button(i){if(!voyage)padButton(i)},
      step(dt){
        t+=dt;G.move(ship,dt)
        if(voyage)spray.emit(ship.x-32,ship.y+6,-36-Math.random()*32,-Math.random()*25,.42)
        spray.step(dt,90)
        if(voyage&&!done&&G.touches(ship,{x:350,y:152,w:50,h:22})){
          done=true;arrive()
        }
      },
      draw(){
        bg=bg||coast()
        c.drawImage(bg,0,0,400,208)
        for(let i=0;i<80;i++){
          const x=(i*73+t*(voyage?330:7))%430-22,y=132+(i*19)%77
          if(x<185&&!voyage&&y<163)continue
          box(x,Math.round(y+Math.sin(t*2+i)),4+(i*13)%23,1.5,i%3?'#ffffff52':'#10527542')
        }
        for(let i=0;i<4;i++){
          const x=185+(i*23+t*11)%130,y=42+(i*11)%24,h=Math.sin(t*4+i)*3
          poly([[x-7,y-h],[x,y+1],[x+7,y-h],[x,y+3]],'#365c68')
        }
        if(weather===2){
          for(let i=0;i<70;i++){
            const y=(i*43+t*155)%215,x=(i*71-y*.19+400)%411
            poly([[x,y],[x+1,y],[x-2,y+9]],'#f8fffcaa')
          }
        }
        if(buoy)c.drawImage(buoy,336,139+Math.sin(3*t)*2,18,34)
        spray.draw(c,'#fff6cf')
        boat(ship.x,ship.y+Math.sin(t*2.7)*2)
      }
    }
  })
}
