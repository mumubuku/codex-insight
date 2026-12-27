<script setup>
import {computed,onBeforeUnmount,ref,watch} from 'vue'
import {Database,ChevronDown,RefreshCw,Trash2,ShieldAlert,X} from 'lucide-vue-next'
import {postApi,envUrl} from './profiles'
import {fmt,stamp} from './useMonitor'
import {sizeLabel,indexSummary} from './localFeatures'

const props=defineProps({profile:String,profiles:Array,active:Boolean})
const emit=defineEmits(['cleared'])
const opened=ref(false),current=ref(''),status=ref(null),error=ref('')
const action=ref(''),consent=ref(false),busy=ref(false)
const title=computed(()=>props.profiles.find(e=>e.id===current.value)?.name||'当前环境')
const info=computed(()=>indexSummary(status.value))
const disabled=computed(()=>!status.value||busy.value)
let timer,epoch=0,controller
function cancel(){
  action.value=''
  consent.value=false
}
function reset(){
  clearTimeout(timer)
  controller?.abort()
  epoch++
  cancel()
  status.value=null
  error.value=''
  busy.value=false
}
function toggle(){
  opened.value=!opened.value
  cancel()
  if(!opened.value)current.value=props.profile
  else if(!busy.value)load()
}
function schedule(){
  clearTimeout(timer)
  if(props.active&&current.value)timer=setTimeout(()=>load(),opened.value&&status.value?.state==='building'?1100:12000)
}
async function load(){
  if(!props.active||!current.value||busy.value)return
  const id=current.value,token=++epoch
  controller?.abort()
  const signal=(controller=new AbortController()).signal
  const deadline=setTimeout(()=>{if(epoch===token)controller.abort()},12000)
  try{
    const r=await fetch(envUrl('/api/search/index',id),{cache:'no-store',signal})
    if(!r.ok)throw Error()
    const next=await r.json()
    if(token===epoch&&next.profile===id){status.value=next;error.value=''}
  }catch{if(token===epoch){status.value=null;error.value='暂时无法读取索引状态，请稍后重试。'}}
  finally{clearTimeout(deadline);if(token===epoch)schedule()}
}
function ask(a){
  action.value=a
  consent.value=false
  error.value=''
}
async function run(which){
  if(disabled.value||!which||(which!=='rebuild'&&(!consent.value||action.value!==which)))return
  const id=current.value,token=++epoch
  clearTimeout(timer)
  controller?.abort()
  busy.value=true
  error.value=''
  try{
    const result=await postApi('/api/search/index',{profile:id,action:which})
    if(token!==epoch||result.profile!==id)return
    status.value=result
    cancel()
    if(which==='disable')emit('cleared')
  }catch(e){if(token===epoch)error.value=e.message||'操作失败，请检查可写空间和目录权限。'}
  finally{if(token===epoch){busy.value=false;schedule()}}
}
watch([()=>props.profile,()=>props.active,()=>props.profiles.map(e=>e.id).join('|')],()=>{
  reset()
  opened.value=false
  current.value=props.profile
  load()
},{immediate:true})
function select(e){
  reset()
  current.value=e.target.value
  load()
}
onBeforeUnmount(reset)
</script>
<template>
<div class="idx">
 <button class="hs-index-toggle" type="button" :aria-expanded="opened" aria-controls="idx-panel" :disabled="busy" @click="toggle">
  <Database :size="15"/>全文索引<span :class="{live:status?.enabled}">{{error?'未连接':info.label}}</span><ChevronDown :size="14"/>
 </button>
 <section v-if="opened" id="idx-panel" class="card idx-panel" :data-state="status?.state||'loading'" aria-label="本机全文索引">
  <header><h2>本机全文索引</h2>
   <select v-if="profiles.length>1" aria-label="索引环境" :disabled="busy" :value="current" @change="select">
    <option v-for="p in profiles" :key="p.id" :value="p.id">{{p.name}}</option>
   </select>
   <button class="icon" type="button" aria-label="收起全文索引" :disabled="busy" @click="toggle"><X :size="16"/></button>
  </header>
  <p v-if="error" class="idx-warning" role="alert">{{error}} <button type="button" :disabled="busy" @click="load">刷新</button></p>
  <template v-if="status">
   <p class="idx-status" role="status"><b>{{title}} · {{info.label}}</b>
    <template v-if="status.enabled||status.bytes">
     <span>{{fmt(status.indexed)}} / {{fmt(status.total)}} 个会话</span><span>{{fmt(status.records)}} 条记录</span>
     <span>{{sizeLabel(status.bytes)}}</span><span v-if="status.updated">更新于 {{stamp(status.updated)}}</span>
    </template>
   </p>
   <progress v-if="status.state==='building'" max="100" :value="info.progress" aria-label="全文索引进度"/>
   <p v-if="status.state==='error'" class="idx-warning">{{status.enabled?'部分内容无法建立索引，请检查日志和剩余空间。搜索会尝试读取原始日志。':'索引文件未完全删除，请检查目录权限后重试。'}}</p>
   <p v-if="status.enabled">只为所选环境建立索引，新增会话会自动更新。未完成或有变化的会话仍可查原日志。关闭后会删除本机全文索引。</p>
   <p v-else>默认直接读取本机日志。会话较多时，开启索引可加快重复搜索，首次建立需要一些时间和磁盘空间。</p>
   <div v-if="action" class="idx-caution">
    <div><ShieldAlert :size="17"/><b>{{action==='enable'?'确认在本机存储可搜索的内容':'确认删除此环境的全文索引'}}</b></div>
    <p v-if="action==='enable'">消息、文件路径、命令、错误和代码等内容可能包含敏感信息，将以明文保存到所选环境的本地索引。隐藏标题或关闭预览不会删除索引。请勿在共享目录或同步盘启用。</p>
    <p v-else>删除后仍能直接搜索原始日志。会话文件、用量统计和账号登录均保留。</p>
    <label><input class="idx-consent" type="checkbox" v-model="consent" :disabled="busy"/>{{action==='enable'?'我了解存储范围，同意为此环境建立索引':'我确认删除此环境的全文索引'}}</label>
    <footer><button type="button" :disabled="busy" @click="cancel">取消</button>
     <button class="idx-confirm idx-main" type="button" :disabled="!consent||busy" @click="run(action)">{{busy?'正在处理…':action==='enable'?'确认开启':'确认删除'}}</button>
    </footer>
   </div>
   <footer v-else>
    <button v-if="status.enabled" class="idx-rebuild" type="button" :disabled="busy||status.state==='building'" @click="run('rebuild')"><RefreshCw :size="14"/>重新建立</button>
    <button v-if="status.enabled||status.state==='error'||status.bytes" class="idx-disable" type="button" :disabled="busy" @click="ask('disable')"><Trash2 :size="14"/>关闭并删除</button>
    <button v-else class="idx-enable idx-main" type="button" :disabled="busy" @click="ask('enable')">开启全文索引</button>
   </footer>
  </template>
  <p v-else-if="!error">正在读取索引状态…</p>
 </section>
</div>
</template>

<style scoped>
.idx{display:grid;grid-template-columns:minmax(0,1fr);gap:14px;min-width:0}
@media(min-width:641px){.idx{margin-top:-52px}.hs-index-toggle{position:relative}}
.hs-index-toggle,.idx-panel button,.idx-status,.idx-panel header,.idx-panel footer,.idx-caution div,.idx-caution label{display:flex;gap:8px;align-items:center}
.hs-index-toggle{justify-self:end;color:var(--sub);height:34px;padding:0 10px;font-size:13px;border:1px solid var(--rule);background:var(--card);border-radius:9px}
.hs-index-toggle[aria-expanded=true],.hs-index-toggle:hover{border-color:var(--accent);color:var(--brand)}
.hs-index-toggle span{color:var(--hint);font-size:12px}.hs-index-toggle .live{color:var(--brand)}
.hs-index-toggle[aria-expanded=true] svg:last-child{transform:rotate(180deg)}
.idx-panel{padding:20px 24px;font-size:13px;color:var(--sub)}
.idx-panel header,.idx-status,.idx-panel footer{flex-wrap:wrap}
.idx-panel h2,.idx-panel b{color:var(--fg)}.idx-panel h2{font-size:16px;margin-right:auto}
.idx-panel select{max-width:48%;padding:5px;border:1px solid var(--rule);border-radius:8px;text-overflow:ellipsis}
.idx-panel button:not(.icon){gap:5px;color:var(--brand);font-weight:550;padding:7px 10px;border-radius:8px}
.idx-panel button:hover{background:var(--hover)}
.idx-panel button.idx-main{color:white;background:var(--accent);padding:9px 15px}
.idx-panel button:disabled,.hs-index-toggle:disabled{opacity:.55;cursor:default}
.idx-panel p{margin:10px 0;line-height:1.7;overflow-wrap:anywhere}
.idx-panel .idx-warning,.idx-panel button.idx-disable{color:#b75629}
:global(.dark) .idx-panel .idx-warning,:global(.dark) .idx-panel button.idx-disable{color:#ffc38c}
.idx-status{gap:4px 16px}.idx-status span{font-variant-numeric:tabular-nums}
.idx-panel progress{height:7px;width:100%;accent-color:var(--accent)}
.idx-caution{background:var(--hover);border-radius:10px;padding:14px}
.idx-caution input{appearance:auto;accent-color:var(--accent);width:15px;height:15px;flex:none}
.idx-panel footer{border:0;margin:12px 0 0;padding:0;justify-content:flex-end}
@media(max-width:640px){.idx-panel{padding:14px}.hs-index-toggle{justify-self:start}.idx-panel select{order:3;max-width:100%;width:100%}}
</style>
