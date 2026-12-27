<script setup>
import {computed} from 'vue'
import {ChevronDown,FolderOpen,UsersRound,RotateCcw} from 'lucide-vue-next'
import {directories,defaultScope} from './turnInsights'
import {fmt} from './useMonitor'

const props=defineProps({sessions:Array,view:Object,hidden:Boolean,caption:String})
const scope=defineModel({required:true})
const dirs=computed(()=>directories(props.sessions,scope.value,props.hidden))
function toggleRole(){
  const next={...scope.value,includeAgents:!scope.value.includeAgents}
  if(!directories(props.sessions,next,true).some(([id])=>id===next.directory))next.directory=''
  scope.value=next
}
</script>
<template>
  <div class="a-controls">
    <div class="a-filter">
      <label class="select a-dir"><FolderOpen :size="15"/>
        <select v-model="scope.directory" :aria-label="caption+'工作目录'">
          <option value="">全部目录</option>
          <option v-if="scope.directory&&!dirs.some(([id])=>id===scope.directory)" :value="scope.directory">目录已移除</option>
          <option v-for="[id,name] in dirs" :key="id" :value="id">{{name}}</option>
        </select><ChevronDown/>
      </label>
      <label class="select"><select v-model.number="scope.days" :aria-label="caption+'时间范围'">
        <option :value="0">全部时间</option><option :value="1">今天</option><option :value="7">近 7 天</option>
        <option :value="30">近 30 天</option><option :value="90">近 90 天</option><option :value="-1">自选日期</option>
      </select><ChevronDown/></label>
      <div v-if="scope.days===-1" class="a-dates">
        <input type="date" v-model="scope.from" class="border" :aria-label="caption+'开始日期'">
        <span>至</span>
        <input type="date" v-model="scope.to" class="border" :aria-label="caption+'结束日期'">
      </div>
      <button class="border" :aria-pressed="scope.includeAgents" @click="toggleRole" title="计入子代理和后台审查"><UsersRound/>含后台任务</button>
      <button class="icon" @click="scope=defaultScope()" :title="'重置'+caption+'筛选'"><RotateCcw/></button>
    </div>
    <span class="a-meta" aria-live="polite">
      <template v-if="view.invalid">结束日期不能早于开始日期</template>
      <template v-else>{{fmt(view.active.length)}} 个会话 · {{fmt(view.size)}} 轮 · 按本机轮次开始时间</template>
    </span>
  </div>
</template>
<style>
/* Shared layout for screens based on turn summaries. */
.a-panel{display:grid;gap:16px;min-width:0;grid-template-columns:minmax(0,1fr);--a-blue:#4288db}
.a-panel .a-controls,.a-panel .a-filter,.a-panel .a-dates,.a-panel .a-actions{display:flex;align-items:center;flex-wrap:wrap;gap:9px;min-width:0}
.a-panel .a-controls{justify-content:space-between}
.a-panel .a-meta,.a-panel .a-note{color:var(--sub);font-size:13px;line-height:1.7}
.a-panel .a-note{margin-top:12px}
.a-panel .a-dir{width:175px}
.a-panel .select{max-width:100%;min-width:0}
.a-panel .select select{min-width:0;text-overflow:ellipsis}
.a-panel .a-dir select{padding-left:31px}
.a-panel .a-dir svg:first-child{position:absolute;left:10px;pointer-events:none}
.a-panel .border{padding:0 11px}
.a-panel .border[aria-pressed=true]{background:var(--soft);color:var(--brand);border-color:var(--accent)}
.a-panel .a-dates{font-size:13px;gap:6px;color:var(--sub)}
.a-panel .a-dates input{width:132px;padding:0 6px;appearance:auto;min-width:0}
.a-panel .a-grid{display:grid;gap:16px;grid-template-columns:repeat(2,minmax(0,1fr))}
.a-panel .a-grid .pad,.a-panel .a-head{min-width:0}
.a-panel .a-figures{display:grid;gap:14px;grid-template-columns:repeat(4,minmax(0,1fr));margin-top:15px}
.a-panel .a-figures>div{min-width:0;padding:0 16px;border-left:1px solid var(--rule)}
.a-panel .a-figures>div:first-child{border:0;padding-left:0}
.a-panel .a-figures b{display:block;font-size:clamp(21px,2.1vw,29px);font-weight:650;margin:2px 0;overflow-wrap:anywhere;line-height:1.32}
.a-panel .a-figures span{font-size:13px;color:var(--sub)}
.a-panel .a-figures small{display:block;overflow-wrap:anywhere}
.a-panel .a-tag{font-size:12px;background:var(--soft);color:var(--brand);padding:3px 9px;border-radius:8px}
.a-panel .a-tip{padding:12px 14px;border-radius:10px;background:var(--soft);font-size:13px;line-height:1.75;margin-top:15px}
.a-panel .a-link{font-size:13px;color:var(--brand);gap:4px}
.a-panel .a-link:hover{text-decoration:underline}
.a-panel .a-list{display:grid;gap:3px;margin-top:12px}
.a-panel .a-line{display:grid;gap:10px;width:100%;grid-template-columns:100px minmax(0,1fr) 78px;text-align:left;font-size:13px;align-items:center;padding:7px;border-radius:7px}
.a-panel button.a-line:is(:hover,[aria-pressed=true]){background:var(--soft);color:var(--brand)}
.a-panel .a-line i{height:8px;background:var(--track);border-radius:5px;overflow:hidden}
.a-panel .a-line i i{display:block;background:var(--accent)}
.a-panel .a-line b{font-weight:600;text-align:right}
.a-panel .a-ellipsis{min-width:0;text-overflow:ellipsis;overflow:hidden;white-space:nowrap}
.a-panel .a-none{color:var(--sub);text-align:center;padding:35px 12px;display:grid;justify-items:center;align-content:center;gap:10px}
.a-panel .pills{flex-wrap:wrap}
.a-panel .a-actions{margin-top:12px}
.a-panel .a-actions button{min-height:32px}
.a-panel .a-facts{display:flex;align-items:center;gap:8px;flex-wrap:wrap;margin:12px 0;color:var(--sub);font-size:13px}
@media(max-width:970px){
  .a-panel .a-grid{grid-template-columns:minmax(0,1fr)}
  .a-panel .a-figures>div{padding:0 6px 0 14px}
}
@media(max-width:700px){
  .a-panel,.a-panel .a-grid{gap:12px}
  .a-panel .a-figures{grid-template-columns:repeat(2,minmax(0,1fr));gap:15px 8px}
  .a-panel .a-figures>div:nth-child(odd){padding-left:0;border:0}
  .a-panel .a-dir{width:calc(100% - 122px);max-width:200px}
  .a-panel .a-dates{order:2;flex-wrap:nowrap;width:100%}
  .a-panel .a-dates input{flex:1;max-width:150px}
  .a-panel .a-line{gap:6px;grid-template-columns:90px minmax(0,1fr) 68px}
  .a-panel .a-filter{width:100%;gap:7px}
  .a-panel .a-filter .select:nth-child(2){width:115px}
}
</style>
