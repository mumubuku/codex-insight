// Pure calculations shared by the two turn-level views. All times are local calendar dates.
export function defaultScope(){
  return {days:0,directory:'',includeAgents:false,from:'',to:''}
}
export const isMachine = s => s.kind==='agent'||s.kind==='review'
const valid = n => Number.isFinite(n)&&n>=0
const count = n => valid(n)?n:0
const pad = n => String(n).padStart(2,'0')
const localDay = d => [d.getFullYear(),pad(d.getMonth()+1),pad(d.getDate())].join('-')
export const share = (n,d) => d>0&&valid(n)?n/d*100:null
export const pct = n => valid(n)?n.toFixed(1)+'%':'—'
export const label = (s,hidden) => !hidden&&s.title?s.title:'会话 '+String(s.id).slice(-7).toUpperCase()
export const missingDirectory = '@missing'

export function directories(sessions,scope,hidden){
  const dirs=new Map(),freq=new Map()
  for(const s of sessions){
    if(!scope.includeAgents&&isMachine(s))continue
    const id=s.directory||missingDirectory
    if(dirs.has(id))continue
    const name=id===missingDirectory?'无目录记录':s.project||'本地目录'
    dirs.set(id,name)
    freq.set(name,(freq.get(name)||0)+1)
  }
  return [...dirs].map(([id,name])=>[
    id,id===missingDirectory?name:hidden?'目录 · '+id.slice(0,6):freq.get(name)>1?name+' · '+id.slice(0,6):name
  ]).sort((a,b)=>a[1].localeCompare(b[1],'zh'))
}

function midnight(day,next=false){
  const [y,m,d]=day.split('-').map(Number)
  return new Date(y,m-1,d+Number(next)).getTime()
}

export function selectTurns(sessions,turns,scope=defaultScope(),now=Date.now()){
  let start=0,end=Infinity
  if(scope.days===-1){
    if(scope.from) start=midnight(scope.from)
    if(scope.to) end=midnight(scope.to,true)
  }else if(scope.days>0){
    const today=new Date(now)
    start=new Date(today.getFullYear(),today.getMonth(),today.getDate()-scope.days+1).getTime()
    end=midnight(localDay(today),true)
  }
  const groups=new Map()
  for(const session of sessions){
    if(!scope.includeAgents&&isMachine(session))continue
    if(scope.directory&&scope.directory!==(session.directory||missingDirectory))continue
    groups.set(session.id,{session,history:[]})
  }
  for(const t of turns)if(valid(t.ts))groups.get(t.sid)?.history.push(t)
  const active=[]
  let size=0
  for(const group of groups.values()){
    group.history.sort((a,b)=>a.ts-b.ts||a.firstAt-b.firstAt)
    group.rows=group.history.filter(t=>t.ts>=start&&t.ts<end)
    if(group.rows.length){
      active.push(group)
      size+=group.rows.length
    }
  }
  return {active,size,invalid:!(start<end)}
}

const topics={explain:'解释与追问',debug:'问题排查',build:'构建与部署',review:'检查与审阅',docs:'文档整理',
  implement:'开发改动',test:'测试验证',data:'数据查询',other:'未归类'}
const issues={limit:'用量上限',rate:'请求限流',network:'连接异常',context:'上下文超限',auth:'身份验证',
  server:'服务端异常',other:'其他错误'}
function tally(map,names,key,n,session){
  if(!valid(n)||!n)return
  if(!Object.hasOwn(names,key))key='other'
  if(!map.has(key))map.set(key,{key,name:names[key],n:0,sessions:new Map()})
  const bucket=map.get(key)
  bucket.n+=n
  const old=bucket.sessions.get(session.id)
  bucket.sessions.set(session.id,{session,n:(old?.n||0)+n})
}
const ranked = map => [...map.values()].sort((a,b)=>b.n-a.n)

export function portraitStats(view){
  const days=new Map(),categories=new Map(),errors=new Map(),dirs=new Set()
  const hours=Array(24).fill(0),weekdays=Array(7).fill(0)
  let messages=0,images=0,illustrated=0,chars=0,texts=0,failed=0,commands=0,tools=0
  let branched=0,activeSessions=0,crossDay=0,coding=0,retries=0
  for(const {session,rows} of view.active){
    const active=new Set()
    for(const t of rows){
      if(t.status==='failed'){
        failed++
        tally(errors,issues,t.category,1,session)
      }
      if(t.changes>0)coding++
      commands+=count(t.commands)
      tools+=count(t.tools)
      if(!valid(t.messages)||!t.messages)continue
      if(t.resume)retries++
      const d=new Date(t.ts),day=localDay(d)
      active.add(day)
      if(!days.has(day))days.set(day,new Set())
      days.get(day).add(session.id)
      hours[d.getHours()]+=t.messages
      weekdays[(d.getDay()+6)%7]+=t.messages
      messages+=t.messages
      if(session.parent&&!isMachine(session))branched+=t.messages
      images+=count(t.images)
      illustrated+=count(t.illustrated)
      chars+=count(t.chars)
      texts+=count(t.textCount)
      let left=t.messages
      for(const [key,n] of Object.entries(t.topics||{})){
        const assigned=Math.min(left,count(n))
        tally(categories,topics,key,assigned,session)
        left-=assigned
      }
      tally(categories,topics,'other',left,session)
    }
    if(active.size){
      activeSessions++
      if(session.directory)dirs.add(session.directory)
      if(active.size>1)crossDay++
    }
  }
  const dayKeys=[...days.keys()].sort()
  return {messages,images,illustrated,texts,chars,hours,weekdays,branched,coding,retries,
    first:dayKeys[0],last:dayKeys.at(-1),days:days.size,multiDays:[...days.values()].filter(v=>v.size>1).length,
    activeSessions,crossDay,directories:dirs.size,failed,commands,tools,
    topics:ranked(categories),issues:ranked(errors)}
}

export const gapLabels=['不足 5 分钟','5 至 60 分钟','1 至 2 小时','2 至 6 小时','6 至 24 小时','至少 24 小时']
const bounds=[5,60,120,360,1440,Infinity]
const clean=t=>t.status==='completed'&&!t.compactions
const validPair=(input,cached)=>valid(input)&&valid(cached)&&cached<=input
function response(input,cached){
  const known=validPair(input,cached)
  return {input,fresh:known?input-cached:null,rate:known?share(cached,input):null}
}
function median(list,key){
  const vals=list.map(x=>x[key]).filter(valid).sort((a,b)=>a-b)
  const n=vals.length,i=Math.floor(n/2)
  return n?(n%2?vals[i]:(vals[i]+vals[i-1])/2):null
}
function describe(samples){
  return {count:samples.length,input:median(samples,'input'),fresh:median(samples,'fresh'),
    rate:median(samples,'rate'),known:samples.filter(x=>valid(x.fresh)).length}
}

// Always establish predecessors on the complete log, even when only one date is visible.
export function usageStats(view){
  const totals={calls:0,input:0,cached:0,fresh:0,output:0,known:0,knownCalls:0,compactions:0}
  const starts=[[],[]],gaps=[],sessions=[]
  let skipped=0
  const opening={branches:0,returns:0,fresh:0}
  for(const {session,history,rows} of view.active){
    const visible=new Set(rows)
    const s={session,rows,calls:0,input:0,output:0,fresh:null,knownCalls:0,compactions:0,peak:null,latest:rows.at(-1).ts}
    let prev=null
    for(const t of history){
      if(visible.has(t)){
        const usedPct=share(t.used,t.window)
        if(usedPct!=null)s.peak=Math.max(s.peak||0,usedPct)
        s.compactions+=count(t.compactions)
      }
      if(!(t.calls>0))continue
      if(visible.has(t)){
        s.calls+=t.calls
        s.input+=count(t.input)
        s.output+=count(t.output)
        if(!(t.cacheUnknown>0)&&validPair(t.input,t.cached)){
          s.fresh=(s.fresh||0)+t.input-t.cached
          s.knownCalls+=t.calls
          totals.known+=t.input
          totals.cached+=t.cached
        }
        const first=response(t.firstInput,t.firstCached)
        if(!(t.cacheUnknown>0)&&validPair(t.input,t.cached)&&valid(first.fresh)&&!isMachine(session)){
          if(!prev&&session.parent){
            opening.branches++
            opening.fresh+=first.fresh
          }else if(prev&&t.messages>0&&valid(prev.lastAt)&&t.ts-prev.lastAt>=6*3600000){
            opening.returns++
            opening.fresh+=first.fresh
          }
        }
        if(!prev){
          if(valid(first.input)&&!isMachine(session))starts[Number(!!session.parent)].push(first)
        }else if(t.messages>0){
          const elapsed=t.ts-prev.lastAt
          if(valid(prev.lastAt)&&elapsed>=0&&valid(first.fresh)){
            const second=response(t.secondInput,t.secondCached)
            gaps.push({...first,bin:bounds.findIndex(m=>elapsed<m*60000),
              clean:clean(t)&&clean(prev),second:t.calls>=2&&valid(second.fresh)?second:null})
          }else skipped++
        }
      }
      prev=t
    }
    for(const k of ['calls','input','output','compactions','knownCalls'])totals[k]+=s[k]
    if(s.fresh!=null)totals.fresh+=s.fresh
    if(s.calls||s.peak!=null||s.compactions||rows.some(t=>valid(t.used)))sessions.push(s)
  }
  return {totals,starts:starts.map(describe),gaps,skipped,sessions,opening}
}

export function gapStats(gaps,strict=false,selected=-1){
  const samples=strict?gaps.filter(g=>g.clean):gaps
  const bins=gapLabels.map((name,i)=>({name,...describe(samples.filter(g=>g.bin===i))}))
  const pairs=samples.filter(g=>g.second&&(selected===-1||g.bin===selected))
  return {bins,count:samples.length,first:describe(pairs),second:describe(pairs.map(g=>g.second)),
    lower:pairs.filter(g=>g.fresh>g.second.fresh).length}
}
