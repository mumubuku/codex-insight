<script setup>
import {computed,ref,shallowRef,watch,onBeforeUnmount,onMounted,nextTick} from 'vue'
import {Search,ArrowUpRight,Archive,Files,History,ChevronDown,X,ShieldCheck,Square,LockKeyhole,Terminal,Code2,MessageSquare,FolderSearch,RotateCcw,FileSearch,ChevronLeft,ChevronRight,AlertTriangle,UserRound,Bot,TextSearch} from 'lucide-vue-next'
import {postApi} from './profiles.js'
import SearchIndex from './SearchIndex.vue'
import {stamp,fmt} from './useMonitor'
import {kindName,searchKinds,buildSearch,highlight} from './searchTools'

const props=defineProps({
  profiles:{type:Array,default:()=>[]}, profile:String, hidden:Boolean,
  active:{type:Boolean,default:true}
})
const emit=defineEmits(['visit'])
const initial=()=>({query:'',scope:'',kind:'all',archive:'any',from:'',to:'',allProfiles:false,includeAgents:false,preview:false})
const form=ref(initial()), termBox=ref(), feedback=ref(''), running=ref(false), request=shallowRef(null)
const metrics=shallowRef({}), hits=shallowRef([]), page=ref(0), stopped=ref(false), top=ref()
const symbols={title:MessageSquare,user:UserRound,assistant:Bot,code:Code2,file:Files,command:Terminal,error:AlertTriangle}
const examples=[
  ['file','谁改过这个文件？','按文件名或部分路径查补丁'],
  ['error','见过同样的错误吗？','按错误码或报错关键词查找'],
  ['code','上次的实现在哪儿？','在补丁和回复的代码块中查找']
]
const name=id=>props.profiles.find(p=>p.id===id)?.name||'本机环境'
const pageSize=12
const view=computed(()=>hits.value.slice(page.value*pageSize,(page.value+1)*pageSize))
const pageCount=computed(()=>Math.ceil(hits.value.length/pageSize))
const totalChats=computed(()=>new Set(hits.value.map(h=>h.profile+'/'+h.sid)).size)
const progress=computed(()=>metrics.value.total?Math.round(metrics.value.checked/metrics.value.total*100):0)
const issue=computed(()=>{
  const m=metrics.value
  return [
    m.unavailable&&m.unavailable+' 个环境暂未就绪',
    m.failures&&m.failures+' 个会话读取失败',
    m.skipped&&'跳过 '+m.skipped+' 条过大或异常记录',
    m.limited&&'达到 480 条或 5 分钟上限，请缩小范围后重试'
  ].filter(Boolean).join(' · ')
})
let generation=0, timer, job=''
function release(id){
  if(id)postApi('/api/search/cancel',{job:id}).catch(()=>{})
}
function stop(){
  generation++
  clearTimeout(timer)
  release(job);job=''
  if(running.value)stopped.value=true
  running.value=false
}
function reset(){
  stop()
  hits.value=[];page.value=0;feedback.value='';request.value=null;metrics.value={};stopped.value=false
}
function clear(){
  reset();form.value=initial()
}
function example(kind){
  form.value.kind=kind;termBox.value?.focus()
}
async function search(){
  if(props.hidden||!props.active)return
  const {error,data}=buildSearch(form.value,props.profile)
  reset()
  if(error){feedback.value=error;return}
  running.value=true;request.value=data
  const token=generation
  async function read(first){
    try{
      const response=first?await postApi('/api/search',data):
        await postApi('/api/search/page',{job,offset:hits.value.length})
      if(token!==generation){if(first)release(response.job);return}
      if(!response?.job||!Array.isArray(response.hits)||response.next!==hits.value.length+response.hits.length)
        throw Error('bad result')
      job=response.job;metrics.value=response
      if(response.hits.length)hits.value=hits.value.concat(response.hits)
      if(response.next<response.count)timer=setTimeout(()=>read(false),20)
      else if(!response.done)timer=setTimeout(()=>read(false),first?45:response.checked<50?110:260)
      else{running.value=false;release(job);job=''}
    }catch(e){
      if(token!==generation)return
      feedback.value='搜索未完成，服务可能已重启或有其他查询正在排队。请稍后重试。'
      stop()
    }
  }
  await read(true)
}
function flip(n){
  page.value=n
  top.value?.scrollIntoView({block:'start'})
}
function visit(hit,route){
  emit('visit',hit.profile,hit.sid,hit.turn||'',route)
}
watch(form,()=>reset(),{deep:true,flush:'sync'})
watch(()=>[props.hidden,props.profiles.map(p=>p.id).sort().join('/')].join('|'),clear,{flush:'sync'})
watch(()=>props.profile,()=>{if(!form.value.allProfiles)clear()},{flush:'sync'})
function focusQuery(){
  nextTick(()=>{if(props.active&&!props.hidden)termBox.value?.focus()})
}
function shortcut(e){
  if((e.ctrlKey||e.metaKey)&&e.key.toLowerCase()==='k')focusQuery()
}
watch(()=>props.active,active=>{if(active)focusQuery();else stop()})
onMounted(()=>{window.addEventListener('keydown',shortcut);focusQuery()})
onBeforeUnmount(()=>{window.removeEventListener('keydown',shortcut);stop()})
</script>

<template>
<section class="hs">
  <div class="heading hs-heading">
    <h1>历史搜索</h1>
    <span v-if="!hidden">{{form.allProfiles?'全部 '+profiles.length+' 个环境':name(profile)}}</span>
  </div>
  <div v-if="hidden" class="card hs-locked">
    <LockKeyhole :size="29"/><h2>隐私模式已暂停搜索</h2>
    <p>已清除关键词和搜索结果。关闭右上角的隐私模式后可以重新搜索。</p>
  </div>
  <template v-else>
    <SearchIndex :profiles="profiles" :profile="profile" :active="active" @cleared="reset"/>
    <form class="card hs-form" autocomplete="off" @submit.prevent="search">
      <div class="hs-line">
        <label class="hs-box">
          <Search :size="21"/>
          <input ref="termBox" v-model="form.query" aria-label="历史搜索关键词" maxlength="160" autocomplete="off"
                 placeholder="搜索对话、文件名、命令或报错…" spellcheck="false">
          <button v-if="form.query" type="button" class="icon" aria-label="清空关键词" @click="form.query='';termBox.focus()"><X/></button>
        </label>
        <button v-if="running" class="hs-go" type="button" @click="stop"><Square :size="14"/>停止</button>
        <button v-else class="hs-go" type="submit"><Search :size="17"/>搜索</button>
      </div>
      <div class="hs-categories" role="group" aria-label="搜索内容类型">
        <button type="button" v-for="[key,text] in searchKinds" :key="key" :aria-pressed="form.kind===key" @click="form.kind=key">{{text}}</button>
      </div>
      <div class="hs-filter">
        <label class="hs-select"><select aria-label="检索环境" v-model="form.allProfiles">
          <option :value="false">当前环境</option><option v-if="profiles.length>1" :value="true">全部环境</option>
        </select><ChevronDown :size="14"/></label>
        <label class="hs-select"><select aria-label="归档范围" v-model="form.archive">
          <option value="any">包含归档</option><option value="active">未归档</option><option value="archived">仅归档</option>
        </select><ChevronDown :size="14"/></label>
        <label class="hs-scope"><FolderSearch :size="16"/><input v-model="form.scope" aria-label="搜索目录或会话" placeholder="目录、标题或会话 ID" maxlength="128" autocomplete="off"></label>
        <div class="hs-dates">
          <input type="date" v-model="form.from" aria-label="历史搜索开始日期" min="1970-01-01"/>
          <span>至</span>
          <input type="date" v-model="form.to" aria-label="历史搜索结束日期" min="1970-01-01"/>
        </div>
        <button type="button" class="hs-link" @click="clear"><RotateCcw :size="14"/>重置</button>
      </div>
      <div class="hs-options">
        <label><input type="checkbox" v-model="form.includeAgents">含后台会话</label>
        <label><input type="checkbox" v-model="form.preview">显示脱敏片段</label>
        <span><ShieldCheck :size="15"/>在本机搜索，不保存查询词</span>
      </div>
      <div v-if="form.allProfiles||form.preview" class="hs-note">
        <span v-if="form.allProfiles">本次搜索包含所有已添加环境。</span>
        <span v-if="form.preview">脱敏规则可能遗漏隐私信息，请勿直接分享截图。命令、补丁和错误仅显示匹配提示。</span>
      </div>
      <p class="hs-error" v-if="feedback" role="alert">{{feedback}}</p>
    </form>
    <article v-if="!request" class="card hs-guide">
      <h2>从记得的线索找回会话</h2>
      <p>空格分隔多个词，同一条记录须全部包含，忽略大小写。选择内容类型后按回车开始搜索。</p>
      <div class="hs-examples">
        <button type="button" v-for="[kind,title,detail] in examples" :key="kind" @click="example(kind)">
          <span class="hs-glyph"><component :is="symbols[kind]" :size="20"/></span>
          <b>{{title}}</b><small>{{detail}}</small><ArrowUpRight class="hs-arr" :size="16"/>
        </button>
      </div>
      <p class="hs-help"><FileSearch :size="16"/>日期按事件时间筛选，标题按会话更新时间筛选。仅支持本机已有的会话记录。</p>
    </article>
    <article v-else ref="top" class="card hs-results" :aria-busy="running">
      <div class="hs-summary">
        <div aria-live="polite"><h2>{{running?'正在搜索':stopped?'搜索已停止':'搜索结果'}}</h2>
          <span>{{fmt(hits.length)}} 条匹配 · {{fmt(totalChats)}} 个会话</span>
        </div>
        <small>已检查 {{fmt(metrics.checked||0)}} / {{fmt(metrics.total||0)}} 个会话<template v-if="metrics.indexed"> · {{fmt(metrics.indexed)}} 个使用全文索引</template> · 按会话最近更新排序</small>
      </div>
      <div v-if="running" class="hs-progress"><i :style="{width:progress+'%'}"></i></div>
      <div v-if="issue" class="hs-note" role="status">{{issue}}</div>
      <div v-if="!hits.length" class="hs-none">
        <TextSearch :size="27"/>
        <p v-if="running">优先查找最近更新的会话，较大的归档可能需要一些时间。</p>
        <p v-else-if="stopped">本次查询未完成，可再次搜索。</p>
        <p v-else-if="!metrics.total">没有可检查的会话，请核对环境、采集状态和筛选范围。</p>
        <p v-else>暂未发现匹配。试试更短的关键词、文件名，或扩大时间和环境范围。</p>
      </div>
      <div class="hs-row" v-for="(hit,i) in view" :key="page*pageSize+i">
        <span class="hs-kind"><component :is="symbols[hit.kind]" :size="15"/>{{kindName[hit.kind]}}</span>
        <div class="hs-content">
          <button type="button" class="hs-title" @click="visit(hit,'detail')"><span>
            <template v-for="(part,j) in highlight(hit.title||'会话 '+hit.sid.slice(-8),request.query)" :key="j">
              <mark v-if="part.match">{{part.text}}</mark><template v-else>{{part.text}}</template>
            </template>
          </span></button>
          <p v-if="hit.excerpt" class="hs-excerpt">
            <template v-for="(part,j) in highlight(hit.excerpt,request.query)" :key="j">
              <mark v-if="part.match">{{part.text}}</mark><template v-else>{{part.text}}</template>
            </template>
          </p>
          <div class="hs-meta">
            <span>{{name(hit.profile)}}</span>
            <span v-if="hit.project">{{hit.project}}</span>
            <span v-if="hit.archived"><Archive :size="12"/>已归档</span>
            <span>{{stamp(hit.ts)}}</span>
            <span v-if="hit.turn">轮次 {{hit.turn.slice(-7)}}</span>
          </div>
        </div>
        <div class="hs-actions">
          <button type="button" class="hs-link" @click="visit(hit,'detail')">会话详情<ArrowUpRight :size="15"/></button>
          <button v-if="hit.turn" type="button" class="hs-link" @click="visit(hit,'recover')"><History :size="14"/>定位轮次</button>
        </div>
      </div>
      <div class="hs-pages" v-if="pageCount>1">
        <button type="button" :disabled="!page" aria-label="上一页搜索结果" @click="flip(page-1)"><ChevronLeft :size="17"/></button>
        {{page+1}} / {{pageCount}}
        <button type="button" :disabled="page+1>=pageCount" aria-label="下一页搜索结果" @click="flip(page+1)"><ChevronRight :size="17"/></button>
      </div>
    </article>
  </template>
</section>
</template>

<style scoped>
.hs{display:grid;gap:18px;min-width:0;grid-template-columns:minmax(0,1fr)}
.hs-heading{padding-bottom:0;min-width:0}
.hs-heading h1{flex-shrink:0}
@media(min-width:641px){.hs-heading{min-height:34px;padding-right:205px}}
.hs-heading span{min-width:0;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;color:var(--sub);font-size:13px}
.hs-form,.hs-guide{padding:22px 24px}
.hs-line,.hs-filter,.hs-categories,.hs-options,.hs-meta,.hs-summary,.hs-pages,.hs-actions,.hs-options label,.hs-options span,.hs-meta span,.hs-select,.hs-scope,.hs-dates,.hs-box,.hs-help{display:flex;align-items:center;gap:10px}
.hs-line{gap:12px}
.hs-box,.hs-scope,.hs-select,.hs-dates input{border:1px solid var(--rule);padding:0 11px;border-radius:9px;color:var(--sub);font-size:13px;min-width:0;height:36px;background:var(--card)}
.hs-box{flex:1;height:46px;font-size:15px;padding:0 13px;gap:10px}
.hs-box:focus-within,.hs-select:hover,.hs-scope:focus-within{border-color:var(--accent)}
.hs-box input,.hs-scope input{flex:1;width:100%;min-width:0;color:var(--fg);outline:none}
.hs-go{height:46px;background:var(--brand);color:var(--card);border-radius:10px;padding:0 25px;font-weight:600}
.hs-go:hover{filter:brightness(1.08)}
.hs-categories{margin:18px 0;gap:5px;flex-wrap:wrap}
.hs-categories button{padding:6px 12px;border-radius:7px;font-size:13px;color:var(--sub)}
.hs-categories button:hover,.hs-examples button:hover,.hs-pages button:hover{background:var(--hover);color:var(--brand)}
.hs-categories button[aria-pressed=true]{background:var(--soft);color:var(--brand);font-weight:600}
.hs-filter,.hs-options,.hs-meta,.hs-summary,.hs-actions{flex-wrap:wrap}
.hs-filter{border-top:1px solid var(--rule);padding-top:17px}
.hs-select{position:relative;padding:0}
.hs-select select{width:100%;height:100%;padding:0 30px 0 11px;min-width:0;border-radius:9px}
.hs-select svg{position:absolute;right:10px;pointer-events:none}
.hs-scope{flex:1 1 200px;min-width:170px;gap:7px}
.hs-dates{gap:7px;color:var(--hint);font-size:12px;min-width:0}
.hs-dates input{font-size:12px;max-width:146px}
.hs-link{font-size:13px;color:var(--brand);gap:4px;padding:7px 3px;white-space:nowrap}
.hs-link:hover,.hs-title:hover{text-decoration:underline}
.hs-options{margin-top:15px;gap:10px 19px}
.hs-options label,.hs-options span,.hs-help{font-size:12px;color:var(--sub);gap:6px}
.hs-options label{cursor:pointer}
.hs-options input{appearance:auto;accent-color:var(--brand);margin:0;width:15px;height:15px}
.hs-options span{margin-left:auto;color:var(--hint)}
.hs-note,.hs-error{padding:9px 13px;margin-top:13px;border-radius:8px;font-size:13px;color:var(--sub);background:var(--hover)}
.hs-error{color:#bf583b;background:color-mix(in srgb,#ef7940 9%,var(--card))}
.hs-results .hs-note{border-radius:0;margin:0;padding:10px 23px}
.hs-guide h2{margin-bottom:6px}
.hs-guide p,.hs-none,.hs-locked{font-size:13px;color:var(--sub)}
.hs-examples{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:15px;margin:22px 0}
.hs-examples button{display:grid;position:relative;justify-content:start;text-align:left;border:1px solid var(--rule);border-radius:12px;padding:18px;min-width:0}
.hs-glyph,.hs-kind{display:inline-flex;align-items:center;justify-content:center;gap:5px;border-radius:8px;font-size:12px;background:var(--soft);color:var(--brand)}
.hs-glyph{width:36px;height:36px;margin-bottom:7px}
.hs-arr{position:absolute;right:16px;top:19px;color:var(--hint)}
.hs-locked,.hs-none{display:grid;justify-items:center;align-content:center;gap:12px;padding:65px 22px;text-align:center}
.hs-locked h2{color:var(--fg)}
.hs-summary,.hs-pages{padding:18px 23px;justify-content:space-between}
.hs-summary div{display:flex;align-items:center;gap:10px;flex-wrap:wrap}
.hs-summary span,.hs-pages{color:var(--sub);font-size:13px}
.hs-progress{height:3px;background:var(--track)}
.hs-progress i{display:block;height:100%;background:var(--brand);transition:width .2s}
.hs-row{display:grid;grid-template-columns:95px minmax(0,1fr) auto;gap:16px;align-items:center;padding:16px 23px;border-top:1px solid var(--rule)}
.hs-row:hover{background:var(--hover)}
.hs-kind{padding:6px 8px;align-self:start}
.hs-title{display:block;max-width:100%;font-size:15px;text-align:left;font-weight:600;overflow-wrap:anywhere}
.hs-excerpt{font-size:13px;line-height:1.7;color:var(--sub);margin:5px 0 3px;white-space:pre-line;overflow-wrap:anywhere}
.hs mark{background:var(--soft);color:var(--brand);border-radius:3px}
.hs-meta{gap:4px 15px;margin-top:5px;font-size:12px;color:var(--hint)}
.hs-meta span{gap:4px;max-width:100%;overflow-wrap:anywhere}
.hs-pages{border-top:1px solid var(--rule);justify-content:flex-end}
.hs-pages button{border:1px solid var(--rule);border-radius:7px;width:31px;height:31px}
.hs-pages button:disabled{opacity:.45;cursor:default}
@media(max-width:850px){
 .hs-row{grid-template-columns:85px minmax(0,1fr);gap:4px 12px}
 .hs-actions{grid-column:2}
 .hs-examples{gap:10px}.hs-examples button{padding:14px}.hs-options span{margin-left:0}
}
@media(max-width:640px){
 .hs-form,.hs-guide,.hs-row,.hs-summary,.hs-pages{padding:14px}
 .hs-examples{grid-template-columns:1fr}
 .hs-examples button{grid-template-columns:36px 1fr;gap:2px 12px}
 .hs-glyph{grid-row:1/3;margin:0}.hs-arr{display:none}
 .hs-actions{grid-column:auto}.hs-row{grid-template-columns:minmax(0,1fr);gap:7px}
 .hs-kind{justify-self:start;font-size:11px;padding:4px 7px}
 .hs-go{padding:0 14px;font-size:13px}.hs-go svg{display:none}
 .hs-box{padding:0 9px;gap:6px;font-size:13px}.hs-line{gap:7px}.hs-box>svg{width:17px}
 .hs-filter{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:9px}
 .hs-scope,.hs-dates{grid-column:1/-1}.hs-dates input{width:0;flex:1;max-width:none;padding:0 6px}
 .hs-filter .hs-link{justify-self:start;padding:1px 0}
 .hs-categories button{font-size:12px;padding:5px 8px}
 .hs-options{gap:10px}.hs-summary h2{font-size:15px}.hs-pages{justify-content:center}
}
</style>
