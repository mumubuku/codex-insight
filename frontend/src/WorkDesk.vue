<script setup>
import {computed,nextTick,onBeforeUnmount,ref,watch} from 'vue'
import {Activity,ArrowUpRight,Bell,BellRing,Check,CheckCheck,ChevronDown,ChevronLeft,ChevronRight,CircleAlert,CircleCheck,CircleDashed,Clock3,Copy,Inbox,ListChecks,MessageSquare,RefreshCw,Repeat2,RotateCcw,Search,SlidersHorizontal,X,Zap} from 'lucide-vue-next'
import {ago as age,clock,stamp,fmt,short} from './useMonitor'
import {defaults,limits} from './desk.js'
import {handoff,kinds} from './recovery.js'
import {label,isMachine} from './turnInsights.js'

const props=defineProps({desk:Object,profiles:Array,profile:String,hidden:Boolean})
const emit=defineEmits(['visit'])
const tab=ref('all'),env=ref(''),keyword=ref(''),sort=ref('priority'),focus=ref(''),page=ref(0)
const panel=ref(null),editor=ref(null),draft=ref({}),copied=ref(false),preview=ref(null)
const snooze=ref(30),noticeInfo=ref(''),feedback=ref('')
const trayOn=ref(false),resume=ref(false),testFeedback=ref(''),testing=ref(false)
const trayActive=computed(()=>props.desk.tray?.available&&props.desk.tray.enabled)
const size=7
const environments=computed(()=>props.desk.data?.profiles||props.profiles||[])
const envLabel=(id)=>{
  const index=environments.value.findIndex(p=>p.id===id)
  return props.hidden||!environments.value[index]?.name?'环境 '+(index+1):environments.value[index].name
}
const display=t=>label(t.session,props.hidden)
const source=t=>[envLabel(t.env),!props.hidden&&t.session.project,isMachine(t.session)&&'后台',t.session.archived&&'归档'].filter(Boolean).join(' · ')
const scoped=computed(()=>props.desk.tasks.filter(t=>!env.value||t.env===env.value))
const awaitReview=t=>t.pending
const inProgress=t=>t.open
const checkUsage=t=>t.usage.length>0
const checkLoops=t=>t.loops.length>0
const criteria={all:()=>true,pending:awaitReview,open:inProgress,usage:checkUsage,loop:checkLoops,later:t=>t.later,done:t=>t.handled}
const titles={all:'全部',pending:'待核对',open:'近期活动',usage:'用量预警',loop:'重复与停滞',later:'稍后',done:'已处理'}
const counts=computed(()=>Object.fromEntries(Object.entries(criteria).map(([k,test])=>[k,scoped.value.filter(test).length])))
const range=computed(()=>props.desk.cfg.days?'近 '+props.desk.cfg.days+' 天':'全部时间')
const summary=computed(()=>{
  const rows=scoped.value
  const moving=rows.filter(t=>t.p?.calls)
  const usage=moving.reduce((n,t)=>n+t.p.total,0)
  return [
    ['pending',Inbox,range.value+' · '+rows.filter(t=>t.pending&&t.review.length).length+' 个末轮需核对'],
    ['open',Activity,'近 '+props.desk.cfg.minutes+' 分钟 · '+(moving.length?short(usage)+' Token':'无用量记录')],
    ['usage',Zap,'近期总量、输出与未缓存输入'],
    ['loop',Repeat2,'重复失败、压缩与长时间静默']
  ]
})
const tabs=computed(()=>['all','pending',...(['open','usage','loop'].includes(tab.value)?[tab.value]:[]),'later','done'])
const filtered=computed(()=>{
  const term=keyword.value.trim().toLowerCase()
  const list=scoped.value.filter(t=>criteria[tab.value](t)&&
    (!term||[display(t),source(t),t.session.id,t.label].join(' ').toLowerCase().includes(term)))
  if(sort.value==='time')list.sort((a,b)=>b.updated-a.updated)
  else if(sort.value==='fresh')list.sort((a,b)=>(b.p?.fresh??-1)-(a.p?.fresh??-1))
  return list
})
const pages=computed(()=>Math.ceil(filtered.value.length/size))
const visible=computed(()=>filtered.value.slice(page.value*size,(page.value+1)*size))
const chosen=computed(()=>visible.value.find(t=>t.key===focus.value)||visible.value[0])
const pulse=computed(()=>chosen.value?.p)
const prompt=computed(()=>{
  const t=chosen.value
  if(!t?.row)return ''
  const notes=t.signals.filter(x=>x.group!=='review'||['approval','input'].includes(x.code)).map(x=>x.text)
  return [handoff(t,props.desk.now),...notes].join('\n')
})
const rules=[
  ['fresh','未缓存输入','Token'],['total','输入与输出合计','Token'],['output','输出','Token'],
  ['multiple','未缓存输入超出历史水平','倍'],['minimum','对比历史时的最低未缓存输入','Token'],
  ['failures','相同命令失败或同类报错','次'],['repeats','相同命令重复执行','次'],['quiet','未结束轮次无新记录','分钟']
]
const usageRows=computed(()=>{
  const p=pulse.value
  if(!p?.calls)return []
  return [
    ['缓存输入',p.cacheUnknown?null:p.cached,'var(--accent)'],
    ['未缓存输入',p.cacheUnknown?null:p.fresh,'#4797f4'],
    ['输出',p.output,'#1db995']
  ]
})
function tone(t){
  return t.handled?'done':t.later?'later':t.review.length?'review':t.loops.length?'loop':
    t.usage.length?'usage':t.open?'open':t.row?.status==='completed'?'completed':'neutral'
}
function icon(t){
  return {done:CheckCheck,later:Clock3,review:CircleAlert,open:Activity,usage:Zap,loop:Repeat2,
    completed:CircleCheck,neutral:CircleDashed}[tone(t)]
}
function visit(view){
  const t=chosen.value
  if(t)emit('visit',t.env,t.session.id,t.row?.key||'',view)
}
function reset(){
  tab.value='all';keyword.value='';sort.value='priority';env.value=''
}
function choose(t){
  focus.value=t.key
  if(matchMedia('(max-width: 900px)').matches)nextTick(()=>panel.value?.scrollIntoView({block:'start'}))
}
function flip(n){focus.value='';page.value+=n}
watch([tab,env,sort,keyword],()=>{focus.value='';page.value=0;feedback.value=''},{flush:'sync'})
watch(filtered,list=>{
  const idx=list.findIndex(t=>t.key===focus.value)
  if(idx>=0)page.value=Math.floor(idx/size)
  else if(page.value*size>=list.length)page.value=0
})
watch(()=>props.hidden,()=>{keyword.value='';feedback.value='';copied.value=false},{flush:'sync'})
watch(environments,list=>{if(env.value&&!list.some(e=>e.id===env.value))env.value=''})
watch(()=>chosen.value?.key,()=>{copied.value=false;if(preview.value)preview.value.open=false})
let feedbackTimer,copyTimer
onBeforeUnmount(()=>{clearTimeout(feedbackTimer);clearTimeout(copyTimer)})
function mark(action){
  const t=chosen.value
  if(!t)return
  focus.value=t.key
  props.desk.mark(t,action)
  feedback.value=action==='done'?'已标记为处理完毕':action?'已移至「稍后」':'已恢复自动判断'
  clearTimeout(feedbackTimer);feedbackTimer=setTimeout(()=>feedback.value='',3500)
}
async function copy(){
  const value=prompt.value
  try{
    await navigator.clipboard.writeText(value)
    if(value===prompt.value){copied.value=true;clearTimeout(copyTimer);copyTimer=setTimeout(()=>copied.value=false,2200)}
  }catch{
    if(preview.value&&value===prompt.value){preview.value.open=true;preview.value.querySelector('textarea')?.select()}
  }
}
function openSettings(){
  draft.value={...props.desk.cfg}
  trayOn.value=trayActive.value
  resume.value=false
  testFeedback.value=''
  noticeInfo.value=''
  editor.value.showModal()
}
async function testNotice(){
  testing.value=true
  testFeedback.value=await props.desk.testTray()?'测试通知已交给系统。未看到时请检查系统通知设置。':'未能发送，请检查托盘状态。'
  testing.value=false
}
async function notification(e){
  draft.value.notify=e.target.checked
  if(!draft.value.notify)return
  const ok=await props.desk.allow()
  if(!ok){
    draft.value.notify=false
    noticeInfo.value=props.desk.permissionState==='unsupported'?'当前浏览器不支持桌面通知。':'未获授权，请在浏览器站点设置中允许通知。'
  }else noticeInfo.value='保存后只提醒新出现的信号。'
}
async function save(){
  if(await props.desk.configure(draft.value,trayOn.value,resume.value))editor.value.close()
}
</script>
<template>
<section class="wd">
  <div class="heading wd-head">
    <div class="wd-title"><h1>任务工作台</h1>
      <span>{{desk.data?'更新于 '+clock(desk.now):'等待同步'}}</span>
    </div>
    <div class="tools">
      <label class="select wd-env"><select v-model="env" aria-label="工作台环境">
        <option value="">全部环境</option>
        <option v-for="p in environments" :key="p.id" :value="p.id">{{envLabel(p.id)}}{{p.id===profile?' · 当前':''}}</option>
      </select><ChevronDown/></label>
      <button class="border wd-btn wd-preferences" @click="openSettings"><SlidersHorizontal/>提醒规则<component :is="desk.cfg.notify||trayActive?BellRing:Bell" :size="14"/></button>
      <button class="icon border" title="刷新工作台" @click="desk.refresh()" :disabled="desk.loading"><RefreshCw :class="{spin:desk.loading}"/></button>
    </div>
  </div>
  <div class="banner" v-if="desk.offline"><CircleAlert :size="16"/>工作台连接中断，现有内容只代表上次同步。<button @click="desk.refresh()">重试</button></div>
  <div v-else-if="desk.failures.length" class="banner"><Activity :size="16"/>有 {{desk.failures.length}} 个环境正在建立索引或暂时不可用，当前仅展示可用环境。</div>
  <div v-if="desk.storageFailed" class="banner">浏览器存储不可用，设置和标记仅在当前页面有效。</div>
  <div v-if="desk.trayError" class="banner">{{desk.trayError}}</div>
  <div v-if="!trayActive&&desk.cfg.notify&&(desk.permissionState!=='granted'||desk.noticeFailed)" class="banner">桌面通知暂不可用，请检查浏览器的站点权限。工作台提醒仍可查看。</div>

  <div class="wd-tiles">
    <button v-for="[key,Icon,note] in summary" :key="key" class="card wd-tile" :class="'wd-'+key" :aria-pressed="tab===key" @click="tab=tab===key?'all':key">
      <span class="wd-tile-top">{{titles[key]}}<span class="wd-sign"><component :is="Icon" :size="18"/></span></span>
      <strong>{{desk.data?counts[key]:'—'}}</strong>
      <small>{{note}}</small>
    </button>
  </div>
  <div class="wd-grid">
    <section class="card wd-list">
      <div class="wd-topline">
        <h2>任务清单 <span class="count">{{scoped.length}}</span></h2>
        <label class="search"><Search :size="15"/>
         <input v-model="keyword" :key="String(hidden)" aria-label="搜索工作台任务" :placeholder="hidden?'会话 ID 或信号':'标题、环境或信号'" autocomplete="off"/>
         <button v-if="keyword" @click="keyword=''" aria-label="清空任务搜索"><X :size="14"/></button>
        </label>
      </div>
      <div class="wd-filters">
        <div class="wd-tabs">
          <button v-for="key in tabs" :key="key" :aria-pressed="tab===key" @click="tab=key">{{titles[key]}} <span>{{counts[key]}}</span></button>
        </div>
        <label class="sort">
          <select v-model="sort" aria-label="工作台排序"><option value="priority">待办优先</option><option value="time">最近更新</option><option value="fresh">未缓存输入</option></select><ChevronDown/>
        </label>
      </div>
      <div v-if="!chosen" class="empty wd-empty">
        <component :is="!desk.data?RefreshCw:tab==='pending'?CheckCheck:ListChecks" :size="30" :class="{spin:!desk.data&&desk.loading}"/>
        <b>{{!desk.data?'等待加载工作台':tab==='pending'&&!keyword?'当前范围内没有待核对的任务':'当前范围内没有匹配的任务'}}</b>
        <button v-if="env||keyword||tab!=='all'" @click="reset">查看全部任务</button>
        <button v-else-if="desk.data" @click="openSettings">调整任务范围</button>
      </div>
      <template v-else>
        <div class="wd-row wd-caption"><span>会话 / 环境</span><span>当前信号</span><span>未缓存输入<small> · {{desk.cfg.minutes}} 分钟</small></span><span>最近记录</span></div>
        <button v-for="t in visible" class="wd-row wd-entry" :class="'wd-'+tone(t)" :key="t.key"
          @click="choose(t)" :aria-pressed="t.key===chosen.key">
          <span class="wd-primary">
            <span class="wd-sign"><component :is="icon(t)" :size="17"/></span>
            <span class="wd-main"><b>{{display(t)}}</b><small>{{source(t)}}</small></span>
          </span>
          <span class="wd-reason">
            <b>{{t.handled?'已处理':t.later?'稍后':t.label}}</b><small v-if="t.signals.length>1&&!t.handled&&!t.later">+{{t.signals.length-1}}</small>
          </span>
          <span class="wd-fresh" :title="t.p?.fresh==null?'未采样或缓存不明':fmt(t.p.fresh)">{{short(t.p?.fresh)}}</span>
          <span class="wd-time" :title="stamp(t.updated)">{{age(t.updated,desk.now)}}<ChevronRight :size="14"/></span>
        </button>
        <div class="wd-pages"><span>共 {{filtered.length}} 个会话</span><div>
          <button class="icon" @click="flip(-1)" :disabled="!page" title="工作台上一页"><ChevronLeft/></button>
          {{page+1}} / {{pages}}
          <button class="icon" @click="flip(1)" :disabled="page+1>=pages" title="工作台下一页"><ChevronRight/></button>
        </div></div>
      </template>
      <p class="wd-footnote">{{range}} · {{desk.cfg.includeAgents?'含后台任务':'仅主会话'}} · {{desk.cfg.archived?'含归档':'不含归档'}}。每个会话保留最新一轮，有后续轮次时旧报错自动收起。</p>
    </section>

    <div class="wd-panel" ref="panel">
      <article class="card wd-evidence" v-if="chosen" :class="'wd-'+tone(chosen)">
        <div class="between"><h2>任务详情</h2><button @click="visit('detail')" class="wd-link">会话详情<ArrowUpRight :size="14"/></button></div>
        <h3>{{display(chosen)}}</h3>
        <div class="wd-meta">{{source(chosen)}} · {{stamp(chosen.updated)}}</div>
        <div class="wd-reasons">
          <div v-for="x in chosen.signals" :key="x.code" :class="'wd-'+x.group">
            <h4><component :is="x.group==='usage'?Zap:x.group==='loop'?Repeat2:CircleAlert" :size="15"/>{{x.title}}</h4>
            <p>{{x.text}}</p>
          </div>
          <div v-if="!chosen.signals.length">
            <h4><component :is="icon(chosen)" :size="15"/>{{chosen.label}}</h4>
            <p>{{chosen.open?'最近一轮仍有活动记录，请回原会话查看实际进度。':chosen.row?.status==='completed'?'末轮已正常结束，仍需按需求核对交付结果。':'目前没有触发提醒，请在原客户端核实执行状态。'}}</p>
          </div>
        </div>
        <div v-if="chosen.pending&&!desk.offline" class="wd-decisions">
          <button class="wd-primary-btn" @click="mark('done')"><Check :size="15"/>标记已处理</button>
          <div class="wd-delay">
            <button @click="mark(snooze)"><Clock3 :size="14"/>稍后</button>
            <label class="sort"><select v-model.number="snooze" aria-label="稍后提醒间隔"><option :value="30">30 分钟</option><option :value="120">2 小时</option><option :value="1440">1 天</option></select><ChevronDown/></label>
          </div>
        </div>
        <div v-else-if="chosen.handled||chosen.later" class="wd-decision">
          <span>{{chosen.handled?'已在本机处理':'稍后至 '+stamp(chosen.until)}}</span>
          <button @click="mark(null)" :disabled="desk.offline"><RotateCcw :size="13"/>撤销</button>
        </div>
        <div class="wd-subhead"><h4>近 {{desk.cfg.minutes}} 分钟</h4><button class="wd-link" @click="visit('token')">Token 透视<ArrowUpRight :size="14"/></button></div>
        <div class="wd-usage" v-if="usageRows.length">
          <div class="wd-amount"><b :title="fmt(pulse.total)">{{short(pulse.total)}}</b> Token · {{fmt(pulse.calls)}} 次响应</div>
          <div v-if="!pulse.cacheUnknown&&pulse.total" class="wd-strip">
            <span v-for="[name,val,color] in usageRows" :key="name" :style="{width:(val/pulse.total*100)+'%',background:color}"></span>
          </div>
          <div class="wd-values">
            <div v-for="[name,val,color] in usageRows" :key="name"><small><i :style="{background:color}"/>{{name}}</small><strong :title="fmt(val)">{{short(val)}}</strong></div>
          </div>
          <small v-if="pulse.cacheUnknown">缓存字段不全，未推算输入拆分。</small>
          <small v-if="pulse.baselineCount>=3&&pulse.baselineFresh>0">历史未缓存输入中位数 {{fmt(pulse.baselineFresh)}} · {{pulse.baselineCount}} 个样本</small>
          <small v-else>历史窗口样本不足或基线为零，暂不比较倍数。</small>
        </div>
        <p v-else class="wd-meta">此时段没有响应级用量记录。</p>
        <div class="wd-metrics">
          <div v-for="[key,name] in [['commands','命令'],['changes','变更'],['failures','操作失败'],['compactions','压缩']]" :key="key">
            <strong>{{fmt(pulse?.[key])}}</strong><small>{{name}}</small>
          </div>
        </div>
        <template v-if="chosen.row">
          <div class="wd-subhead"><h4>末轮操作</h4><button class="wd-link" @click="visit('recover')">恢复中心<ArrowUpRight :size="14"/></button></div>
          <ul v-if="chosen.row.activity?.length" class="wd-events">
            <li v-for="(a,i) in chosen.row.activity.slice(-3)" :key="i">
              <small>{{clock(a.ts)}}</small><span>{{kinds[a.kind]||'其他操作'}}</span>
              <b :class="{bad:a.status==='failed'}">{{a.status==='completed'?'已结束':a.status==='failed'?'失败':'结果未知'}}</b>
            </li>
          </ul>
          <p v-else class="wd-meta">末轮没有可识别的操作记录。</p>
          <button class="wd-copy" @click="copy"><component :is="copied?Check:Copy" :size="14"/>{{copied?'已复制':'复制续做提示'}}</button>
          <details class="wd-preview" ref="preview"><summary>预览提示 · 回到原会话核对，不自动执行</summary><textarea readonly aria-label="工作台续做提示" :value="prompt"></textarea></details>
        </template>
      </article>
      <article v-else class="card wd-evidence wd-guide">
        <span class="wd-sign"><MessageSquare :size="18"/></span>
        <h2>任务详情</h2>
        <p>选中任务可查看触发原因、近期用量和末轮操作。待核对只收录仍有信号的会话。</p>
        <p>首次使用时，请先确认已添加本地会话环境，并等待索引完成。</p>
      </article>
    </div>
  </div>
  <div class="wd-flash" role="status" v-if="feedback"><CheckCheck :size="16"/>{{feedback}}</div>

  <dialog class="wd-editor" ref="editor" aria-labelledby="wd-editor-title">
    <form @submit.prevent="save">
      <div class="wd-modalhead"><h2 id="wd-editor-title">任务范围与提醒规则</h2><button class="icon" title="关闭提醒设置" type="button" @click="editor.close()"><X/></button></div>
      <div class="wd-formbody">
        <h3>工作台范围</h3>
        <div class="wd-settings-grid">
          <label>最近有记录的任务<span class="select"><select v-model.number="draft.days" aria-label="任务时间范围"><option v-for="n in [1,7,30,0]" :key="n" :value="n">{{n?'近 '+n+' 天':'全部时间'}}</option></select><ChevronDown/></span></label>
          <label>单个会话统计窗口<span class="select"><select v-model.number="draft.minutes" aria-label="工作台统计窗口"><option v-for="n in desk.windowOptions" :key="n" :value="n">近 {{n}} 分钟</option></select><ChevronDown/></span></label>
        </div>
        <div class="wd-checks">
          <label><input type="checkbox" v-model="draft.includeAgents">包含子代理与后台审查</label>
          <label><input type="checkbox" v-model="draft.archived">包含归档会话</label>
        </div>
        <h3>单个会话的用量预警</h3>
        <p>每项达到设定值即提醒，填 0 关闭对应条件。所有指标来自本地日志，无法换算为订阅余额。</p>
        <div class="wd-settings-grid">
          <label v-for="[key,name,unit] in rules.slice(0,5)" :key="key">{{name}}
            <span class="wd-field"><input type="number" v-model.number="draft[key]" required step="1" :min="limits[key][0]" :max="limits[key][1]" :aria-label="name"><small>{{unit}}</small></span>
          </label>
        </div>
        <p>历史比较取过去 7 天内至少 3 个等长、非空且缓存记录完整的时段。最低输入为 0 时不设下限。缓存不明时停用未缓存相关提醒。</p>
        <h3>重复与停滞</h3>
        <div class="wd-settings-grid">
          <label v-for="[key,name,unit] in rules.slice(5)" :key="key">{{name}}
            <span class="wd-field"><input type="number" required step="1" :min="limits[key][0]" :max="limits[key][1]" :aria-label="name" v-model.number="draft[key]"><small>{{unit}}</small></span>
          </label>
        </div>
        <p>重复操作还需有压缩或失败、且未见成功变更。无新记录只提示核对，不推断卡死或等待审批。填 0 关闭对应条件。</p>
        <h3>系统通知</h3>
        <div class="wd-tray">
          <div class="wd-tray-top">
            <label class="wd-tray-toggle"><input type="checkbox" v-model="trayOn" :disabled="!desk.tray?.available" @change="resume=trayOn">系统托盘提醒</label>
            <span>{{!desk.tray?'正在连接':!desk.tray.available?'托盘不可用':trayActive?(desk.tray.paused?'已暂停':'后台提醒中'):'未开启'}}</span>
          </div>
          <template v-if="desk.tray?.available">
            <p>关闭浏览器后仍会检查新提醒。规则和处理标记同步到本机服务。可从系统托盘重新打开工作台、暂停或退出。</p>
            <div class="wd-tray-actions">
              <button type="button" :disabled="testing" @click="testNotice">发送测试通知</button>
              <button type="button" v-if="trayOn&&desk.tray.paused" @click="resume=!resume">{{resume?'保存后恢复提醒':'恢复托盘提醒'}}</button>
              <small v-if="desk.tray.checked">上次检查 {{clock(desk.tray.checked)}}</small>
            </div>
          </template>
          <p v-else>{{desk.tray?.error||'请在支持系统托盘的桌面上启动 Windows 版，或启动前设置 INSIGHT_TRAY=true。当前可以使用浏览器通知。'}}</p>
          <p role="status" v-if="testFeedback||desk.trayError">{{desk.trayError||testFeedback}}</p>
        </div>
        <label class="wd-notify"><input type="checkbox" :checked="draft.notify" @change="notification">允许浏览器发送桌面通知</label>
        <p v-if="noticeInfo" role="status">{{noticeInfo}}</p>
        <p>浏览器通知需页面保持打开。启用托盘后由托盘统一提醒，避免重复。约每 8 秒检查所有环境，通知仅显示新增数量。</p>
      </div>
      <div class="wd-buttons">
        <button type="button" class="wd-link" @click="draft={...defaults};noticeInfo='';trayOn=false;resume=false"><RotateCcw :size="14"/>恢复默认</button>
        <button class="border wd-btn" type="button" @click="editor.close()">取消</button>
        <button class="wd-primary-btn" type="submit" :disabled="desk.traySaving||!desk.tray">{{desk.traySaving?'同步中…':'保存规则'}}</button>
      </div>
    </form>
  </dialog>
</section>
</template>

<style scoped src="./desk.css"></style>
