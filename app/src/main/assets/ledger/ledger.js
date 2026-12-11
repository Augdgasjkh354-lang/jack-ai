const main=document.querySelector('main'),footer=document.querySelector('footer')
const money=c=>'¥ '+(c/100).toFixed(2)
const categories=['餐饮','出行','购物','居家','健康','娱乐','其他']
let offset=0,editing=null
function request(...args){
  const result=jack.records(...args)
  if(result.error)throw new Error(result.error)
  return result
}
function button(label,action,style=''){
  const b=document.createElement('button')
  b.textContent=label
  b.className=style
  b.onclick=action
  return b
}
function go(page){
  history.replaceState({page},'', '#'+page)
  render(page)
}
function render(page){
  scrollTo(0,0)
  main.replaceChildren()
  footer.replaceChildren(button('概览',()=>go('home'),page==='home'?'active':''),
    button('＋ 记一笔',()=>edit(null),'primary'),button('明细',()=>{offset=0;go('list')},page==='list'?'active':''))
  const detail=page==='list'
  const {rows,count,total}=request('list',detail?offset:0)
  main.innerHTML=detail?'<h2>支出明细</h2>':'<section>累计支出<h1>'+money(total)+'</h1>共 '+count+' 笔 · 本地保存</section><h2>近期支出</h2>'
  if(!count) main.append('还没有记录，记下第一笔支出吧。')
  for(const row of rows.slice(0,detail?30:5)){
    const [id,value,cents]=row, item=JSON.parse(value)
    const b=button('',()=>edit(row),'row')
    b.innerHTML='<span></span><b></b>'
    b.firstChild.textContent=item.category+' · '+item.note
    const date=document.createElement('small')
    date.textContent=item.date
    b.firstChild.append(document.createElement('br'),date)
    b.lastChild.textContent=money(cents)
    main.append(b)
  }
  if(detail){
    const nav=document.createElement('nav')
    if(offset)nav.append(button('上一页',()=>{offset-=30;render(page)}))
    if(offset+30<count)nav.append(button('下一页',()=>{offset+=30;render(page)}))
    main.append(nav)
  }
}
function edit(row){
  editing=row
  history.pushState({page:'edit'},'','#edit')
  showEditor()
}
function showEditor(){
  scrollTo(0,0)
  footer.replaceChildren()
  const [id,value,cents]=editing||[0,'{}',0], old=JSON.parse(value)
  main.innerHTML='<h2>'+(id?'编辑支出':'记一笔')+'</h2><form><label>金额（元）<input name="cash" type="number" required step=".01" min=".01" max="999999999" inputmode="decimal"></label><label>类别<select name="category"></select></label><label>备注<input name="note" maxlength="80"></label><nav><button class="primary">保存</button></nav></form>'
  const form=main.querySelector('form'),nav=form.querySelector('nav')
  for(const cat of categories)form.category.add(new Option(cat,cat))
  form.cash.value=cents?(cents/100).toFixed(2):''
  form.category.value=old.category||categories[0]
  form.note.value=old.note||''
  form.onsubmit=e=>{
    e.preventDefault()
    request(id?'edit':'add',id,JSON.stringify({category:form.category.value,note:form.note.value,date:old.date||new Date().toLocaleDateString('zh-CN')}),Math.round(Number(form.cash.value)*100))
    form.querySelector('button').disabled=true
    if(!id)offset=0
    history.back()
  }
  const cancel=button('取消',()=>history.back())
  cancel.type='button'
  nav.append(cancel)
  if(id)main.append(button('删除这笔',()=>{
    main.replaceChildren('确定删除这笔支出？',button('确认删除',()=>{request('remove',id);offset=0;history.back()},'danger'),button('返回编辑',showEditor))
  },'danger'))
}
onpopstate=e=>e.state?.page==='edit'?showEditor():render(e.state?.page||'home')
go('home')
