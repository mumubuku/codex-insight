<script setup>
import {computed, nextTick, onBeforeUnmount, onMounted, ref, watch} from 'vue'
import {ArrowUpRight, Bot, ChevronDown, ChevronLeft, ChevronRight, CircleAlert,
  CornerLeftUp, Crosshair, GitFork, Minus, Plus, RotateCcw, Scan, Search, X} from 'lucide-vue-next'
import {buildForest, isBackground, searchGroups} from './branchForest'
import {fmt, short, stamp} from './useMonitor'

const props=defineProps({
  sessions:{type:Array,default:()=>[]},
  hidden:Boolean,
  focusId:String
})
const emit=defineEmits(['open','recover'])
const term=ref(''), scope=ref('all'), includeBackground=ref(false), selected=ref('')
const forest=computed(()=>buildForest(props.sessions,includeBackground.value))
const results=computed(()=>searchGroups(forest.value.groups,term.value,props.hidden,scope.value))
const matches=computed(()=>results.value.flatMap(r=>r.matches))
const matchIds=computed(()=>new Set(matches.value.map(n=>n.id)))
const selectedNode=computed(()=>{
  const n=forest.value.nodes.get(selected.value)
  if(n?.session&&results.value.some(r=>r.group===n.group))return n
  return matches.value[0]||null
})
const group=computed(()=>selectedNode.value?.group)
const session=computed(()=>selectedNode.value?.session)
const deepest=computed(()=>group.value?.nodes.find(n=>n.level===group.value.depth))
const chain=computed(()=>{
  const ids=new Set()
  for(let n=selectedNode.value;n;n=n.parent)ids.add(n.id)
  return ids
})
const title=s=>!s?'上级不可见':(!props.hidden&&s.title)||'会话 '+s.id.slice(-7).toUpperCase()
const groupTitle=g=>{
  const {session,id}=g.root
  const suffix=!session||(!props.hidden&&session.title)?' · '+id.slice(-7):''
  return g.nodes.length+' 个会话 · '+title(session)+suffix
}
const kind=s=>s.kind==='agent'?'子代理':s.kind==='review'?'后台审查':s.kind==='user'?'主会话':'来源未知'
const issue={
  missing:'本机没有上级会话记录。虚线连接使用日志中的上级标识，不计入本组统计。',
  filtered:'上级在后台会话中。开启“含后台”可以查看完整关系。',
  cycle:'检测到循环引用。已忽略一条循环连接，起点和层级仅供浏览参考。'
}
const groupStats=computed(()=>{
  const g=group.value
  if(!g)return []
  return [['组内会话',g.nodes.length],['可见层级',g.layers],['用户消息',g.indexed?g.messages:null],
    ['压缩次数',g.indexed?g.compactions:null],['累计 Token',g.withUsage?g.total:null]]
})
const nodeStats=computed(()=>{
  const s=session.value
  if(!s)return []
  return [['用户消息','messages'],['交互轮次','turns'],['记录报错','failed'],['上下文压缩','compactions'],
    ['模型响应','calls'],['累计 Token','total']].map(([key,field])=>{
      const available=['calls','total'].includes(field)?s.calls>0:s.indexed!==false
      return [key,available?s[field]:null]
    })
})

function reset(){
  term.value=''
  scope.value='all'
}
watch(()=>props.hidden,()=>{term.value=''}, {flush:'sync'})
watch([term,scope],()=>{
  if(!matchIds.value.has(selected.value))selected.value=matches.value[0]?.id||''
})
// Consume a navigation request once, even when the first scan finishes late.
// Subsequent live updates shouldn't pull the user back to the original node.
let waitingFor=''
watch([()=>props.focusId,()=>props.sessions],([id,sessions],[oldId])=>{
  if(id!==oldId)waitingFor=id||''
  if(!waitingFor)return
  const s=sessions.find(s=>s.id===waitingFor)
  if(!s)return
  waitingFor=''
  if(isBackground(s))includeBackground.value=true
  reset()
  selected.value=s.id
},{immediate:true})
watch(selectedNode,n=>{if(n)selected.value=n.id},{immediate:true})
function chooseGroup(event){
  const g=results.value.find(r=>r.group.root.id===event.target.value)
  if(g)selected.value=g.matches[0].id
}
function choose(id){
  if(!id)return
  if(id===selected.value)center()
  else selected.value=id
}
function cycleMatches(dir){
  const i=matches.value.findIndex(n=>n.id===selected.value)
  const k=i===-1?(dir>0?0:matches.value.length-1):(i+dir+matches.value.length)%matches.value.length
  choose(matches.value[k]?.id)
}

const pane=ref(null), width=ref(640),height=ref(445),zoom=ref(null)
const left=ref(0),top=ref(0)
function measure(){
  if(!pane.value)return
  width.value=pane.value.clientWidth
  height.value=pane.value.clientHeight
}
let observer
onMounted(()=>{
  observer=new ResizeObserver(measure)
  if(pane.value)observer.observe(pane.value)
})
watch(pane,el=>{
  observer?.disconnect()
  if(el)observer?.observe(el)
})
onBeforeUnmount(()=>observer?.disconnect())
const scale=computed(()=>{
  if(zoom.value!==null)return zoom.value
  const g=group.value
  if(!g)return 1
  if(g.width*184<=width.value&&g.depth<5)return 2
  if(g.width*52<=width.value&&g.depth<10)return 1
  return 0
})
const layout=computed(()=>{
  const g=group.value
  if(!g)return null
  const level=scale.value
  const dx=[38,58,184][level],dy=[42,61,88][level]
  // The two extra pixels prevent an unnecessary scrollbar at fractional widths.
  const w=Math.max(g.width*dx,width.value-2),h=Math.max((g.depth+1)*dy+14,height.value-2)
  const stepX=Math.min(dx*1.6,w/g.width), stepY=Math.min(dy*1.35,(h-14)/(g.depth+1))
  const x=n=>w/2+(n.column-(g.width-1)/2)*stepX
  const y=n=>h/2+(n.level-g.depth/2)*stepY
  return {w,h,x,y}
})
function onScroll(e){
  left.value=e.target.scrollLeft
  top.value=e.target.scrollTop
}
// Keep exceptionally wide or long maps cheap to paint. The node selector
// remains an accessible path to every session, including offscreen ones.
const drawing=computed(()=>{
  if(!group.value)return null
  const {x,y,w,h}=layout.value
  const clip=group.value.plot.length>400
  const l=clip?Math.max(0,left.value-220):0, t=clip?Math.max(0,top.value-100):0
  const r=clip?Math.min(w,left.value+width.value+220):w
  const b=clip?Math.min(h,top.value+height.value+100):h
  const points=[],lines=[]
  for(const n of group.value.plot){
    const u=x(n),v=y(n)
    if(u>=l&&u<=r&&v>=t&&v<=b)points.push({node:n,position:{left:u+'px',top:v+'px'}})
    const p=n.parent
    if(!p)continue
    const a=x(p),c=y(p),mid=(c+v)/2
    if(Math.max(u,a)<l||Math.min(u,a)>r||v<t||c>b)continue
    lines.push({id:n.id,ghost:!p.session,path:`M${a},${c} C${a},${mid} ${u},${mid} ${u},${v}`})
  }
  const vw=Math.max(1,r-l), vh=Math.max(1,b-t)
  return {points,lines,viewBox:[l,t,vw,vh].join(' '),position:{width:vw+'px',height:vh+'px',left:l+'px',top:t+'px'}}
})
function center(){
  const n=selectedNode.value,el=pane.value
  if(!n||!el)return
  const {x,y}=layout.value
  el.scrollLeft=x(n)-el.clientWidth/2
  el.scrollTop=y(n)-el.clientHeight/2
}
watch(()=>group.value?.root.id,()=>{zoom.value=null})
watch([()=>selectedNode.value?.id,()=>group.value?.root.id,scale,width,height,
  ()=>selectedNode.value?.level,()=>selectedNode.value?.column],()=>nextTick(center),{immediate:true})

let drag=null
function panStart(e){
  if(e.pointerType!=='mouse'||e.button!==0||e.target.closest('button'))return
  const el=pane.value
  drag={x:e.clientX+el.scrollLeft,y:e.clientY+el.scrollTop}
  el.setPointerCapture(e.pointerId)
}
function panMove(e){
  if(!drag)return
  pane.value.scrollLeft=drag.x-e.clientX
  pane.value.scrollTop=drag.y-e.clientY
}
</script>
<template>
<section class="layout branch-map">
 <article class="card bm-main">
  <div class="between bm-head">
    <div class="flex"><h2>同源会话</h2><span class="count">{{fmt(results.length)}} 组</span></div>
    <div class="flex bm-filters">
      <label class="search">
        <Search :size="15"/>
        <input :key="String(hidden)" v-model="term" :placeholder="hidden?'搜索 ID 或模型':'搜索标题、目录、ID 或模型'" aria-label="搜索图谱会话" autocomplete="off" :spellcheck="false" @keydown.enter="cycleMatches(1)">
        <button v-if="term" @click="term=''" title="清空搜索"><X :size="15"/></button>
      </label>
      <label class="select"><select v-model="scope" aria-label="关系筛选">
        <option value="all">全部关系</option>
        <option value="linked">多个会话</option>
        <option value="single">独立会话</option>
        <option value="broken">关系缺失或异常</option>
      </select><ChevronDown/></label>
      <button v-if="forest.background" class="border bm-bg" :class="{active:includeBackground}" :aria-pressed="includeBackground" @click="includeBackground=!includeBackground" title="包含子代理和后台审查"><Bot :size="16"/>含后台 {{fmt(forest.background)}}</button>
    </div>
  </div>
  <div v-if="term.trim()&&matches.length" class="flex bm-find">
    匹配 {{fmt(matches.length)}} 个会话，保留组内上下级关系
    <button class="icon" @click="cycleMatches(-1)" title="上个匹配"><ChevronLeft/></button>
    <button class="icon" @click="cycleMatches(1)" title="下个匹配"><ChevronRight/></button>
  </div>
  <template v-if="group">
    <div class="flex bm-switch">
      <GitFork :size="17"/>
      <label class="select"><select :value="group.root.id" @change="chooseGroup" aria-label="选择同源会话组">
        <option v-for="{group:g} in results" :key="g.root.id" :value="g.root.id">{{groupTitle(g)}}</option>
      </select><ChevronDown/></label>
    </div>
    <div class="bm-numbers">
      <div v-for="[key,n] in groupStats" :key="key"><small>{{key}}</small><strong :title="fmt(n)">{{key==='累计 Token'?short(n):fmt(n)}}</strong></div>
    </div>
    <div v-if="group.root.reason" class="bm-note"><CircleAlert :size="15"/>{{issue[group.root.reason]}}</div>
    <div class="between bm-controls">
      <div class="flex">
        <button class="icon" :disabled="scale===0" @click="zoom=scale-1" title="缩小"><Minus/></button>
        <button class="icon" :disabled="scale===2" @click="zoom=scale+1" title="放大并显示标题"><Plus/></button>
        <button class="bm-control" @click="zoom=null;nextTick(center)" title="自动选择显示比例"><Scan :size="16"/>自适应</button>
        <button class="bm-control" @click="center" title="定位当前会话"><Crosshair :size="16"/>定位</button>
      </div>
      <div class="flex bm-key"><span><i/>当前路径</span><span v-if="group.background"><i class="dotted"/>后台会话</span><span v-if="term.trim()"><i class="found"/>搜索匹配</span></div>
    </div>
    <div ref="pane" class="bm-pane" :class="'bm-scale-'+scale" @scroll.passive="onScroll"
        @pointerdown="panStart" @pointermove="panMove" @lostpointercapture="drag=null"
        role="group" aria-label="会话关系图，可拖动画布或滚动">
      <div class="bm-space" :style="{width:layout.w+'px',height:layout.h+'px'}">
        <svg aria-hidden="true" :style="drawing.position" :viewBox="drawing.viewBox">
          <path v-for="l in drawing.lines" :key="l.id" :d="l.path" :class="{trace:chain.has(l.id),ghost:l.ghost}"/>
        </svg>
        <template v-for="{node:n,position} in drawing.points" :key="n.id">
          <button v-if="n.session" class="bm-node" :style="position"
            :class="{trace:chain.has(n.id),current:n.id===selectedNode.id,bg:isBackground(n.session),match:term.trim()&&matchIds.has(n.id)}"
            :title="n.number+' · '+title(n.session)+' · '+kind(n.session)"
            :aria-label="n.number+' · '+title(n.session)+' · '+kind(n.session)"
            :aria-pressed="n.id===selectedNode.id" @click="choose(n.id)">
            <strong>{{n.number}}</strong>
            <span v-if="scale===2"><b>{{title(n.session)}}</b><small>{{kind(n.session)}} · {{n.session.calls?short(n.session.total)+' Token':'用量未知'}}</small></span>
          </button>
          <span v-else class="bm-node bm-ghost" :style="position" title="上级不可见">{{scale===2?'上级不可见':'?'}}</span>
        </template>
      </div>
    </div>
    <div class="bm-caption">
      <span>{{group.nodes.length===1&&!group.root.reason?'本机未记录此会话的上下级关系。':'从上到下显示父子关系。数字是组内编号，可拖动或滚动画布。'}}</span>
      <span>有用量记录 {{group.withUsage}} / {{group.nodes.length}} · 仅累计可用记录</span>
    </div>
  </template>
  <div v-else class="empty" role="status">
    <GitFork/>
    {{!sessions.length?'本机暂无会话':!forest.groups.length?'目前只有后台会话':'没有匹配的会话'}}
    <button v-if="term||scope!=='all'" @click="reset">清空筛选</button>
    <button v-if="sessions.length&&!forest.groups.length" @click="includeBackground=true">显示后台会话</button>
  </div>
 </article>

 <aside v-if="session" class="card bm-side">
  <div class="between">
    <h2>节点详情</h2>
    <span class="count">{{kind(session)}}</span>
  </div>
  <label class="select bm-jump"><select :value="session.id" @change="choose($event.target.value)" aria-label="选择组内会话">
    <option v-for="n in group.nodes" :value="n.id" :key="n.id">{{n.number}} · {{title(n.session)}}</option>
  </select><ChevronDown/></label>
  <h3 :title="title(session)">{{title(session)}}</h3>
  <p class="bm-meta">{{session.model||'模型未知'}}<template v-if="!hidden"> · {{session.project||'无工作目录'}}</template></p>
  <p class="bm-meta" v-if="session.created">创建时间 · {{stamp(session.created)}}</p>
  <p class="bm-meta">最近更新 · {{stamp(session.updated)}}</p>
  <div class="matrix bm-values">
    <div v-for="[name,v] in nodeStats" :key="name"><small>{{name}}</small><b :title="fmt(v)">{{name==='累计 Token'?short(v):fmt(v)}}</b></div>
  </div>
  <div class="bm-actions">
    <button @click="emit('open',session.id)">会话详情 <ArrowUpRight :size="15"/></button>
    <button @click="emit('recover',session.id)"><RotateCcw :size="15"/>恢复中心</button>
  </div>
  <div class="divider"><h4>相邻会话</h4><small>第 {{selectedNode.level+(group.root.session?1:0)}} 层 · 下级 {{selectedNode.children.length}} 个</small></div>
  <div v-if="group.layers>2" class="flex bm-path-links">
    <button v-if="group.root.session" @click="choose(group.root.id)">回到起点</button>
    <button @click="choose(deepest.id)">定位最深分支</button>
  </div>
  <button v-if="selectedNode.parent?.session" class="bm-relative" @click="choose(selectedNode.parent.id)" :title="title(selectedNode.parent.session)">
    <CornerLeftUp :size="15"/><small>上级 {{selectedNode.parent.number}}</small>
    <span>{{title(selectedNode.parent.session)}}</span>
  </button>
  <p v-else class="bm-meta">{{group.root.reason?'上级关系不完整':'这是本组的起点'}}</p>
  <label v-if="selectedNode.children.length>6" class="select bm-jump"><select value="" @change="choose($event.target.value)" aria-label="选择直接下级">
    <option disabled value="">选择直接下级</option>
    <option v-for="n in selectedNode.children" :value="n.id" :key="n.id">{{n.number}} · {{kind(n.session)}} · {{title(n.session)}}</option>
  </select><ChevronDown/></label>
  <template v-else>
    <button v-for="n in selectedNode.children" :key="n.id" class="bm-relative" @click="choose(n.id)" :title="title(n.session)">
      <Bot v-if="isBackground(n.session)" :size="15"/><GitFork v-else :size="15"/><small>下级 {{n.number}}</small>
      <span>{{title(n.session)}}</span>
    </button>
  </template>
  <p class="bm-info">按日志中的分支和代理来源连接。相同工作目录本身不会建立关系。只统计当前组内显示的会话。</p>
 </aside>
</section>
</template>
<style scoped>
.branch-map{align-items:start}
.bm-main,.bm-side{padding:20px 22px}
.bm-main:only-child{grid-column:1/-1}
.bm-head,.bm-controls,.bm-caption,.bm-filters,.bm-key{flex-wrap:wrap}
.bm-head{row-gap:12px}
.bm-filters{min-width:0}
.bm-filters .search{width:225px}
.bm-filters .select{max-width:130px}
.bm-bg{padding:0 10px;white-space:nowrap}
.bm-bg.active,.bm-control:hover{background:var(--soft);color:var(--brand)}
.bm-bg.active{border-color:color-mix(in srgb,var(--accent) 48%,var(--rule))}
.bm-find{font-size:12px;color:var(--sub);margin-top:6px;gap:4px}
.bm-find button{flex-shrink:0}
.bm-switch{color:var(--brand);margin:17px 0 14px}
.bm-switch .select{flex:1;min-width:0;border:0;background:var(--hover);color:var(--fg)}
.branch-map select{min-width:0;text-overflow:ellipsis}
.bm-numbers{display:grid;grid-template-columns:repeat(5,minmax(0,1fr));padding:0 0 15px;border-bottom:1px solid var(--rule)}
.bm-numbers>div{padding-left:16px;border-left:1px solid var(--rule)}
.bm-numbers>div:first-child{padding:0;border:0}
.bm-numbers strong{display:block;font-size:clamp(17px,1.5vw,21px);font-weight:650}
.bm-note{display:flex;gap:8px;padding:8px 12px;margin-top:10px;border-radius:8px;background:var(--soft);color:var(--sub);font-size:13px}
.bm-note svg{margin-top:2px;color:var(--brand)}
.bm-controls{padding:9px 0}
.bm-controls .flex{gap:5px}
.bm-controls .icon:disabled{opacity:.4;cursor:default;color:var(--hint);background:none}
.bm-control,.bm-key{font-size:12px;color:var(--sub)}
.bm-control{padding:6px;border-radius:7px;gap:5px}
.bm-key span{display:inline-flex;gap:6px;align-items:center;margin-right:7px}
.bm-key i{background:var(--accent);width:10px;height:10px;border-radius:50%}
.bm-key i.dotted{background:none;border:1px dashed var(--sub)}
.bm-key i.found,.bm-node.match:after{background:var(--green)}
.bm-pane{
  position:relative;overflow:auto;cursor:grab;isolation:isolate;user-select:none;
  height:clamp(380px,49vh,590px);border:1px solid var(--rule);border-radius:13px;
  background:radial-gradient(circle,var(--rule) 1px, transparent 1.3px) 0 0/17px 17px,var(--hover);
  scrollbar-width:thin;scrollbar-color:var(--hint) transparent
}
.bm-pane:active{cursor:grabbing}
.bm-space{position:relative}
.bm-space svg{position:absolute;pointer-events:none}
.bm-space path{stroke:color-mix(in srgb,var(--hint) 49%,var(--rule));stroke-width:1.8;fill:none}
.bm-space path.trace{stroke:var(--accent);stroke-width:2.5}
.bm-space path.ghost{stroke-dasharray:4,3}
.bm-node{
  position:absolute;transform:translate(-50%,-50%);border-radius:50%;display:flex;align-items:center;justify-content:center;
  background:var(--card);border:1.5px solid color-mix(in srgb,var(--hint) 46%,var(--rule));color:var(--sub);
  width:39px;height:39px;font-size:13px;box-shadow:0 2px 5px #0b123810
}
.bm-node strong{font-weight:600}
.bm-node.trace{border-color:var(--accent);color:var(--brand);background:var(--soft)}
.bm-node.bg{border-style:dashed;border-width:2px}
.bm-node.current{background:var(--brand);border-color:var(--brand);color:var(--card);box-shadow:0 0 0 4px color-mix(in srgb,var(--accent) 20%,transparent)}
.bm-node.current.bg{border-color:var(--card)}
.bm-node.match:after{content:'';position:absolute;right:-2px;top:-2px;width:8px;height:8px;border:2px solid var(--card);border-radius:50%}
.bm-node:hover{border-color:var(--brand);box-shadow:0 0 0 4px color-mix(in srgb,var(--brand) 15%,transparent)}
.bm-scale-0 .bm-node{width:30px;height:30px;font-size:11px}
.bm-scale-0 .bm-node strong{letter-spacing:-.3px}
.bm-scale-2 .bm-node{width:166px;height:59px;border-radius:12px;padding:8px 10px;gap:9px;text-align:left}
.bm-scale-2 .bm-node span{flex:1;min-width:0}
.bm-scale-2 .bm-node b,.bm-scale-2 .bm-node small{display:block;overflow:hidden;white-space:nowrap;text-overflow:ellipsis}
.bm-scale-2 .bm-node b{font-weight:600}
.bm-scale-2 .bm-node small{font-size:11px;color:inherit;opacity:.88}
.bm-ghost{border-style:dashed}
.bm-caption{display:flex;justify-content:space-between;gap:6px;color:var(--sub);font-size:12px;margin-top:12px}
.bm-jump{margin:15px 0 10px;width:100%}
.bm-side h3{overflow-wrap:anywhere;display:-webkit-box;-webkit-line-clamp:3;-webkit-box-orient:vertical;overflow:hidden;font-size:15px;font-weight:600}
.bm-meta,.bm-info{font-size:12px;color:var(--sub);margin-top:6px;overflow-wrap:anywhere}
.bm-values{margin:16px 0}
.bm-values>div{padding:10px}
.bm-values b{font-size:15px;font-weight:600}
.bm-actions{display:flex;gap:9px}
.bm-actions button{flex:1;border:1px solid var(--rule);border-radius:9px;font-size:13px;padding:9px 3px;color:var(--sub)}
.bm-actions button:first-child{color:var(--brand);background:var(--soft);border-color:transparent;font-weight:600}
.bm-actions button:hover{border-color:var(--brand)}
.bm-relative{display:flex;width:100%;padding:9px 6px;color:var(--sub);text-align:left;border-radius:7px;font-size:13px}
.bm-relative span{flex:1;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;min-width:0}
.bm-relative small{min-width:50px}
.bm-relative svg,.bm-relative:hover{color:var(--brand)}
.bm-relative:hover{background:var(--hover)}
.bm-path-links{margin-bottom:7px}
.bm-path-links button{color:var(--brand);background:var(--soft);padding:5px 8px;border-radius:6px;font-size:12px}
.bm-info{border-top:1px solid var(--rule);padding-top:14px;margin-top:16px;line-height:1.75}
@media(max-width:1200px){
  .bm-main,.bm-side{padding:17px}
  .bm-filters .search{width:190px}
}
@media(max-width:940px){
  .bm-side .bm-jump{max-width:100%}
  .bm-pane{height:385px}
}
@media(max-width:650px){
  .bm-main,.bm-side{padding:14px}
  .bm-filters{width:100%;gap:7px}
  .bm-filters .search{width:100%;flex:none;order:-1}
  .bm-filters .select{flex:1;min-width:0;max-width:none}
  .bm-filters .bm-bg{padding:0 8px}
  .bm-numbers{grid-template-columns:repeat(3,minmax(0,1fr));gap:8px 0}
  .bm-numbers>div{border:0;padding:0}
  .bm-numbers strong{font-size:16px}
  .bm-caption,.bm-key{font-size:11px}
  .bm-pane{height:340px}
  .bm-controls{gap:6px}
  .bm-controls .bm-key{width:100%}
}
</style>
