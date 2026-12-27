import test from 'node:test'
import assert from 'node:assert/strict'
import {defaultScope,selectTurns,portraitStats,usageStats,gapStats,directories,label} from '../src/turnInsights.js'

const sessions=[
  {id:'r',directory:'aaaaaa',title:'secret title',project:'private',kind:'user'},
  {id:'f',directory:'aaaaaa',kind:'user',parent:'r'},
  {id:'a',directory:'bbbbbb',project:'private',kind:'agent'},
  {id:'b',kind:'review'},
  {id:'u',kind:'unknown'}
]
const t0=new Date(2025,0,12,10).getTime(),hour=3600_000
const row=(sid,ts,extra={})=>({sid,ts,firstAt:ts+500,lastAt:ts+1000,status:'completed',
  calls:1,input:100,cached:50,output:40,firstInput:100,firstCached:50,secondInput:-1,secondCached:-1,
  messages:1,topics:{explain:1},chars:18,textCount:1,compactions:0,used:100,window:200,...extra})
const byScope=(rows,filters={})=>selectTurns(sessions,rows,{...defaultScope(),...filters},t0)

test('branch starts and long-gap returns have disjoint attributed first responses',()=>{
  const rows=[row('r',t0),row('f',t0+1),row('f',t0+6*hour+1001),row('r',t0+6*hour),row('a',t0+1)]
  const stats=usageStats(byScope(rows,{includeAgents:true}))
  assert.deepEqual(stats.opening,{branches:1,returns:1,fresh:100})
  rows[2].cacheUnknown=1
  assert.deepEqual(usageStats(byScope(rows)).opening,{branches:1,returns:0,fresh:50})
})

test('scope uses local calendar boundaries and excludes automation by default',()=>{
  const turns=sessions.map(s=>row(s.id,t0))
  const midnight=new Date(2025,0,12).getTime(),next=new Date(2025,0,13).getTime()
  turns.push(row('r',midnight),row('r',midnight-1),row('r',next-1),row('r',next))
  assert.equal(byScope(turns).size,7)
  assert.equal(byScope(turns,{days:1}).size,5)
  assert.equal(byScope(turns,{days:-1,from:'2025-01-12',to:'2025-01-12',directory:'aaaaaa'}).size,4)
  assert.equal(byScope(turns,{days:-1,from:'2025-01-13',to:'2025-01-12'}).invalid,true)
  assert.equal(byScope(turns,{includeAgents:true}).size,9)
  assert.equal(byScope(turns,{directory:'@missing'}).size,1)
  assert.equal(byScope(turns,{directory:'bbbbbb',includeAgents:true}).size,1)
  assert.equal(byScope(turns,{directory:'aaaaaa',days:-1,from:'2025-01-13'}).size,1)
})
test('hidden labels never contain title or project; directories with same name remain distinct',()=>{
  assert(!label(sessions[0],true).includes('secret'))
  const hidden=directories(sessions,{includeAgents:true},true)
  assert(!JSON.stringify(hidden).includes('private'))
  const normal=directories(sessions,{includeAgents:true},false)
  assert.equal(normal.length,3)
  assert.equal(new Set(normal.map(d=>d[1])).size,3)
})
test('profile groups by days with messages, assigns each message once and preserves errors without text',()=>{
  const stats=portraitStats(byScope([
    row('r',t0,{messages:3,textCount:2,chars:6,illustrated:1,images:3,topics:{docs:1,test:1},commands:2}),
    row('f',t0+hour,{changes:2,status:'interrupted',topics:{futureKind:1}}),
    row('r',t0+24*hour,{resume:true,tools:3}),
    row('r',t0+48*hour,{messages:0,chars:0,textCount:0,status:'failed',category:'network'}),
    row('a',t0),row('b',t0)
  ]))
  assert.equal(stats.days,2)
  assert.equal(stats.multiDays,1)
  assert.equal(stats.activeSessions,2)
  assert.equal(stats.branched,1)
  assert.equal(stats.crossDay,1)
  assert.equal(stats.messages,5)
  assert.equal(stats.chars,42)
  assert.equal(stats.texts,4)
  assert.equal(stats.illustrated,1)
  assert.equal(stats.images,3)
  assert.equal(stats.coding,1)
  assert.equal(stats.retries,1)
  assert.equal(stats.commands,2)
  assert.equal(stats.tools,3)
  assert.deepEqual(stats.hours.slice(10,12),[4,1])
  assert.equal(stats.weekdays[6],4)
  assert.equal(stats.topics[0].key,'other')
  assert.equal(stats.topics[0].n,2)
  assert.equal(stats.topics.reduce((n,g)=>n+g.n,0),5)
  assert.equal(stats.failed,1)
  assert.equal(stats.issues[0].key,'network')
})
test('first recorded responses are attributed to roots and branches once, across time filters',()=>{
  const rows=[
    row('r',t0+hour,{firstInput:150,input:150}),
    row('f',t0,{firstInput:250,firstCached:100,input:250,cached:100}),
    row('r',t0-24*hour,{firstInput:80,input:80}),
    row('r',t0-10,{calls:0,firstInput:-1,lastAt:-1}),
    row('a',t0)]
  const all=usageStats(byScope(rows,{includeAgents:true}))
  assert.deepEqual(all.starts.map(g=>[g.count,g.input,g.fresh]),[[1,80,30],[1,250,150]])
  const days=usageStats(byScope(rows,{days:1}))
  assert.deepEqual(days.starts.map(g=>g.count),[0,1])
  assert.equal(days.gaps[0].bin,5)
  assert.equal(days.totals.calls,2)
  assert.equal(days.totals.input,400)
  assert.equal(days.totals.fresh,250)
})
test('cache medians use matched first/second pairs and respect gap boundaries and both turn statuses',()=>{
  const history=[row('r',t0)]
  for(const gap of [2,5,60,120,360,1440]){
    history.push(row('r',history.at(-1).lastAt+gap*60000,{
      calls:2,firstInput:100,firstCached:0,secondInput:120,secondCached:100,
      input:220,cached:100,status:gap===60?'failed':'completed',compactions:gap===360?1:0
    }))
  }
  history.push(row('r',history.at(-1).lastAt+1200,{firstCached:100,cached:100}))
  const {gaps}=usageStats(byScope(history.reverse()))
  const all=gapStats(gaps)
  assert.deepEqual(all.bins.map(g=>g.count),[2,1,1,1,1,1])
  assert.equal(all.bins[0].fresh,50)
  assert.equal(all.bins[0].rate,50)
  assert.equal(all.first.count,6)
  assert.equal(all.first.fresh,100)
  assert.equal(all.second.fresh,20)
  assert.equal(all.lower,6)
  assert.equal(gapStats(gaps,false,0).first.count,1)
  assert.deepEqual(gapStats(gaps,true).bins.map(g=>g.count),[2,1,0,0,0,0])
})
test('partial cache coverage, missing samples, zero input and overlaps are not fabricated',()=>{
  const stats=usageStats(byScope([
    row('r',t0,{cacheUnknown:1,firstCached:-1,cached:0}),
    row('r',t0+100,{cacheUnknown:1,firstCached:-1,cached:0}),
    row('r',t0+hour,{input:0,cached:0,firstInput:0,firstCached:0}),
    row('f',t0,{used:-1,window:-1,cacheUnknown:1,firstCached:-1,cached:0}),
    row('u',t0,{calls:0,compactions:2,used:-1,window:-1})
  ]))
  assert.equal(stats.totals.calls,4)
  assert.equal(stats.totals.knownCalls,1)
  assert.equal(stats.totals.known,0)
  assert.equal(stats.sessions.find(s=>s.session.id==='f').fresh,null)
  assert.equal(stats.sessions.find(s=>s.session.id==='u').peak,null)
  assert.equal(stats.skipped,1)
  assert.equal(stats.starts[0].known,0)
  assert.equal(stats.starts[0].fresh,null)
  assert.equal(stats.starts[0].rate,null)
  assert.equal(gapStats(stats.gaps).bins[1].rate,null)
  assert.equal(stats.totals.compactions,2)
  assert.equal(usageStats(byScope([])).sessions.length,0)
  assert.equal(portraitStats(byScope([])).topics.length,0)
})
test('absolute samples remain available when window or cache fields are incomplete',()=>{
  const stats=usageStats(byScope([
    row('u',t0,{calls:0,used:550,window:-1}),
    row('r',t0,{cached:400,firstCached:400})
  ]))
  assert.equal(stats.sessions.find(s=>s.session.id==='u').peak,null)
  assert.equal(stats.starts[0].rate,null)
  assert.equal(stats.starts[0].input,100)
  assert.equal(stats.totals.knownCalls,0)
})
