<script setup>
import {ref,computed,watch,onMounted,onBeforeUnmount} from 'vue'
import {ChevronDown,ChevronLeft,ChevronRight,Network,Copy,Check,ScanLine,ArrowUpRight,Search,X,ListRestart,CircleAlert} from 'lucide-vue-next'
import {fmt,short,stamp} from './useMonitor'
import AnalysisScope from './AnalysisScope.vue'
import {defaultScope,selectTurns,isMachine,label} from './turnInsights'
import {errors,kinds,topic,state,recoveryRows,advice,handoff} from './recovery'
import {envUrl} from './profiles'
const props=defineProps({sessions:Array,turns:Array,hidden:Boolean,focusId:String,dark:Boolean,focusTurn:String,profile:String})
const emit=defineEmits(['open','branch','lab'])
const scope=ref(defaultScope()),now=ref(Date.now()),keyword=ref(''),focus=ref(''),group=ref('issues'),reason=ref(''),page=ref(0),choice=ref('')
const copied=ref(false),promptBox=ref(null)
const names=ref(null),loadingFiles=ref(false),filesFailed=ref(false)
let request
function closeFiles(){
  request?.abort();request=null
  names.value=null;filesFailed.value=false;loadingFiles.value=false
}
async function showFiles(){
  if(props.hidden||!current.value)return
  closeFiles()
  const t=current.value.row,task=request=new AbortController()
  loadingFiles.value=true
  try{
    const res=await fetch(envUrl('/api/session/'+encodeURIComponent(t.sid)+'/changes?turn='+encodeURIComponent(t.key),props.profile),{signal:task.signal,cache:'no-store'})
    if(!res.ok)throw Error()
    const list=await res.json()
    if(task===request&&!props.hidden)names.value=list
  }catch{if(request===task)filesFailed.value=true}
  finally{if(request===task)loadingFiles.value=false}
}
const view=computed(()=>selectTurns(props.sessions,props.turns,scope.value,now.value))
const rows=computed(()=>recoveryRows(view.value,now.value))
const name=s=>label(s,props.hidden)
const session=computed(()=>props.sessions.find(s=>s.id===focus.value))
const pool=computed(()=>rows.value.filter(x=>(!focus.value||x.session.id===focus.value)&&(!reason.value||x.row.category===reason.value)&&
  (name(x.session)+' '+x.session.id).toLowerCase().includes(keyword.value.trim().toLowerCase())))
const filters=[
 ['issues','异常与中断',x=>x.failed||x.stopped||x.missing],
 ['last','末轮待核对',x=>x.last],
 ['repeat','连续报错',x=>x.repeat],
 ['resume','续做',x=>x.row.resume],
 ['all','全部轮次',()=>true]
]
const filtered=computed(()=>pool.value.filter(filters.find(f=>f[0]===group.value)[2]))
const perPage=8
const visible=computed(()=>filtered.value.slice(page.value*perPage,(page.value+1)*perPage))
const current=computed(()=>visible.value.find(f=>f.key===choice.value)||visible.value[0])
const suggestions=computed(()=>current.value?advice(current.value,now.value):[])
const draft=computed(()=>current.value?handoff(current.value,now.value):'')
const reasonList=computed(()=>Object.entries(errors).map(([k,n])=>[k,n,rows.value.filter(f=>f.row.category===k).length]))
const cards=computed(()=>[
 ['报错轮次',pool.value.filter(x=>x.failed).length,'failed'],['中断轮次',pool.value.filter(x=>x.stopped).length,'stopped'],
 ['报错后续做',pool.value.filter(x=>x.row.resume&&x.prev?.status==='failed').length,'resume'],
 ['末轮待核对',pool.value.filter(x=>x.last).length,'last']
])
const outcomes=computed(()=>{
 const matches=pool.value.filter(x=>x.row.resume&&x.prev?.status==='failed')
 return [[true,'用量上限'],[false,'其他错误']].map(([limit,title])=>{
   const group=matches.filter(x=>(x.prev.category==='limit')===limit)
   return {title,n:group.length,failed:group.filter(x=>x.failed).length,done:group.filter(x=>x.row.status==='completed').length}
 }).filter(x=>x.n)
})
const duration=ms=>ms<0?'时长未知':ms<60000?(ms/1000).toFixed(1)+' 秒':Math.floor(ms/60000)+' 分 '+Math.floor(ms%60000/1000)+' 秒'
const subject=t=>t.resume?'简短续做':topic[Object.entries(t.topics).sort((a,b)=>b[1]-a[1])[0]?.[0]]||'未归类'
function reset(){scope.value=defaultScope();keyword.value='';focus.value='';reason.value='';group.value='all'}
function jump(t){
 if(!t)return
 const id=t.sid+'/'+t.key
 if(!filtered.value.some(f=>f.key===id)){
   reset();focus.value=t.sid;scope.value.includeAgents=isMachine(props.sessions.find(s=>s.id===t.sid)||{})
 }
 const idx=filtered.value.findIndex(f=>f.key===id)
 if(idx>=0){page.value=Math.floor(idx/perPage);choice.value=id}
}
watch([group,reason,keyword,scope,focus],()=>{page.value=0;choice.value=''}, {deep:true,flush:'sync'})
watch(()=>props.hidden,()=>{keyword.value='';copied.value=false})
watch(()=>[props.focusId,props.focusTurn],([id,turn])=>{
 if(id){
   reset();focus.value=id;scope.value.includeAgents=isMachine(session.value||{})
   if(turn)jump({sid:id,key:turn})
 }
},{immediate:true})
watch(filtered,items=>{
 const pos=items.findIndex(x=>x.key===choice.value)
 if(pos!==-1)page.value=Math.floor(pos/perPage)
 else if(page.value*perPage>=items.length)page.value=0
})
watch([()=>current.value?.key,()=>current.value?.row.changes,()=>props.hidden],()=>{copied.value=false;closeFiles()},{flush:'sync'})
function flip(n){choice.value='';page.value+=n}
let timer,copyReset
onMounted(()=>timer=setInterval(()=>now.value=Date.now(),30000))
onBeforeUnmount(()=>{closeFiles();clearInterval(timer);clearTimeout(copyReset)})
async function copy(){
 const value=draft.value
 try{await navigator.clipboard.writeText(value);if(draft.value===value){copied.value=true;clearTimeout(copyReset);copyReset=setTimeout(()=>copied.value=false,2200)}}
 catch{promptBox.value.open=true;promptBox.value.querySelector('textarea').select()}
}
</script>
<template>
<div class="rec a-panel">
 <AnalysisScope v-model="scope" caption="恢复" :sessions="sessions" :view="view" :hidden="hidden"/>
 <div v-if="focus" class="rec-focus"><span>已定位 · {{session?name(session):'会话已移除'}}</span><button @click="reset"><X :size="14"/>查看全部会话</button></div>
 <div class="rec-metrics"><section class="card" v-for="[text,value,k] in cards" :key="k"><span>{{text}}</span><b>{{fmt(value)}}</b></section></div>
 <div v-if="outcomes.length&&group==='resume'" class="card rec-results">
  <h3>报错后续做的结果</h3>
  <p v-for="o in outcomes" :key="o.title">{{o.title}}后续做 {{o.n}} 轮，{{o.done}} 轮正常结束，{{o.failed}} 轮再次报错，{{o.n-o.done-o.failed}} 轮中断或缺结束信号。</p>
  <small>按当前筛选内的续做轮统计，上次错误取同一会话紧邻的前轮。历史结果不代表未来成功率。</small>
 </div>
 <section class="card rec-list">
  <div class="rec-filter">
   <div class="rec-tabs"><button v-for="[k,n,f] in filters" :key="k" :aria-pressed="group===k" @click="group=k">{{n}} <small>{{pool.filter(f).length}}</small></button></div>
   <div class="rec-controls">
    <label class="search"><Search :size="16"/><input :key="String(hidden)" autocomplete="off" v-model="keyword" placeholder="标题或会话 ID" aria-label="搜索恢复会话"><button v-if="keyword" @click="keyword=''" aria-label="清空搜索"><X :size="14"/></button></label>
    <label class="select"><select v-model="reason" aria-label="错误类别"><option value="">所有结果</option><option v-for="[k,n,count] in reasonList" :key="k" :value="k">{{n}} · {{count}}</option></select><ChevronDown/></label>
   </div>
  </div>
  <div v-if="!current" class="empty"><ListRestart/>{{view.invalid?'请调整日期范围':!turns.length?'暂无轮次记录':group==='issues'?'当前范围没有异常或中断记录':'没有匹配的轮次'}}<button v-if="turns.length" @click="reset">查看全部轮次</button></div>
  <div v-else class="rec-grid">
   <div class="rec-index">
    <button v-for="x in visible" :key="x.key" class="rec-item" :aria-pressed="x.key===current.key" @click="choice=x.key">
      <b>{{name(x.session)}}</b><span><strong :class="{rcBad:x.failed}">{{state(x.row,now)}}</strong> · {{subject(x.row)}}</span>
      <small>{{stamp(x.row.ts)}}　{{duration(x.row.duration)}}</small>
    </button>
    <div class="rec-pages"><button class="icon" :disabled="!page" @click="flip(-1)" title="恢复上一页"><ChevronLeft/></button>{{page+1}} / {{Math.ceil(filtered.length/perPage)}}<button class="icon" :disabled="(page+1)*perPage>=filtered.length" @click="flip(1)" title="恢复下一页"><ChevronRight/></button></div>
   </div>
   <div class="rec-detail">
    <div class="rec-head"><div><h2>{{name(current.session)}}</h2><small>{{stamp(current.row.ts)}} · {{duration(current.row.duration)}} · {{current.row.inferred?'边界由记录推定':subject(current.row)}}</small></div>
     <div class="rec-nav"><button @click="emit('branch',current.row.sid)"><Network/>图谱</button><button @click="emit('lab',current.row.sid)"><ScanLine/>透视</button><button @click="emit('open',current.row.sid)">详情<ArrowUpRight/></button></div>
    </div>
    <div class="rec-path">
     <button v-for="(t,i) in [current.prev,current.row,current.next]" :key="i" :class="{rcHere:i===1}" :disabled="!t||i===1" @click="jump(t)">
      <small>{{['上一轮','选中轮次','下一轮'][i]}}</small><b :class="{rcBad:t?.status==='failed'}">{{state(t,now)}}</b><small v-if="t">{{t.calls?fmt(t.calls)+' 条响应':'无用量记录'}}</small>
     </button>
    </div>
    <p class="rec-hint">相邻轮次按同一会话的完整历史展示。切换到筛选外的轮次会重置范围。正常结束仅表示该轮未记录错误。</p>
    <h3>已记录的动作</h3>
    <div class="rec-counts"><span>{{fmt(current.row.commands)}} 条命令</span><span>{{fmt(current.row.changes)}} 次文件变更 · {{fmt(current.row.files)}} 个文件项</span><span>{{fmt(current.row.tools)}} 次工具调用</span><span>{{fmt(current.row.compactions)}} 次压缩</span><span>{{current.row.calls?short(current.row.input+current.row.output):'—'}} Token</span></div>
    <div class="rec-files" v-if="current.row.files&&!hidden&&!current.row.inferred">
      <button v-if="!names" @click="showFiles" :disabled="loadingFiles">{{loadingFiles?'读取本轮记录…':filesFailed?'读取失败，点击重试':'按需查看变更文件名'}}</button>
      <template v-else>
        <button @click="closeFiles">收起文件名</button>
        <small>{{names.length?'仅显示日志中的文件名，同名合并，最多 50 个。实际状态请在工作区核对。':'没有匹配的文件名记录。'}}</small>
        <div><code v-for="n in names" :key="n">{{n}}</code></div>
      </template>
    </div>
    <details v-if="current.row.activity.length" class="rec-events">
      <summary>最近 {{current.row.activity.length}} 条操作 · 仅显示动作类别与结果</summary>
      <div v-for="(a,i) in current.row.activity" :key="i"><span>{{stamp(a.ts)}}</span><span>{{kinds[a.kind]||'操作'}}{{a.files?' × '+a.files:''}}</span><b :class="{rcBad:a.status==='failed'}">{{a.status==='completed'?'已结束':a.status==='failed'?'失败':'结果未知'}}</b></div>
    </details>
    <div class="rec-guide"><h3><CircleAlert :size="16"/>继续前请核对</h3><ul><li v-for="s in suggestions" :key="s">{{s}}</li></ul></div>
    <div class="rec-bottom"><button class="rec-copy" @click="copy"><Check v-if="copied" :size="16"/><Copy v-else :size="16"/>{{copied?'已复制':'复制续做提示'}}</button><small>粘贴到对应的原会话中使用。不会自动重跑任何操作。</small></div>
    <details ref="promptBox" class="rec-preview"><summary>预览提示内容</summary><textarea readonly aria-label="续做提示" :value="draft"></textarea></details>
   </div>
  </div>
 </section>
 <p class="rec-hint">待核对指完整会话最后一轮报错、中断或缺结束记录。开始后超过 30 分钟没有新事件会标为缺结束记录。动作按日志与命令特征识别，可能漏记或误判，文件项包含重复修改。简短的中英文续做短语仅在轮次第一条消息中识别。</p>
</div>
</template>
<style scoped>
.rec-results{padding:16px 20px}.rec-results p{margin:6px 0;color:var(--sub)}
.rec-files{margin:10px 0 12px}.rec-files button{font-size:13px;color:var(--brand);margin-right:12px}.rec-files code{display:inline-block;padding:4px 8px;margin:5px 6px 0 0;background:var(--soft);border-radius:6px;overflow-wrap:anywhere;max-width:100%}
.rec{display:grid;grid-template-columns:minmax(0,1fr);gap:16px}.rec-focus,.rec-filter,.rec-controls,.rec-tabs,.rec-nav,.rec-bottom,.rec-pages,.rec-head,.rec-counts,.rec-guide h3{display:flex;gap:9px;align-items:center;flex-wrap:wrap}
.rec-focus,.rec-filter,.rec-head{justify-content:space-between}.rec-focus{background:var(--soft);padding:10px 14px;border-radius:10px;color:var(--brand)}.rec-focus span{overflow-wrap:anywhere}
.rec-metrics{display:grid;grid-template-columns:repeat(4,1fr);gap:14px}.rec-metrics section{padding:15px 20px}.rec-metrics span,.rec-hint{font-size:13px;color:var(--sub)}.rec-metrics b{display:block;font-size:26px;margin-top:2px}
.rec-filter{padding:16px 20px;border-bottom:1px solid var(--rule)}.rec-tabs{gap:4px}.rec-tabs button,.rec-nav button{color:var(--sub);border-radius:7px;padding:6px 9px;font-size:13px}
.rec-nav{gap:3px}.rec-nav svg{width:15px;height:15px}.rec-nav button{color:var(--brand)}.rec-tabs button[aria-pressed=true],.rec-tabs button:hover,.rec-nav button:hover{background:var(--soft);color:var(--brand)}.rec-tabs button small{color:inherit;opacity:.92}
.rec-grid{display:grid;grid-template-columns:minmax(270px,29%) minmax(0,1fr)}.rec-index{border-right:1px solid var(--rule)}.rec-item{width:100%;padding:12px 18px;text-align:left;display:grid;grid-template-columns:minmax(0,1fr);gap:2px;border-bottom:1px solid var(--rule)}.rec-item b{white-space:nowrap;text-overflow:ellipsis;overflow:hidden}.rec-item:hover{background:var(--hover)}.rec-item[aria-pressed=true]{background:var(--soft);box-shadow:inset 3px 0 var(--brand)}.rec-item span{color:var(--sub);font-size:13px}.rcBad{color:#c24e30}.dark .rcBad{color:#ffad90}
.rec-pages{justify-content:center;padding:8px;font-size:13px;color:var(--sub)}.rec-pages button:disabled{opacity:.4;cursor:default}
.rec-detail{padding:22px 25px;min-width:0}.rec-head>div:first-child{flex:1;min-width:min(240px,100%)}.rec-head h2{overflow-wrap:anywhere;margin-bottom:5px}
.rec-path{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));margin:20px 0 9px;gap:12px}
.rec-path button{display:grid;text-align:left;justify-content:normal;background:var(--hover);border-radius:12px;padding:14px;gap:4px;border:1px solid transparent}
.rec-path button:disabled{cursor:default}.rec-path button:not(:disabled):hover,.rec-path .rcHere{background:var(--soft);border-color:var(--accent)}
.rec-hint{line-height:1.65}.rec-detail>.rec-hint{margin-bottom:18px}.rec-counts{margin:10px 0;color:var(--sub);font-size:13px}.rec-counts span{padding:4px 9px;background:var(--hover);border-radius:6px}
summary{cursor:pointer;color:var(--brand);font-size:13px}.rec-events>div{font-size:13px;color:var(--sub);display:grid;grid-template-columns:1.5fr 1fr auto;gap:8px;padding:7px 0;border-bottom:1px solid var(--rule)}
.rec-guide{padding:17px 19px;border-radius:12px;background:var(--hover);margin:17px 0}.rec-guide h3{font-size:15px}.rec-guide ul{padding-left:1.2em;margin:7px 0 0;color:var(--sub)}.rec-guide li+li{margin-top:5px}.rec-copy{background:var(--brand);color:var(--card);font-weight:600;border-radius:8px;padding:9px 14px}.rec-preview{margin-top:10px}.rec-preview textarea{margin-top:10px;font:inherit;color:inherit;border:1px solid var(--rule);border-radius:9px;background:var(--hover);padding:12px;width:100%;min-height:170px;resize:vertical}
@media(max-width:900px){.rec-grid{grid-template-columns:1fr}.rec-index{border-right:0;border-bottom:1px solid var(--rule);display:grid;grid-template-columns:repeat(2,minmax(0,1fr))}.rec-pages{grid-column:1/-1}.rec-filter,.rec-detail{padding:14px}}
@media(max-width:650px){.rec-metrics{grid-template-columns:repeat(2,1fr);gap:9px}.rec-metrics section{padding:10px 13px}.rec-metrics b{font-size:22px}.rec-tabs button{padding:6px}.rec-controls{width:100%;gap:6px}.rec-controls .search{flex:1;width:100%}.rec-controls .select{flex:none;max-width:48%}.rec-index{display:block}.rec-item{padding:8px 12px;grid-template-columns:minmax(0,1fr) auto;gap:4px}.rec-item small{grid-column:1/-1}.rec-item span{font-size:11px}.rec-path{gap:5px}.rec-path button{padding:9px 5px;font-size:12px}.rec-path small{font-size:11px}.rec-counts{gap:4px}.rec-guide{padding:12px;font-size:13px}.rec-nav button{padding:4px 7px}.rec-events>div{font-size:11px}.rec-filter{padding:10px}}
</style>
