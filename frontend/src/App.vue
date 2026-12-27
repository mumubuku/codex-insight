<script setup>
import {ref,computed,watch,onMounted,onBeforeUnmount,defineAsyncComponent} from 'vue'
import {Network, ListRestart, ScanLine, Fingerprint} from 'lucide-vue-next'
import {useTurns} from './useTurns'
import {LayoutDashboard,UsersRound} from 'lucide-vue-next'
import {useProfiles,postApi} from './profiles'
import {cliCommand} from './cliCommand'
import {useDesk} from './useDesk'
import './shell3.css'
const WorkDesk=defineAsyncComponent(()=>import('./WorkDesk.vue'))
const HistorySearch=defineAsyncComponent(()=>import('./HistorySearch.vue'))
const Environments=defineAsyncComponent(()=>import('./Environments.vue'))
const {meta,profiles,current,profile,choose:chooseProfile,refresh:refreshProfiles,syncError}=useProfiles()
const searchVisited=ref(false),pendingVisit=ref(null),notice=ref(''),focusTurn=ref('')
const BranchMap=defineAsyncComponent(()=>import('./BranchMap.vue'))
const Recovery=defineAsyncComponent(()=>import('./Recovery.vue'))
const TokenLab=defineAsyncComponent(()=>import('./TokenLab.vue'))
const Portrait=defineAsyncComponent(()=>import('./Portrait.vue'))
import {ElPagination} from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import {Activity, ArrowDownUp, ArrowLeft, ArrowUpRight, ChartNoAxesCombined, ChevronDown, ChevronLeft, ChevronRight, CircleHelp, Copy, Check, Database, Eye, EyeOff, FolderOpen, GitFork, History, Layers, ListFilter, MessageSquare, Moon, PanelsTopLeft, Pin, RefreshCw, Search, Sun, X, Zap, Cpu, Clock3, CircleAlert, SlidersHorizontal, Download, Gauge} from 'lucide-vue-next'
import Plot from './Plot.vue'
import {useMonitor,fmt,short,ratio,cls,percent,date,clock,ago,stamp,sum} from './useMonitor'
const selected=ref(''), section=ref(7), search=ref(''), filter=ref('all'), directory=ref(''), sort=ref('updated'), page=ref(1)
const {overview:o,status,detail,now,online,pending,failed,reload,loadDetail}=useMonitor(selected,profile)
const tabs=[['会话监控',PanelsTopLeft],['用量分析',ChartNoAxesCombined],['压缩记录',Layers],['会话图谱',Network],['恢复中心',ListRestart],['Token 透视',ScanLine],['开发者画像',Fingerprint],['工作台',LayoutDashboard],['历史搜索',Search],['环境管理',UsersRound]]
const navOrder=[7,0,3,4,1,5,2,6,9]
const focusId=ref('')
const {turns,ready:turnsReady,error:turnError,pending:turnPending,refresh:refreshTurns}=useTurns(o,computed(()=>section.value>=4&&section.value<=6),profile)
function visit(tab,id='',turn=''){
  notice.value='';pendingVisit.value=null;focusTurn.value=turn
  if(tab===8)searchVisited.value=true
  panel.value='';focusId.value=id;section.value=tab
  window.scrollTo(0,0)
}
function inspect(id){if(sessionMap.value.has(id)){selected.value=id;panel.value='detail'}}
function preference(key,fallback){
  try{return JSON.parse(localStorage.getItem(key))??fallback}catch{return fallback}
}
function save(key,value){
  try{localStorage.setItem(key,JSON.stringify(value))}catch{/* Private browsing can disable storage. */}
}
const dark=ref(preference('dark',false)===true), hidden=ref(preference('privacy',false)===true)
const desk=useDesk(profiles,profile,hidden)
const favorites=ref([]), panel=ref(''),copied=ref(false)
const resumeInfo=ref(''),launching=ref(false),resumeBox=ref(null)
const resumeCommand=computed(()=>!hidden.value&&current.value?cliCommand(meta.value.windows,current.value.home,'resume','',selected.value):'')
watch([profile,selected,panel,hidden],()=>{resumeInfo.value='';if(resumeBox.value)resumeBox.value.open=false})
async function resume(launch){
  if(!resumeCommand.value||launching.value)return
  const id=profile.value,session=selected.value
  launching.value=true
  let result=''
  try{
    if(launch){
      await postApi('/api/profiles/cli',{id,session,action:'resume'})
      result='已请求在新终端打开会话，请在 CLI 中确认。'
    }else{
      await navigator.clipboard.writeText(resumeCommand.value)
      result='已复制，可粘贴到本机终端。'
    }
  }catch(e){result=launch?e.message:'无法复制，请手动选择命令。'}
  finally{launching.value=false}
  if(!hidden.value&&id===profile.value&&session===selected.value)resumeInfo.value=result
}
const isPinned=id=>favorites.value.includes(id)
function toggle(id) {
  favorites.value=isPinned(id)?favorites.value.filter(x=>x!==id):[...favorites.value,id]
  save('pins.'+profile.value,favorites.value)
}
watch(dark,v=>save('dark',v))
watch(hidden,v=>{search.value='';save('privacy',v)},{flush:'sync'})
watch(selected,()=>{copied.value=false})
const ready=computed(()=>!!o.value.status?.ready)
const hasUsage=s=>s?.calls>0
const canMeasure=computed(()=>ready.value&&o.value.daily.length>0)
const quantity=(s,k)=>k==='cached'&&s.cacheUnknown?null:k==='used'||(k==='compactions'?s.indexed!==false:hasUsage(s))?s[k]:null
const all=computed(()=>o.value.sessions), target=computed(()=>all.value.find(r=>r.id===selected.value))
const today=computed(()=>o.value.daily.find(d=>d.day===date(now.value))||{input:0,cached:0,output:0,total:0,calls:0})
const active=r=>now.value-r.updated<300000
const high=r=>ratio(r)>=80
const nick=s=>'会话 '+s.id.slice(-7).toUpperCase()
const label=s=>hidden.value?nick(s):s.title||nick(s)
const sessionMap=computed(()=>new Map(all.value.map(s=>[s.id,s])))
const dirMap=computed(()=>{
  const names=new Map(),dirs=new Map()
  for(const s of all.value){
    if(!s.directory||dirs.has(s.directory)) continue
    const name=s.project||'本地目录'
    names.set(name,(names.get(name)||0)+1)
    dirs.set(s.directory,name)
  }
  for(const [id,v] of dirs) if(hidden.value||names.get(v)>1)dirs.set(id,(hidden.value?'目录':v)+' · '+id.slice(0,5))
  return [...dirs].sort((a,b)=>a[1].localeCompare(b[1],'zh'))
})
const project=s=>hidden.value?'本地工作区':s.project||(s.directory?'本地目录 · '+s.directory.slice(0,5):'无工作目录')
const pool=computed(()=>all.value.filter(r=>(!directory.value||directory.value===r.directory)&&
  [label(r),r.model,r.id,hidden.value?'':r.project].join(' ').toLowerCase().includes(search.value.trim().toLowerCase())))
const choices=computed(()=>[
 ['all','全部',pool.value.length],['active','活跃',pool.value.filter(active).length],
 ['high','高占用',pool.value.filter(high).length],['pin','已固定',pool.value.filter(r=>isPinned(r.id)).length]
])
const filtered=computed(()=>pool.value.filter(s=>filter.value==='all'||filter.value==='active'&&active(s)||filter.value==='high'&&high(s)||filter.value==='pin'&&isPinned(s.id))
 .sort((a,b)=>Number(isPinned(b.id))-Number(isPinned(a.id))||(sort.value==='ratio'?ratio(b)-ratio(a):b[sort.value]-a[sort.value])||b.updated-a.updated))
const pageSize=10
const rows=computed(()=>filtered.value.slice((page.value-1)*pageSize,page.value*pageSize))
// Reset before a direct jump computes its destination page, not on the next tick.
watch([search,filter,directory,sort],()=>{page.value=1},{flush:'sync'})
watch([rows,panel,section],([list])=>{
 if(panel.value==='detail'&&!target.value)panel.value=''
 if(section.value!==0||panel.value)return
 if(page.value>1&&!list.length){page.value=Math.max(1,Math.ceil(filtered.value.length/pageSize));return}
 if(!list.some(s=>s.id===selected.value))selected.value=list[0]?.id||''
})
watch(()=>status.value.instance,(current,previous)=>{
 if(current&&previous&&current!==previous){panel.value='';clear();packPage.value=1;focusId.value=''}
})
function clear(){search.value='';directory.value='';filter.value='all';page.value=1}
function choose(r){selected.value=r.id;if(matchMedia('(max-width: 940px)').matches) panel.value='detail'}
function locate(id){
 clear();sort.value='updated';section.value=0;panel.value=''
 const idx=filtered.value.findIndex(s=>s.id===id)
 if(idx>=0){page.value=1+Math.floor(idx/pageSize);selected.value=id}
}
function showSession(id){locate(id);panel.value='detail'}
const pct=s=>ratio(s)<0?'暂无采样':percent(ratio(s))
const remain=s=>ratio(s)<0?'—':fmt(Math.max(0,s.window-s.used))
const usageHint=s=>ratio(s)<0?'当前窗口还没有有效采样':fmt(s.used)+' / '+fmt(s.window)+' Token　'+stamp(s.measured)
const samples=computed(()=>detail.value?.samples.slice(0,60).reverse().filter(x=>x.win>0)||[])
const packPage=ref(1),packGroup=ref('all'),packSort=ref('ts')
const packs=computed(()=>o.value.packs.filter(p=>packGroup.value==='all'||p.duration>=+packGroup.value).sort((a,b)=>b[packSort.value]-a[packSort.value]))
watch([packGroup,packSort],()=>{packPage.value=1})
const dayPacks=computed(()=>o.value.packs.filter(p=>date(p.ts)===date(now.value)))
const stats=computed(()=>{
 const origin=Math.floor(now.value/3600000)-23
 const bins=Array.from({length:24},(_,i)=>{
    const ts=(origin+i)*3600000, d=o.value.hours.find(h=>h.ts===ts)
    return {...d,ts,packs:o.value.packs.filter(p=>p.ts>=ts&&p.ts<ts+3600000).length}
 })
 const t=today.value
 return [
  ['今日 Token',short(t.total),'输入 '+short(t.input)+' · 输出 '+short(t.output),Database,'#7454ed',bins.map(h=>h.total||0),fmt(t.total)],
  ['今日模型响应',fmt(t.calls),'近 5 分钟活跃 '+all.value.filter(active).length+' 个会话',Zap,'#2586e8',bins.map(h=>h.calls||0),fmt(t.calls)],
  ['今日缓存命中率',t.input&&!t.cacheUnknown?percent(t.cached/t.input*100):'—',t.cacheUnknown?'部分响应缺缓存字段':'缓存输入 '+short(t.cached),Cpu,'#10a58c',t.cacheUnknown?null:bins.map(h=>h.input&&!h.cacheUnknown?h.cached/h.input*100:0),t.cacheUnknown?'暂无完整缓存数据':fmt(t.cached)+' / '+fmt(t.input)],
  ['今日压缩',fmt(dayPacks.value.length),'高占用会话 '+all.value.filter(high).length+' 个',Layers,'#ea8b35',bins.map(h=>h.packs),fmt(dayPacks.value.length)]
 ].map(([title,num,sub,icon,color,line,exact],i)=>{
   const missing=!ready.value||(i<3?!canMeasure.value:!all.value.some(s=>s.indexed!==false))
   if(missing)return {title,num:'—',sub:ready.value?'暂无可用记录':'等待首次采集',icon,color,line:null,exact:''}
   return {title,num,sub,icon,color,line,exact,labels:bins.map(h=>clock(h.ts).slice(0,5))}
 })
})
const range=ref(30),series=ref('total')
const days=computed(()=>{
  const end=new Date(now.value)
  const start=range.value?range.value:Math.max(1,Math.round((Date.parse(date(end))-Date.parse(o.value.daily[0]?.day||date(end)))/86400000)+1)
  const m=new Map(o.value.daily.map(d=>[d.day,d]))
  return Array.from({length:start},(_,i)=>{
    const d=new Date(end);d.setDate(end.getDate()-(start-1-i))
    return m.get(date(d))||{day:date(d),total:0,input:0,output:0,reasoning:0,cached:0,calls:0}
  })
})
const rank=computed(()=>all.value.filter(hasUsage).sort((a,b)=>b.total-a.total).slice(0,10))
const formatMs=v=>v<0?'—':(v/1000).toFixed(1)+' 秒'
async function copyId(){
  try{await navigator.clipboard.writeText(selected.value);copied.value=true; setTimeout(()=>copied.value=false,1800)}catch{window.prompt('复制会话 ID',selected.value)}
}
function download(){
 const list=filtered.value.map(s=>[s.id,...['input','cached','output','reasoning','total','calls'].map(k=>quantity(s,k)),s.used<0?'':s.used,s.window<0?'':s.window,ratio(s)<0?'':ratio(s).toFixed(3),quantity(s,'compactions'),s.measured?stamp(s.measured):''])
 const csv=['会话 ID,输入,其中缓存,输出,其中推理,合计,响应次数,最近上下文,窗口,占用百分比,压缩次数,采样时间',...list.map(r=>r.join(','))].join('\r\n')
 const link=document.createElement('a');link.href=URL.createObjectURL(new Blob(['\ufeff'+csv],{type:'text/csv;charset=utf-8'}));link.download='codex-insight-'+date(now.value)+'.csv';link.click();setTimeout(()=>URL.revokeObjectURL(link.href),5000)
}
watch(profile,id=>{
  clear();focusId.value='';focusTurn.value='';pendingVisit.value=null;notice.value=''
  panel.value='';packPage.value=1;packGroup.value='all'
  const p=preference('pins.'+id,current.value?.primary?preference('pins',[]):[])
  favorites.value=Array.isArray(p)?p:[]
},{flush:'sync'})
async function switchProfile(id){
  await refreshProfiles()
  if(id&&chooseProfile(id))visit(0)
  desk.refresh()
}
function crossVisit(env,sid,turn,dest){
  if(!chooseProfile(env)){notice.value='环境已移除，请刷新。';refreshProfiles();return}
  pendingVisit.value={env,sid,turn,dest}
}
watch([pendingVisit,o],([job,v])=>{
  if(!job||job.env!==profile.value||!v.status?.ready)return
  pendingVisit.value=null
  if(!sessionMap.value.has(job.sid)){notice.value='此会话暂不在索引中。';return}
  if(job.dest==='detail'){inspect(job.sid);return}
  visit(job.dest==='token'?5:4,job.sid,job.turn)
})
const key=e=>{
  if(e.key==='Escape')panel.value=''
  if((e.ctrlKey||e.metaKey)&&e.key.toLowerCase()==='k'){
    e.preventDefault();visit(8)
  }
}
onMounted(()=>window.addEventListener('keydown',key))
onBeforeUnmount(()=>window.removeEventListener('keydown',key))
</script>

<template>
<div class="app" :class="{dark}">
<header class="shell3"><div class="wrap">
  <div class="shellRow">
    <button class="logo" title="返回工作台" @click="visit(7)"><img src="/mark.svg" alt="" width="34" height="34">Codex <strong>Insight</strong><small>3.1</small></button>
    <button class="omni" :class="{chosen:section===8}" title="搜索历史会话" aria-label="历史搜索" @click="visit(8)"><Search :size="16"/><span>搜索消息、文件、命令…</span><kbd>Ctrl K</kbd></button>
    <div class="topTools">
      <span class="connection" :class="{bad:!online||!status.healthy}"><i></i>{{!online?'连接中':!status.healthy?'采集异常':!ready?'正在索引':'实时同步'}}</span>
      <label class="envSelect" title="当前分析环境"><Layers :size="15"/>
        <select aria-label="当前分析环境" :value="profile" @change="chooseProfile($event.target.value)">
          <option v-for="(env,i) in profiles" :key="env.id" :value="env.id">{{hidden?'环境 '+(i+1):env.name}}</option>
        </select><ChevronDown :size="14"/>
      </label>
      <button class="icon" :title="hidden?'显示会话标题':'隐藏会话标题'" @click="hidden=!hidden"><EyeOff v-if="hidden"/><Eye v-else/></button>
      <button class="icon" :title="dark?'切换浅色':'切换深色'" @click="dark=!dark"><Sun v-if="dark"/><Moon v-else/></button>
      <button class="icon" title="统计说明" @click="panel='help'"><CircleHelp/></button>
    </div>
  </div>
  <nav aria-label="功能导航" class="shellNav">
    <button v-for="idx in navOrder" :class="{on:section===idx}" :key="idx" :aria-current="section===idx?'page':undefined" @click="visit(idx)">
      <component :is="tabs[idx][1]" :size="16"/>{{tabs[idx][0]}}<b v-if="idx===7&&desk.count" class="shellCount">{{desk.count>99?'99+':desk.count}}</b>
    </button>
  </nav>
</div></header>
<main class="wrap">
 <div v-if="syncError" class="banner msg3" role="alert">无法获取本机环境列表。<button @click="refreshProfiles">重新连接</button></div>
 <div v-if="pendingVisit||notice" class="banner msg3" role="status">{{pendingVisit?'正在定位目标会话…':notice}}<button @click="pendingVisit=null;notice=''"><X :size="15"/></button></div>
 <WorkDesk v-if="section===7" :desk="desk" :profiles="profiles" :profile="profile" :hidden="hidden" @visit="crossVisit"/>
 <HistorySearch v-if="searchVisited" v-show="section===8" :active="section===8" :profiles="profiles" :profile="profile" :hidden="hidden" @visit="crossVisit"/>
 <Environments v-if="section===9" :meta="meta" :profile="profile" :hidden="hidden" @selected="switchProfile" @refresh="refreshProfiles"/>
 <template v-if="section<7">
 <div class="heading"><h1>{{tabs[section][0]}}</h1><div class="clock"><span>{{status.checked?'同步于 '+clock(status.checked):'等待首次采集'}}</span><button class="icon" title="刷新数据" @click="reload(true)"><RefreshCw :class="{spin:pending}"/></button></div></div>
 <div v-if="!online||!status.healthy||!status.ready" class="banner"><Activity :size="17"/>{{!online?'正在连接本地服务，已有数据保留至上次同步。':!status.healthy?'暂时无法读取会话目录，请检查 CODEX_HOME 或访问权限。':'首次建立索引中　'+status.scanned+' / '+status.found}}</div>
 <div v-if="(o.sessions.length&&!o.catalog)||o.errors||o.unreadable" class="banner"><CircleAlert :size="16"/>{{!o.catalog?'会话目录库不可用，暂以 ID 显示标题。':''}}{{o.errors||o.unreadable?'有 '+o.errors+' 条异常日志、'+o.unreadable+' 个文件或目录暂时无法读取。':''}}</div>
 <section v-if="section<=2" class="stats">
  <article class="card kpi" v-for="(c,i) in stats" :key="c.title" :style="{'--ink':c.color}">
    <div class="kpiName"><span><component :is="c.icon" :size="16" stroke-width="2.2"/></span>{{c.title}}</div>
    <div class="num" :title="c.exact">{{c.num}}</div>
    <small>{{c.sub}}</small>
    <Plot v-if="c.line" small :fixed="i===2" :data="c.line" :labels="c.labels" :color="c.color" :dark="dark" aria-label="最近 24 小时变化"/>
  </article>
 </section>
 <section v-if="!ready" class="card empty waiting" role="status">
  <Database :size="29"/>
  <span>{{!online?'等待连接本地服务':status.healthy?'正在准备会话数据':'等待采集恢复'}}</span>
 </section>
 <section v-else-if="section===0" class="layout">
  <article class="card sessionList">
    <div class="listHead">
      <div class="flex"><h2>会话列表</h2><b class="count">{{filtered.length}}</b></div>
      <div class="tools">
       <label class="search"><Search :size="16"/><input :key="String(hidden)" v-model="search" autocomplete="off" :spellcheck="false" placeholder="搜索会话、模型或 ID" aria-label="搜索会话"><button v-if="search" @click="search=''" title="清空搜索"><X :size="14"/></button></label>
       <label class="select project"><FolderOpen/><select v-model="directory" aria-label="工作目录"><option value="">全部目录</option><option v-for="[key,name] in dirMap" :key="key" :value="key">{{name}}</option></select><ChevronDown/></label>
       <button class="icon border" :disabled="!filtered.length" @click="download" title="导出筛选结果（不含标题）"><Download/></button>
      </div>
    </div>
    <div class="options"><div class="pills">
      <button v-for="[key,name,n] in choices" :key="key" :class="{picked:filter===key}" @click="filter=key" :title="key==='high'?'窗口占用 ≥ 80%':key==='active'?'最近 5 分钟有记录':''">{{name}} <span>{{n}}</span></button>
    </div><label class="sort"><ArrowDownUp :size="14"/><select v-model="sort" aria-label="排序"><option value="updated">最近更新</option><option value="total">累计用量</option><option value="today">今日用量</option><option value="ratio">窗口占用</option></select><ChevronDown :size="14"/></label></div>
    <div class="tr th"><span>会话 / 模型</span><span>{{sort==='today'?'今日 Token':'累计 Token'}}</span><span>上下文占用</span><span>最近更新</span></div>
    <button v-for="s in rows" :key="s.id" class="tr item" :class="{chosen:selected===s.id}" @click="choose(s)">
     <div class="namecell">
      <div class="bubble" :class="{live:active(s)}"><Pin v-if="isPinned(s.id)"/><GitFork v-else-if="s.parent"/><MessageSquare v-else/></div>
      <div class="name"><b :title="label(s)">{{label(s)}}</b><small><span>{{s.model||'模型未知'}}</span><span v-if="!hidden">{{project(s)}}</span><span v-if="s.archived">已归档</span></small></div>
     </div>
     <div class="tot" :title="hasUsage(s)?fmt(sort==='today'?s.today:s.total)+' Token':'暂无响应记录'"><b>{{short(quantity(s,sort==='today'?'today':'total'))}}</b><small>{{!hasUsage(s)?'暂无响应记录':sort==='today'?'累计 '+short(s.total):fmt(s.calls)+' 次响应'}}</small></div>
     <div class="usage" :class="cls(ratio(s))" :title="usageHint(s)"><div class="between"><b>{{pct(s)}}</b><small v-if="ratio(s)>=0" class="raw">{{short(s.used)}} / {{short(s.window)}}</small></div><div class="track"><div :style="{width:Math.min(100,Math.max(0,ratio(s)))+'%'}"></div></div></div>
     <div class="when" :title="stamp(s.updated)">{{ago(s.updated,now)}}<ChevronRight :size="15"/></div>
    </button>
    <div class="empty" v-if="!rows.length"><Search/>{{!status.ready?'等待数据':all.length?'没有匹配的会话':'会话目录中暂无记录'}}<button v-if="all.length" @click="clear">清空筛选</button></div>
    <div class="pager"><span>共 {{filtered.length}} 个会话</span><ElPagination :locale="zhCn" v-model:current-page="page" layout="prev, pager, next" :page-size="pageSize" :pager-count="5" :total="filtered.length"/></div>
  </article>
  <aside v-if="target&&filtered.length" class="card side">
    <div class="between"><h2>会话详情</h2><div class="flex">
      <button class="icon" :class="{marked:isPinned(selected)}" :title="isPinned(selected)?'取消固定':'固定到顶部'" @click="toggle(selected)"><Pin/></button>
      <button class="icon" title="展开详情" @click="panel='detail'"><ArrowUpRight/></button>
    </div></div>
    <h3 :title="label(target)">{{label(target)}}</h3>
    <div class="tags"><b>{{target.model||'模型未知'}}</b><span>{{project(target)}}</span></div>
    <div class="arc" :class="cls(ratio(target))" :title="usageHint(target)">
      <svg viewBox="0 0 240 144"><path class="rail" d="M 25 121 A 96 96 0 1 1 215 121" pathLength="100"/><path v-if="ratio(target)>0" class="arcbar" d="M 25 121 A 96 96 0 1 1 215 121" pathLength="100" :stroke-dasharray="Math.min(ratio(target),100)+' 100'"/></svg>
      <div><strong>{{ratio(target)<0?'—':ratio(target).toFixed(1)}}<em v-if="ratio(target)>=0">%</em></strong><small>上下文占用</small></div>
    </div>
    <div class="capacity">{{fmt(target.used)}} <span>/ {{fmt(target.window)}} Token</span></div>
    <div class="sampleAt" :title="stamp(target.measured)">{{target.measured?'最近采样 · '+ago(target.measured,now):'等待当前窗口采样'}}</div>
    <div v-if="high(target)" class="alert">窗口占用较高，剩余 {{remain(target)}} Token</div>
    <div class="divider"><h4>Token 明细</h4><b>{{fmt(quantity(target,'total'))}}</b></div>
    <template v-if="hasUsage(target)&&!target.cacheUnknown">
     <div class="stack" v-if="target.total"><i v-for="(n,i) in [target.cached,target.input-target.cached,target.output]" :key="i" :style="{width:(n/target.total*100)+'%'}"></i></div>
     <div class="splitRow" v-for="(n,i) in [target.cached,target.input-target.cached,target.output]" :key="i">
       <span><i :class="'dot d'+i"></i>{{['缓存输入','未缓存输入','输出'][i]}}</span><b>{{fmt(n)}}</b>
     </div>
    </template>
    <p v-else class="muted">{{target.cacheUnknown?'部分响应缺少缓存字段，暂不拆分。':target.indexed===false?'没有可读取的会话日志':'暂无响应记录，无法统计用量'}}</p>
    <div class="divider"><h4>上下文走势</h4><small>最近 {{samples.length}} 次采样</small></div>
    <Plot v-if="samples.length" :data="samples.map(s=>s.used/s.win*100)" :labels="samples.map(s=>clock(s.ts))" :dark="dark" fixed aria-label="上下文占用走势"/>
    <div v-else class="nothing">暂无采样记录</div>
    <button class="expand" @click="panel='detail'">查看响应与压缩明细 <ArrowUpRight :size="15"/></button>
    <div class="quick"><button @click="visit(3,selected)"><Network/>图谱</button><button @click="visit(4,selected)"><ListRestart/>恢复</button><button @click="visit(5,selected)"><ScanLine/>透视</button></div>
  </aside>
  <aside v-else class="card side empty"><MessageSquare/>选择会话查看详情</aside>
 </section>

 <section v-else-if="section===1&&!canMeasure" class="card empty"><Database/>暂无可统计的响应记录</section>
 <section v-else-if="section===1" class="layout analytic">
  <article class="card pad">
   <div class="between"><h2>每日用量</h2><div class="tools">
    <label class="select"><select v-model="series" aria-label="分析指标"><option value="total">Token 合计</option><option value="cached">缓存输入</option><option value="input">全部输入</option><option value="output">输出</option><option value="calls">响应次数</option></select><ChevronDown/></label>
    <label class="select"><select v-model.number="range" aria-label="分析区间"><option value="7">近 7 天</option><option value="30">近 30 天</option><option value="0">全部时间</option></select><ChevronDown/></label>
   </div></div>
   <h1 class="bigNum">{{fmt(sum(days,series))}}</h1><small>{{days[0].day}} 至 {{days.at(-1).day}} · 本机全部会话</small>
   <p v-if="days.some(d=>d.cacheUnknown)" class="muted">部分响应缺少缓存字段，缓存输入仅累计有记录的数值。</p>
   <Plot bars :dark="dark" :data="days.map(d=>d[series])" :labels="days.map(d=>d.day.slice(5))" aria-label="每日用量"/>
   <div class="matrix"><div v-for="[k,text] in [['input','输入'],['cached','其中缓存'],['output','输出'],['reasoning','其中推理'],['calls','响应次数'],['total','Token 合计']]" :key="k"><small>{{text}}</small><b>{{fmt(sum(days,k))}}</b></div></div>
  </article>
  <article class="card pad"><div class="between"><h2>累计用量排行</h2><small>全部时间</small></div>
    <button class="rank" v-for="(s,i) in rank" :key="s.id" @click="locate(s.id)"><small>{{i+1}}</small><b>{{label(s)}}</b><span>{{short(s.total)}}</span><ChevronRight :size="14"/></button>
  </article>
 </section>
 <section v-else-if="section===2" class="card pad">
  <div class="between"><div class="flex"><h2>压缩历史</h2><b class="count">{{packs.length}}</b></div><div class="tools">
   <label class="select"><select v-model="packGroup" aria-label="压缩耗时筛选"><option value="all">全部耗时</option><option value="60000">至少 1 分钟</option><option value="120000">至少 2 分钟</option></select><ChevronDown/></label>
   <label class="select"><select v-model="packSort" aria-label="压缩排序"><option value="ts">最近压缩</option><option value="duration">耗时最长</option></select><ChevronDown/></label>
  </div></div>
  <p class="muted">事件持续时间可能包含后台执行，不能直接当作等待时长。点击记录可查看对应会话。</p>
  <div class="scroll"><table><thead><tr><th>会话</th><th>记录时间</th><th>持续时间</th><th></th></tr></thead>
  <tbody><tr class="pointer" v-for="p in packs.slice((packPage-1)*15,packPage*15)" :key="p.id+p.ts" @click="locate(p.id)"><td><button>{{label(sessionMap.get(p.id)||p)}}</button></td><td>{{stamp(p.ts)}}</td><td :class="{warn:p.duration>=120000}">{{formatMs(p.duration)}}</td><td><ArrowUpRight :size="14"/></td></tr></tbody></table></div>
  <div class="empty" v-if="!packs.length">没有符合条件的压缩记录</div>
  <div class="pager"><span>共 {{packs.length}} 次</span><ElPagination v-model:current-page="packPage" layout="prev, pager, next" :page-size="15" :total="packs.length" :pager-count="5"/></div>
 </section>
 <BranchMap v-else-if="section===3" :key="status.instance" :sessions="all" :focus-id="focusId" :hidden="hidden" @open="inspect" @recover="visit(4,$event)"/>
 <template v-else>
  <div v-if="turnError" class="banner" role="alert"><CircleAlert :size="16"/>轮次同步失败，已保留上次加载的数据。<button @click="refreshTurns">重新加载</button></div>
  <section v-if="!turnsReady" class="card empty" role="status"><RefreshCw :class="{spin:turnPending}"/>{{turnError?'等待重新同步':'正在加载本地轮次统计'}}</section>
  <component v-else :is="section===4?Recovery:section===5?TokenLab:Portrait" :key="status.instance" :sessions="all" :turns="turns" :focus-id="focusId" :focus-turn="focusTurn" :profile="profile" :hidden="hidden" :dark="dark" @open="inspect" @branch="visit(3,$event)" @recover="visit(4,$event)" @lab="visit(5,$event)"/>
 </template>
 </template>
 <footer><span>Codex Insight 3.1　 ·　 本机分析</span><span>{{section<=2?'顶部指标覆盖所有目录　·　迷你图显示近 24 小时':'本机日志分析　·　不调用模型'}}</span></footer>
</main>
<div v-if="panel" class="overlay" @click.self="panel=''">
 <section class="drawer" role="dialog" aria-modal="true" :aria-label="panel==='help'?'统计说明':'会话详情'">
   <div class="between drawerHead"><h2>{{panel==='help'?'统计说明':'会话详情'}}</h2><button title="关闭" class="icon" @click="panel=''"><X/></button></div>
   <template v-if="panel==='help'">
    <div class="help">
    <h3>环境与待办怎样切换？</h3><p>工作台默认汇总所有环境。其余分析页跟随右上角的环境选择。用 Ctrl K 进入历史搜索，需要时再启用跨环境查询。环境管理提供独立的 Codex CLI 启动入口。打开隐私模式会隐藏标题及路径，分享前仍需检查导出文件。</p>
    <h3>关闭页面后还有提醒吗？</h3><p>可以在工作台的「提醒规则」中开启系统托盘提醒。保持托盘进程运行，关掉浏览器仍会检查新任务。浏览器通知需保留页面。</p>
    <h3>全文索引存什么？</h3><p>历史搜索默认按需读取日志。手动开启后，该环境的可搜索内容会以明文存入本机独立索引。在历史搜索中可关闭并删除。隐私模式只隐藏界面内容。</p>
    <h3>数据什么时候更新？</h3><p>默认每 2 秒检查本机新增日志。模型响应和上下文采样由 Codex 写入后显示，生成途中可能暂时没有新记录。右上角是服务最近一次成功扫描时间。</p>
    <h3>累计消耗和上下文有什么区别？</h3><p>累计消耗按响应 ID 去重，每次只计该次输入与输出。缓存算在输入中，推理算在输出中。继承的父会话累计值不计入分支，Token 总量不能换算为账号实际扣费。</p>
    <p>占用率取最近一条有效 token_count 的 last_token_usage.total_tokens 除以 model_context_window。与客户端扣除保留区、预估新增工具内容后的读数可能不同。压缩或切换窗口后等新采样，旧版无字段时显示暂无采样。</p>
    <h3>如何筛选？</h3><p>活跃指 5 分钟内有事件。高占用指最近采样 ≥ 80%，仅作提醒。固定的会话在筛选结果中优先显示。目录名相同时用一段标识区分。右上角眼睛按钮隐藏标题及目录名称，并清空搜索词。导出不含标题，但保留会话 ID 和时间。没有响应记录的用量在页面显示为 —，导出时留空。</p>
    <h3>如何复盘一个任务？</h3><p>从会话详情进入图谱查看来源与分支，进入恢复中心核对报错和已发生的操作，在 Token 透视中查看分支首次输入、间隔与上下文变化。画像里的任务类别来自本机中英文关键词规则，无法推断业务是否验收通过。缺少轮次 ID 的旧日志会尽量按开始和结束事件归并。</p>
    <h3>采集状态</h3><p><template v-if="ready">会话文件 {{status.found}} 份，异常日志 {{o.errors||0}} 条，读取失败 {{o.unreadable||0}} 份。{{o.catalog?'本地标题库可用。':'暂时以会话 ID 展示。'}}</template><template v-else>等待首次采集。</template><br>浏览器仅访问本机服务。统计库保存数值、分类和必要标识，不保存消息内容、工具参数或标题。</p>
    </div>
   </template>
   <template v-else-if="target">
    <h3>{{label(target)}}</h3><p class="muted">{{target.model||'模型未知'}}　·　{{project(target)}}</p>
    <div class="tools detailBtns"><button class="border" @click="toggle(selected)"><Pin :size="15"/>{{isPinned(selected)?'取消固定':'固定会话'}}</button><button class="border" @click="copyId"><Check v-if="copied" :size="15"/><Copy v-else :size="15"/>{{copied?'已复制':'复制 ID'}}</button><button class="border" v-if="sessionMap.has(target.parent)" @click="showSession(target.parent)"><GitFork :size="15"/>父会话</button></div>
    <div class="matrix"><div v-for="[key,name] in [['total','累计 Token'],['today','今日 Token'],['calls','模型响应'],['input','输入'],['cached','其中缓存'],['output','输出'],['reasoning','其中推理'],['compactions','压缩次数'],['used','上下文已用']]" :key="key"><small>{{name}}</small><b>{{fmt(quantity(target,key))}}</b></div></div>
    <div class="quick"><button @click="visit(3,selected)"><Network/>会话图谱</button><button @click="visit(4,selected)"><ListRestart/>恢复中心</button><button @click="visit(5,selected)"><ScanLine/>Token 透视</button></div>
    <p v-if="!hasUsage(target)" class="muted">暂无响应记录，无法统计用量。</p>
    <details v-if="resumeCommand&&target.indexed&&target.kind!=='agent'&&target.kind!=='review'" class="resume3" ref="resumeBox">
     <summary>在 Codex CLI 中继续会话</summary>
     <p>使用「{{current.name}}」打开历史会话。先检查是否仍有任务运行，核对 CLI 中的账号和工作目录。此操作不会发送消息。仅支持当前 CLI 能识别的会话。</p>
     <div class="tools"><button v-if="meta.interactive" class="border" :disabled="launching" @click="resume(true)">打开会话</button>
     <button class="border" :disabled="launching" @click="resume(false)">复制{{meta.windows?' PowerShell ':''}}命令</button></div>
     <code>{{resumeCommand}}</code><small role="status">{{resumeInfo}}</small>
    </details>
    <div class="divider"><h4>上下文占用　{{pct(target)}}</h4><small>窗口 {{fmt(target.window)}}</small></div>
    <small>最近采样　{{stamp(target.measured)}}　 ·　剩余 {{remain(target)}}</small>
    <Plot v-if="samples.length" :data="samples.map(s=>s.used/s.win*100)" :labels="samples.map(s=>clock(s.ts))" :dark="dark" fixed aria-label="上下文占用走势"/>
    <p v-if="failed" class="muted">加载明细失败 <button @click="loadDetail">重试</button></p>
    <template v-else-if="detail">
     <div class="divider"><h4>逐次响应</h4><small>最近 {{detail.responses.length}} 次</small></div>
     <div v-if="detail.responses.length" class="scroll"><table><thead><tr><th>时间</th><th>输入</th><th>缓存</th><th>输出</th><th>合计</th></tr></thead><tbody>
      <tr v-for="(r,i) in detail.responses" :key="i"><td :title="stamp(r.ts)">{{date(r.ts).slice(5)}} {{clock(r.ts)}}</td><td>{{fmt(r.input)}}</td><td>{{fmt(r.cached)}}</td><td>{{fmt(r.output)}}</td><td>{{fmt(r.input+r.output)}}</td></tr>
     </tbody></table></div><p v-else class="muted">暂无响应记录</p>
     <div class="divider"><h4>最近压缩记录</h4></div>
     <div v-for="r in detail.packs" :key="r.ts" class="splitRow"><span>{{stamp(r.ts)}}</span><b>{{formatMs(r.duration)}}</b></div>
     <p v-if="!detail.packs.length" class="muted">暂无压缩记录</p>
    </template>
   </template>
 </section>
</div>
</div>
</template>
