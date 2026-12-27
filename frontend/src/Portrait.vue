<script setup>
import {computed,ref,watch} from 'vue'
import {ArrowUpRight,GitFork,History,MessagesSquare} from 'lucide-vue-next'
import AnalysisScope from './AnalysisScope.vue'
import Plot from './Plot.vue'
import {fmt} from './useMonitor'
import {defaultScope,selectTurns,portraitStats,label,share,pct} from './turnInsights'

const props=defineProps({sessions:Array,turns:Array,hidden:Boolean,dark:Boolean,focusId:String})
const emit=defineEmits(['open','branch','recover'])
const scope=ref(defaultScope())
const view=computed(()=>selectTurns(props.sessions,props.turns,scope.value))
const stats=computed(()=>portraitStats(view.value))
const period=ref('hours')
const weekdays=['周一','周二','周三','周四','周五','周六','周日']
const profile=computed(()=>{
  const values=stats.value[period.value]
  const labels=period.value==='hours'?values.map((_,i)=>i+' 时'):weekdays
  const peak=Math.max(...values)
  return {values,labels,peak,names:labels.filter((_,i)=>values[i]===peak).join('、')}
})
const grouping=ref('topics'),focus=ref('')
watch(grouping,()=>focus.value='')
const groups=computed(()=>stats.value[grouping.value])
const selection=computed(()=>groups.value.find(g=>g.key===focus.value)
  ||groups.value.find(g=>g.key!=='other')||groups.value[0])
const hits=computed(()=>[...(selection.value?.sessions.values()||[])].sort((a,b)=>b.n-a.n||b.session.updated-a.session.updated).slice(0,5))
const unit=computed(()=>grouping.value==='topics'?'条':'轮')
const recommendation=computed(()=>{
  const chosen=selection.value
  if(!chosen)return ''
  const topicTips={
    explain:'把解释所依据的代码位置和验证步骤一起记下，方便以后追问。',
    debug:'将复现方法、实际现象和最后验证结果留在同一会话，便于下次排查。',
    build:'记录构建目标、运行环境和最终回执，方便定位不同环境下的差异。',
    review:'将重复出现的检查项整理成可复用的审阅清单。',
    docs:'保留文档对应的版本和来源，更新时先核对发生过变化的部分。',
    implement:'把验收条件写在任务开头，方便每轮改动后逐项核对。',
    test:'保留失败样例和通过条件，后续验证时可复用。',
    data:'保留查询范围和统计口径，避免下次对比时使用不同的条件。',
    other:'这些消息没有匹配到明确类别，可从下方会话查看相关活动。'
  }
  if(grouping.value==='topics')return topicTips[chosen.key]
  const errorTips={
    limit:'先查看用量状态，再决定何时恢复任务。',
    rate:'查看服务提示的等待时间，避免短时间内重复重试。',
    network:'恢复连接后，先核实中断前的操作是否已经生效。',
    context:'检查最近的窗口走势，必要时整理已完成项和待办再接着做。',
    auth:'检查登录状态，恢复后再核对上次任务进度。',
    server:'先查看上次可确认的执行结果，避免重复提交同一操作。',
    other:'查看上一次可确认的操作，再决定后续步骤。'
  }
  return errorTips[chosen.key]
})
</script>
<template>
  <section class="a-panel portrait">
    <AnalysisScope v-model="scope" :sessions="sessions" :view="view" :hidden="hidden" caption="画像"/>
    <div v-if="!view.size" class="card a-none">
      <MessagesSquare/>
      <span>{{view.invalid?'请检查日期范围':turns.length?'当前筛选下没有轮次':'暂未读到轮次信息，旧日志可能缺少相关字段'}}</span>
      <button class="a-link" @click="scope=defaultScope()">恢复默认范围</button>
    </div>
    <template v-else>
      <article class="card pad">
        <div class="between"><h2>交流习惯</h2><span v-if="stats.days" class="a-tag">{{stats.first}} 至 {{stats.last}}</span></div>
        <div class="a-figures" v-if="stats.messages">
          <div><span>活跃天数</span><b>{{fmt(stats.days)}}</b><small>{{fmt(stats.activeSessions)}} 个会话有消息</small></div>
          <div><span>用户消息</span><b>{{fmt(stats.messages)}}</b><small>每个活跃日 {{fmt(+(stats.messages/stats.days).toFixed(1))}} 条</small></div>
          <div><span>平均正文长度</span><b>{{stats.texts?fmt(Math.round(stats.chars/stats.texts)):'—'}}</b><small>{{fmt(stats.texts)}} 条非空正文 · 字符</small></div>
          <div><span>附图消息占比</span><b>{{pct(share(stats.illustrated,stats.messages))}}</b><small>{{fmt(stats.illustrated)}} 条附图 · {{fmt(stats.images)}} 张图片</small></div>
        </div>
        <p v-else class="a-note">这段时间没有可识别的用户消息。仍可在下方核对轮次和报错情况。</p>
      </article>
      <div v-if="stats.messages" class="a-grid">
        <article class="card pad">
          <div class="between">
            <h2>发消息的时间</h2>
            <div class="pills">
              <button v-for="[key,name] in [['hours','按小时'],['weekdays','按星期']]" :key="key"
                :class="{picked:period===key}" :aria-pressed="period===key" @click="period=key">{{name}}</button>
            </div>
          </div>
          <Plot bars :dark="dark" :data="profile.values" :labels="profile.labels" :aria-label="period==='hours'?'各小时消息数':'各星期消息数'"/>
          <p class="a-note">消息最多的时段为 <b>{{profile.names}}</b>（{{fmt(profile.peak)}} 条）。按消息所在轮次的开始时刻统计。</p>
        </article>
        <article class="card pad">
          <div class="between"><h2>会话使用方式</h2><span class="a-tag" v-if="stats.directories">{{fmt(stats.directories)}} 个有记录的目录</span></div>
          <div class="a-list">
            <div v-for="[name,n,base] in [
              ['多会话活跃日',stats.multiDays,stats.days],
              ['跨天使用的会话',stats.crossDay,stats.activeSessions],
              ['主会话分支消息',stats.branched,stats.messages]
            ]" :key="name" class="a-line habit" :title="name+'占比 '+pct(share(n,base))">
              <span>{{name}}</span><i><i :style="{width:share(n,base)+'%'}"/></i><b>{{fmt(n)}} / {{fmt(base)}}</b>
            </div>
          </div>
          <p class="a-note">按有消息的天数和会话数计算。同一天打开多个会话，不代表它们在同时执行。分支按日志中的继承关系识别。</p>
          <div class="a-tip" v-if="stats.crossDay">有 {{fmt(stats.crossDay)}} 个会话跨天使用，可以先从上次的修改和验证记录接续工作。</div>
          <div class="a-tip" v-else-if="stats.multiDays">有 {{fmt(stats.multiDays)}} 天在多个会话发言，分别记录各自的任务范围，方便切换时找回进度。</div>
        </article>
      </div>
      <article class="card pad">
        <div class="between">
          <h2>常见任务与问题</h2>
          <div class="pills">
            <button v-for="[key,name] in [['topics','消息分类'],['issues','轮次报错']]" :key="key"
              :class="{picked:grouping===key}" :aria-pressed="grouping===key" @click="grouping=key">{{name}}</button>
          </div>
        </div>
        <div class="a-facts">
          <span>{{fmt(stats.commands)}} 条命令记录</span> · <span>{{fmt(stats.tools)}} 次工具调用记录</span> ·
          <span>{{fmt(stats.coding)}} 轮有文件变更事件</span> · <span>{{fmt(stats.failed)}} 轮报错</span>
        </div>
        <div v-if="selection" class="a-grid">
          <div>
            <div class="a-list">
              <button v-for="g in groups" :key="g.key" class="a-line" :aria-pressed="g===selection"
                :title="g.name+' · '+fmt(g.n)+unit" @click="focus=g.key">
                <span>{{g.name}}</span><i><i :style="{width:g.n/groups[0].n*100+'%'}"/></i><b>{{fmt(g.n)}} {{unit}}</b>
              </button>
            </div>
            <p class="a-note">{{grouping==='topics'?'按中英文关键词粗分，每条消息最多一个类别。混合任务、引用和附件可能造成偏差。':'仅统计有明确失败标记的轮次。中断、缺少记录或重新验证均不归入报错。'}}</p>
          </div>
          <div class="breakdown" aria-live="polite">
            <div class="between"><h3>{{selection.name}}</h3><small>{{fmt(selection.sessions.size)}} 个会话 · 最多显示 5 个</small></div>
            <div class="hit" v-for="{session,n} in hits" :key="session.id">
              <button @click="emit('open',session.id)" :title="label(session,hidden)">
                <span class="a-ellipsis">{{label(session,hidden)}}</span><ArrowUpRight :size="14"/>
              </button>
              <b>{{fmt(n)}} {{unit}}</b>
              <button class="icon" v-if="grouping==='issues'" title="查看恢复记录" @click="emit('recover',session.id)"><History/></button>
              <button class="icon" v-else title="查看会话关系" @click="emit('branch',session.id)"><GitFork/></button>
            </div>
            <p class="a-tip">{{recommendation}}</p>
          </div>
        </div>
        <div v-else class="a-none">{{grouping==='topics'?'暂无可识别的消息':'当前范围内没有记录为失败的轮次'}}</div>
      </article>
    </template>
  </section>
</template>
<style scoped>
.portrait .chart{height:178px;margin-top:14px}
.habit{grid-template-columns:110px minmax(0,1fr) auto;padding-inline:0;min-height:42px}
.habit b{min-width:85px}
.breakdown{margin-top:10px;border-left:1px solid var(--rule);padding-left:20px;min-width:0}
.hit{display:grid;grid-template-columns:minmax(0,1fr) auto 32px;align-items:center;gap:10px;border-bottom:1px solid var(--rule);padding:6px 0;font-size:13px}
.hit button:first-child{justify-content:flex-start;min-width:0;text-align:left;min-height:32px}
.hit button:first-child:hover{color:var(--brand)}
.hit b{font-weight:600}
@media(max-width:970px){.breakdown{padding:16px 0 0;margin:0;border-left:0;border-top:1px solid var(--rule)}}
@media(max-width:700px){.portrait .habit{grid-template-columns:100px minmax(0,1fr) auto;gap:5px}.habit b{min-width:0}}
</style>
