<script setup>
import {computed,ref,watch} from 'vue'
import {ArrowUpRight,ChevronDown,ChevronLeft,ChevronRight,Database,GitFork,History} from 'lucide-vue-next'
import AnalysisScope from './AnalysisScope.vue'
import UsageTrail from './UsageTrail.vue'
import {fmt,short,stamp} from './useMonitor'
import {defaultScope,selectTurns,usageStats,gapStats,label,share,pct,isMachine} from './turnInsights'
const props=defineProps({sessions:Array,turns:Array,hidden:Boolean,dark:Boolean,focusId:String})
const emit=defineEmits(['open','branch','recover'])
function initialScope(id){
  return {...defaultScope(),includeAgents:props.sessions.some(s=>s.id===id&&isMachine(s))}
}
const scope=ref(initialScope(props.focusId))
const view=computed(()=>selectTurns(props.sessions,props.turns,scope.value))
const stats=computed(()=>usageStats(view.value))
const totals=computed(()=>stats.value.totals)
const opening=computed(()=>stats.value.opening)
const detailed=computed(()=>totals.value.knownCalls>0)
const metric=ref('rate'),strict=ref(false),bin=ref(-1)
const gaps=computed(()=>gapStats(stats.value.gaps,strict.value,bin.value))
const cap=computed(()=>metric.value==='rate'?100:Math.max(1,...gaps.value.bins.map(g=>g[metric.value]??0)))
function binLabel(g){
  const n=g[metric.value]
  return metric.value==='rate'?pct(n):fmt(n)
}
const rank=ref('fresh'),chosen=ref(props.focusId||''),page=ref(0),relative=ref(true)
const modes=[['fresh','未缓存输入'],['input','全部输入'],['output','输出'],['peak','峰值占用'],['compactions','压缩次数']]
function rankValue(s){
  if(['input','output'].includes(rank.value)&&!s.calls)return null
  return s[rank.value]
}
const sorted=computed(()=>[...stats.value.sessions].sort((a,b)=>
  (rankValue(b)??-1)-(rankValue(a)??-1)||b.latest-a.latest))
const current=computed(()=>sorted.value.find(s=>s.session.id===chosen.value)||sorted.value[0])
const samples=computed(()=>{
  if(!current.value)return []
  const rows=current.value.rows
  const end=rows.length-60*page.value
  return rows.slice(Math.max(0,end-60),end)
})
const latest=computed(()=>samples.value.findLast(t=>t.used>=0))
watch(()=>props.focusId,id=>{scope.value=initialScope(id);chosen.value=id||''})
watch(rank,()=>{chosen.value=''})
watch(scope,()=>{chosen.value='';bin.value=-1},{deep:true,flush:'sync'})
watch(()=>current.value?.session.id,()=>page.value=0,{flush:'sync'})
watch(()=>current.value?.rows.length,n=>{if(!n||page.value*60>=n)page.value=0})
function rankText(s,exact=false){
  const n=rankValue(s)
  return rank.value==='peak'?pct(n):exact||rank.value==='compactions'?fmt(n):short(n)
}
</script>
<template>
  <section class="a-panel token-lab">
    <AnalysisScope v-model="scope" :sessions="sessions" :view="view" :hidden="hidden" caption="深度分析"/>
    <div v-if="!current" class="card a-none">
      <Database/>
      <span>{{view.invalid?'请检查日期范围':view.size?'当前轮次缺少用量、压缩或窗口采样记录':turns.length?'当前筛选下没有轮次':'暂未读到轮次信息，旧日志可能缺少相关字段'}}</span>
      <button class="a-link" @click="scope=defaultScope()">恢复默认范围</button>
    </div>
    <template v-else>
      <div v-if="chosen&&chosen!==current.session.id" class="a-tip" role="status">
        指定会话没有可分析的用量或窗口记录，下方显示当前排行第一的会话。
      </div>
      <article class="card pad" v-if="totals.calls">
        <div class="between">
          <h2>输入如何复用</h2>
          <span class="a-tag">{{fmt(totals.calls)}} 条响应记录</span>
        </div>
        <div class="a-figures">
          <div><span>输入缓存占比</span><b>{{pct(share(totals.cached,totals.known))}}</b><small>输入总计 {{fmt(totals.input)}}</small></div>
          <div><span>未缓存输入</span><b>{{short(detailed?totals.fresh:null)}}</b><small>{{fmt(detailed?totals.fresh:null)}} Token</small></div>
          <div><span>缓存输入</span><b>{{short(detailed?totals.cached:null)}}</b><small>{{fmt(detailed?totals.cached:null)}} Token</small></div>
          <div><span>输出</span><b>{{short(totals.output)}}</b><small>{{fmt(totals.output)}} Token</small></div>
        </div>
        <p class="a-note" v-if="totals.knownCalls<totals.calls">部分轮次缺少缓存数据。仅在缓存字段完整的轮次中拆分输入并计算比例，覆盖 {{fmt(totals.knownCalls)}} / {{fmt(totals.calls)}} 条响应。</p>
        <p class="a-note" v-else>缓存占比按缓存输入总量除以输入总量计算。未缓存输入可能包含必要的历史记录，用量不能换算为套餐扣费。</p>
        <p v-if="(opening.branches||opening.returns)&&totals.fresh" class="a-tip">
          在有完整缓存记录的轮次中，<b>{{fmt(opening.branches)}}</b> 条分支首响应和 <b>{{fmt(opening.returns)}}</b> 条间隔至少 6 小时的续聊首响应，
          合计占 {{fmt(totals.knownCalls)}} 条响应的 <b>{{pct(share(opening.branches+opening.returns,totals.knownCalls))}}</b>，
          对应未缓存输入的 <b>{{pct(share(opening.fresh,totals.fresh))}}</b>（{{fmt(opening.fresh)}} Token）。两类首响应只统计主会话。
        </p>
      </article>
      <p v-else class="card pad a-note">当前范围没有可关联到轮次的响应级用量，下方仅显示采样和压缩记录。</p>
      <div class="a-grid" v-if="totals.calls">
        <article class="card pad">
          <div class="between">
            <h2>续聊间隔与缓存</h2>
            <label class="select">
              <select v-model="metric" aria-label="续聊指标">
                <option value="rate">缓存占比中位数</option>
                <option value="fresh">未缓存输入中位数</option>
                <option value="input">全部输入中位数</option>
              </select><ChevronDown/>
            </label>
          </div>
          <div class="a-facts between">
            <span>{{fmt(gaps.count)}} 轮可比较</span>
            <button class="border" :aria-pressed="strict" @click="strict=!strict;bin=-1">仅前后均完成且无压缩</button>
          </div>
          <div class="a-list" v-if="gaps.count">
            <button v-for="(g,i) in gaps.bins" :key="g.name" class="a-line gap"
              :aria-pressed="bin===i" :disabled="!g.count" @click="bin=bin===i?-1:i"
              :title="g.name+' · '+fmt(g.count)+' 轮 · '+binLabel(g)">
              <span>{{g.name}}</span><i><i :style="{width:(g[metric]??0)/cap*100+'%'}"/></i>
              <b>{{binLabel(g)}}</b><small>{{fmt(g.count)}} 轮</small>
            </button>
          </div>
          <p v-else class="a-note">需要同一会话多轮响应、有用户消息且首条响应包含缓存数据。可放宽范围查看更多。</p>
          <p class="a-note">从同一会话上一轮有记录的末条响应算到新轮开始，只比较新轮首条响应。各组含下界、不含上界，不代表缓存过期时间。{{stats.skipped?'已跳过时间重叠或缺数据的 '+fmt(stats.skipped)+' 轮。':''}}</p>
          <div v-if="gaps.count" class="a-tip">
            <div class="between"><b>{{bin<0?'全部间隔':gaps.bins[bin].name}} · 同轮前两条响应</b>
              <button v-if="bin>=0" class="a-link" @click="bin=-1">查看全部</button>
            </div>
            <template v-if="gaps.first.count">
              未缓存输入中位数从 <b>{{fmt(gaps.first.fresh)}}</b> 变为 <b>{{fmt(gaps.second.fresh)}}</b> Token。
              {{fmt(gaps.first.count)}} 轮具有完整配对，其中 {{fmt(gaps.lower)}} 轮第二条更少。
            </template>
            <span v-else>这组没有可配对的两条响应。</span>
          </div>
        </article>
        <article class="card pad">
          <div class="between"><h2>分支的起始输入</h2><span class="a-tag">会话首条响应</span></div>
          <div v-if="stats.starts.some(g=>g.count)">
            <div class="start-row"><span>中位数</span><b>无分支来源</b><b>从会话分出</b></div>
            <div class="start-row" v-for="[name,key] in [['会话数','count'],['全部输入','input'],['缓存可用会话','known'],['未缓存输入','fresh'],['缓存占比','rate']]" :key="key">
              <span>{{name}}</span>
              <b v-for="(g,i) in stats.starts" :key="i">{{key==='rate'?pct(g.rate):fmt(g[key])}}</b>
            </div>
            <p class="a-note">仅比较首条有用量记录的轮次也位于所选日期内的主会话。父会话字段缺失时归到“无分支来源”。缓存比例仅取有缓存记录且输入大于零的响应。</p>
            <p class="a-tip" v-if="stats.starts.every(g=>g.count)">分支往往带入历史。两组任务与起始输入长度都可能不同，不能把差额全算作分支带来的开销。</p>
            <p class="a-tip" v-else>只有一组有记录，暂时无法比较两组差异。</p>
          </div>
          <p v-else class="a-note">此范围没有可用的主会话首条响应。区间内的续聊不会算作新会话。</p>
        </article>
      </div>
      <article class="card pad">
        <div class="between">
          <h2>会话消耗与上下文增长</h2>
          <label class="select">
            <select aria-label="深度分析排行" v-model="rank">
              <option v-for="[id,name] in modes" :key="id" :value="id">按{{name}}排序</option>
            </select><ChevronDown/>
          </label>
        </div>
        <div class="trail-grid">
          <div class="a-list leaders">
            <label class="select">
              <select :value="current.session.id" @change="chosen=$event.target.value" aria-label="上下文分析会话">
                <option v-for="(s,i) in sorted" :key="s.session.id" :value="s.session.id">{{i+1}}. {{label(s.session,hidden)}}</option>
              </select><ChevronDown/>
            </label>
            <button v-for="(s,i) in sorted.slice(0,6)" :key="s.session.id" :aria-pressed="s===current"
              @click="chosen=s.session.id" :title="label(s.session,hidden)+' · '+rankText(s,true)">
              <small>{{i+1}}</small><span class="a-ellipsis">{{label(s.session,hidden)}}</span><b>{{rankText(s)}}</b>
            </button>
            <small v-if="rank==='fresh'&&totals.knownCalls<totals.calls">未缓存输入仅合计缓存字段完整的轮次。</small>
          </div>
          <div class="a-head">
            <div class="between">
              <h3 class="a-ellipsis" :title="label(current.session,hidden)">{{label(current.session,hidden)}}</h3>
              <div class="pills">
                <button v-for="[id,name] in [[true,'占用率'],[false,'Token 数']]" :key="String(id)"
                  :class="{picked:relative===id}" :aria-pressed="relative===id" @click="relative=id">{{name}}</button>
              </div>
            </div>
            <div class="a-facts">
              <span><i class="dot d0"/>轮末采样 · 区间峰值 {{pct(current.peak)}}</span>
              <span><i class="dot pack-dot"/>压缩 · 区间共 {{fmt(current.compactions)}} 次</span>
            </div>
            <UsageTrail v-if="samples.some(t=>t.compactions>0||(t.used>=0&&(!relative||t.window>0)))" :rows="samples" :dark="dark" :relative="relative"/>
            <div v-else class="a-none">{{latest?'缺少窗口容量，请切换到 Token 数查看采样':'本页缺少可用的窗口采样和压缩记录'}}</div>
            <div class="between">
              <small v-if="samples.length">{{stamp(samples[0].ts).slice(0,16)}} 至 {{stamp(samples.at(-1).ts).slice(0,16)}}</small>
              <div class="flex" v-if="current.rows.length>60">
                <button class="icon" title="更早的轮次" :disabled="current.rows.length<=(page+1)*60" @click="page++"><ChevronLeft/></button>
                <small>{{page+1}} / {{Math.ceil(current.rows.length/60)}}</small>
                <button class="icon" title="更新的轮次" :disabled="!page" @click="page--"><ChevronRight/></button>
              </div>
            </div>
            <p class="a-note">
              <template v-if="latest">本页最后采样 {{fmt(latest.used)}} / {{latest.window>0?fmt(latest.window):'—'}} Token。</template>
              每轮仅取最后一次可用采样，缺失处留空。峰值不含轮中未保留的波动，右轴为压缩次数。
            </p>
            <div class="a-actions">
              <button class="border" @click="emit('open',current.session.id)"><ArrowUpRight/>会话详情</button>
              <button class="border" @click="emit('branch',current.session.id)"><GitFork/>会话关系</button>
              <button class="border" @click="emit('recover',current.session.id)"><History/>恢复记录</button>
            </div>
          </div>
        </div>
      </article>
    </template>
  </section>
</template>
<style scoped>
.token-lab .gap{grid-template-columns:100px minmax(0,1fr) 82px 70px}
.gap small{text-align:right}
.gap:disabled,.icon:disabled{cursor:default;opacity:.6}
.start-row{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));padding:12px 3px;text-align:right;gap:8px;border-bottom:1px solid var(--rule);font-size:13px}
.start-row:first-child{margin-top:13px}
.start-row span{text-align:left;color:var(--sub)}
.start-row b{overflow-wrap:anywhere;font-weight:600}
.start-row b:last-child{color:var(--brand)}
.trail-grid{display:grid;grid-template-columns:minmax(220px,31%) minmax(0,1fr);gap:22px;margin-top:16px}
.a-list.leaders{margin:0;grid-template-columns:minmax(0,1fr);align-content:start}
.leaders .select{margin-bottom:9px}
.leaders button{width:100%;display:grid;grid-template-columns:20px minmax(0,1fr) auto;text-align:left;padding:9px 8px;min-height:38px;font-size:13px;border-radius:8px}
.leaders button:is(:hover,[aria-pressed=true]){background:var(--soft);color:var(--brand)}
.leaders b{font-weight:600}
.pack-dot{background:#e69a47}
@media(max-width:790px){.trail-grid{grid-template-columns:minmax(0,1fr);gap:12px}.leaders button:nth-of-type(n+4){display:none}}
@media(max-width:650px){.token-lab .gap{grid-template-columns:80px minmax(0,1fr) 67px 56px;font-size:12px;padding-inline:1px;gap:4px}.gap small{font-size:11px}.start-row{font-size:12px;gap:4px}}
</style>
