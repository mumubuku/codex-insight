import {errors} from './recovery.js'

export const defaults=Object.freeze({
  minutes:15,days:7,includeAgents:false,archived:false,
  fresh:500000,output:50000,total:10000000,multiple:4,minimum:50000,
  failures:3,repeats:6,quiet:30,notify:false
})
export const limits={
  fresh:[0,1e10],output:[0,1e10],total:[0,1e11],multiple:[0,1000],minimum:[0,1e10],
  failures:[0,500],repeats:[0,1000],quiet:[0,1440]
}
export function settings(input={}){
  const result={...defaults}
  for(const [key,[min,max]] of Object.entries(limits)){
    const n=input?.[key]
    if(Number.isSafeInteger(n)&&n>=min&&n<=max)result[key]=n
  }
  for(const key of ['includeAgents','archived','notify'])result[key]=input?.[key]===true
  if([5,15,30,60].includes(input?.minutes))result.minutes=input.minutes
  if([1,7,30,0].includes(input?.days))result.days=input.days
  return result
}
const fmt=n=>Number(n).toLocaleString('zh-CN')
const minute=60000
const valid=n=>Number.isFinite(n)&&n>=0
const meets=(n,limit)=>limit>0&&valid(n)&&n>=limit
const simpleStatus={completed:'正常结束',interrupted:'已中断',failed:'轮次报错',running:'最近有活动',unknown:'缺少结束记录'}

// Storage contains only opaque local keys and decisions, never log excerpts, titles or paths.
export function taskKey(profile,id,row){
  const data=JSON.stringify([profile,id,row?.key,row?.ts])
  let a=2166136261,b=5381
  for(let i=0;i<data.length;i++){
    a=Math.imul(a^data.charCodeAt(i),16777619)
    b=Math.imul(b,33)^data.charCodeAt(i)
  }
  return (a>>>0).toString(36)+'-'+(b>>>0).toString(36)
}

export function usageSignals(p,cfg){
  const list=[]
  if(!p?.calls)return list
  const push=(code,title,text)=>list.push({group:'usage',code,title,text})
  const fresh=p.cacheUnknown?null:p.fresh
  const span='近 '+cfg.minutes+' 分钟，'
  if(meets(fresh,cfg.fresh))push('fresh','未缓存输入偏高',span+'未缓存输入 '+fmt(fresh)+'，达到提醒值 '+fmt(cfg.fresh)+' Token。')
  if(meets(p.output,cfg.output))push('output','输出偏高',span+'输出 '+fmt(p.output)+'，达到提醒值 '+fmt(cfg.output)+' Token。')
  if(meets(p.total,cfg.total))push('total','总用量偏高',span+'输入与输出合计 '+fmt(p.total)+'，达到提醒值 '+fmt(cfg.total)+' Token。')
  if(cfg.multiple>0&&p.baselineCount>=3&&p.baselineFresh>0&&valid(fresh)&&fresh>=cfg.minimum&&fresh>=cfg.multiple*p.baselineFresh){
    push('baseline','高于历史水平','未缓存输入 '+fmt(fresh)+'，为本会话过往 '+fmt(p.baselineCount)+' 个可比较时段中位数 '+fmt(p.baselineFresh)+' 的 '+(fresh/p.baselineFresh).toFixed(1)+' 倍，提醒值为 '+cfg.multiple+' 倍。')
  }
  return list
}

// Warnings describe observations, not inferred program state. A quiet log cannot prove
// a hang. Read-only work may be deliberate, even with a substantial number of calls.
export function taskSignals(t,prev,p,cfg,now){
  const signals=[]
  if(!t)return signals
  const push=(group,code,title,text)=>signals.push({group,code,title,text})
  const failed=t.status==='failed',running=t.status==='running'
  const age=now-Math.max(t.last||0,t.ts||0)
  const waiting=running&&['approval','input'].includes(t.waiting)
  if(waiting){
    const title=t.waiting==='approval'?'收到审批请求':'收到输入请求'
    push('review',t.waiting,title,'记录中有'+title.slice(2)+'，尚未见后续进度。请回原客户端核实。')
  }else if(failed){
    const label=errors[t.category]||'轮次报错'
    const repeat=prev?.status==='failed'
    push('review','failed',label,(repeat?'相邻两轮均有错误。':'')+'末轮记录为'+label+'，请核对当前进度再续做。')
  }else if(t.status==='interrupted'){
    push('review','interrupted','轮次中断','最新一轮有中断标记。若是主动停止，可以标记为已处理。')
  }
  if((failed||t.status==='interrupted')&&t.lastChangeAt>0&&!(t.lastCheckAt>t.lastChangeAt)){
    push('review','check','变更待核对','本轮最后一次文件变更后，未见构建或测试命令正常退出的记录。请检查实际结果。')
  }
  if(running&&!waiting&&t.last>0&&meets(age/minute,cfg.quiet)){
    push('loop','quiet','长时间无新记录','已有 '+fmt(Math.floor(age/minute))+' 分钟没有新记录，也未见结束标记。可能在等待长任务或日志写入，请回原会话确认。')
  }
  if(!p||(!running&&!failed)||waiting)return signals
  const period='近 '+cfg.minutes+' 分钟，'
  const failedNow=failed||t.actionFailures>0
  if(failedNow&&meets(p.failureStreak,cfg.failures)){
    push('loop','streak','相同命令连续失败',period+'末尾同一命令已连续失败 '+fmt(p.failureStreak)+' 次。请检查报错和执行环境。')
  }else if(failedNow&&meets(p.repeatFailure,cfg.failures)){
    push('loop','retry','相同命令反复失败',period+'同一命令出现 '+fmt(p.repeatFailure)+' 次失败。核实失败后是否已有成功回执。')
  }else if(failed&&prev?.status==='failed'&&meets(p.sameError,cfg.failures)){
    push('loop','same','同类错误反复出现',period+'一类轮次错误已出现 '+fmt(p.sameError)+' 次，最近两轮都报错。')
  }
  const repeated=meets(p.repeatCommand,cfg.repeats)||meets(p.repeatRead,cfg.repeats)
  if(running&&repeated&&p.changes===0&&(!t.lastChangeAt||t.lastChangeAt<=now-cfg.minutes*minute)&&
      ((p.failures>0&&t.actionFailures>0)||(p.compactions>0&&t.compactions>0))){
    const kind=meets(p.repeatRead,cfg.repeats)?'读取命令':'命令'
    const times=kind==='命令'?p.repeatCommand:p.repeatRead
    push('loop','loop','疑似重复操作',period+'同一'+kind+'出现 '+fmt(times)+' 次，另有 '+fmt(p.failures||0)+' 次操作失败、'+fmt(p.compactions||0)+' 次压缩。未见成功变更，请核实是否仍有进展。')
  }
  return signals
}

export function taskList(snapshot,cfg,marks={}){
  if(!Array.isArray(snapshot?.profiles))return []
  const now=snapshot.now, result=[]
  for(const env of snapshot.profiles){
    if(env.error||!env.status?.ready||!env.status?.healthy)continue
    const pulse=new Map((env.pulse||[]).map(p=>[p.sid,p]))
    const groups=new Map()
    for(const t of env.turns||[]){
      if(!groups.has(t.sid))groups.set(t.sid,[])
      groups.get(t.sid).push(t)
    }
    for(const s of env.sessions||[]){
      if((!cfg.archived&&s.archived)||(!cfg.includeAgents&&['agent','review'].includes(s.kind)))continue
      const p=pulse.get(s.id)
      // A compact previous turn lacks actions. Equal start times are disambiguated by
      // the server's full latest turn, even if an earlier log record arrived late.
      const [row,prev]=(groups.get(s.id)||[]).sort((a,b)=>b.ts-a.ts||Number(!!b.actions)-Number(!!a.actions)||(b.last||0)-(a.last||0))
      if(!row&&!p?.calls)continue
      const updated=Math.max(row?.last||0,row?.ts||0,p?.updated||0)
      if(cfg.days&&updated<now-cfg.days*86400000)continue
      const key=taskKey(env.id,s.id,row)
      const usage=usageSignals(p,cfg)
      const task=taskSignals(row,prev,p,cfg,now)
      const loops=task.filter(x=>x.group==='loop')
      const review=task.filter(x=>x.group==='review')
      const signals=[...review,...loops,...usage]
      const state=row?.status||'unknown'
      const open=state==='running'&&!['input','approval'].includes(row.waiting)&&
        now-row.last<Math.min(cfg.quiet||30,30)*minute
      const mark=marks[key]
      // A new terminal error or an explicit request must not be hidden by an older decision.
      const escalation=review[0]?.code||''
      const applies=mark&&(!escalation||mark.reason===escalation)
      const handled=!!(applies&&mark.done)
      const later=!!(applies&&!handled&&mark.until>now)
      const pending=!!(signals.length&&!handled&&!later)
      result.push({key,env:env.id,session:s,row,prev,p,updated,signals,review,loops,usage,open,
        handled,later,until:later?mark.until:null,pending,escalation,
        label:signals[0]?.title||(open?'近期活动':state==='running'?'未见结束标记':simpleStatus[state]||'暂无状态'),
        repeat:state==='failed'&&prev?.status==='failed'})
    }
  }
  return result.sort((a,b)=>Number(b.pending)-Number(a.pending)||
    Number(b.open)-Number(a.open)||b.updated-a.updated||a.key.localeCompare(b.key))
}

export function markTask(marks,task,mode,now){
  const entries=Object.entries(marks).filter(([k,v])=>k!==task.key&&v&&(v.done||v.until>now)).slice(-1999)
  if(mode==='done'||(Number.isFinite(mode)&&mode>0)){
    entries.push([task.key,{done:mode==='done',until:mode==='done'?0:now+mode*minute,reason:task.escalation}])
  }
  return Object.fromEntries(entries)
}

// Only announce new signals observed after the first full snapshot. An unavailable
// environment must be primed again after it reconnects.
export function advanceNotices(previous,tasks,envs){
  const next=new Map(),fresh=[]
  for(const env of envs||[]){
    if(env.status?.ready&&env.status.healthy&&!env.error)next.set(env.id,new Set())
  }
  for(const t of tasks){
    const cur=next.get(t.env),old=previous?.get(t.env)
    if(!t.pending||!cur)continue
    let added=false
    for(const signal of t.signals){
      const id=t.key+'/'+signal.code
      cur.add(id)
      if(old&&!old.has(id))added=true
    }
    if(added)fresh.push(t)
  }
  return {next,fresh}
}
