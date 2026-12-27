import test from 'node:test'
import assert from 'node:assert/strict'
import {advanceNotices,defaults,settings,taskList,taskSignals,usageSignals,markTask,taskKey} from '../src/desk.js'

const now=1800000000000
const minute=60000
function turn(status='running',options={}){
  return {sid:'shared',key:'private-key',ts:now-120000,last:now-1000,status,actions:{},...options}
}
function profile(id='home',rows=[turn()],pulse={},session={}){
  return {id,name:'private-home',status:{ready:true,healthy:true},turns:rows,
    sessions:[{id:'shared',title:'private-title',project:'private-project',kind:'user',...session}],
    pulse:[{sid:'shared',updated:rows.at(-1)?.last,calls:0,changes:0,...pulse}]}
}
function list(profiles,marks={},time=now,cfg=defaults){
  return taskList({profiles,now:time},cfg,marks)
}
const codes=values=>values.map(x=>x.code)
test('desk guards settings restored from storage, including intentional zeroes',()=>{
  const c=settings({minutes:7,days:-1,quiet:-30,failures:2.5,notify:'true',total:0,fresh:null,includeAgents:true})
  assert.deepEqual(c,{...defaults,total:0,includeAgents:true})
  assert.deepEqual(settings(null),defaults)
})
test('desk ignores missing usage and incomplete cache instead of fabricating uncached tokens',()=>{
  const p={calls:0,total:20000000,output:90000,fresh:900000,cacheUnknown:1,baselineFresh:20,baselineCount:10}
  assert.deepEqual(usageSignals(p,defaults),[])
  assert.deepEqual(codes(usageSignals({...p,calls:4},defaults)),['output','total'])
  assert.deepEqual(codes(usageSignals({...p,calls:4,cacheUnknown:0},defaults)),['fresh','output','total','baseline'])
  assert.deepEqual(usageSignals({...p,calls:4,cacheUnknown:0},settings({output:0,fresh:0,total:0,multiple:0})),[])
})
test('desk compares high usage with nonzero per-session medians only above noise floor',()=>{
  const p={calls:2,fresh:50000,baselineFresh:12500,baselineCount:3}
  assert.deepEqual(codes(usageSignals(p,defaults)),['baseline'])
  for(const change of [{fresh:49999},{baselineCount:2},{baselineFresh:0},{baselineFresh:13000},{baselineFresh:null}]){
    assert.deepEqual(usageSignals({...p,...change},defaults),[])
  }
})
test('desk distinguishes explicit requests from quiet logs and long read-only activity',()=>{
  const t=turn('running',{ts:now-50*minute,last:now-30*minute})
  const p={repeatRead:35,repeatCommand:35,changes:0,compactions:1}
  assert.deepEqual(codes(taskSignals(t,null,p,defaults,now)),['quiet'])
  assert.deepEqual(codes(taskSignals({...t,waiting:'approval'},null,p,defaults,now)),['approval'])
  assert.deepEqual(codes(taskSignals({...t,waiting:'input'},null,p,defaults,now)),['input'])
  assert.deepEqual(taskSignals(t,null,p,settings({quiet:0}),now),[])
  assert.deepEqual(taskSignals(turn(),null,p,defaults,now),[])
  assert.deepEqual(codes(taskSignals(turn('running',{compactions:1}),null,p,defaults,now)),['loop'])
  assert.deepEqual(taskSignals(turn('running',{compactions:1}),null,{...p,changes:1},defaults,now),[])
})
test('desk only evaluates latest turn failures with corroborating signals',()=>{
  const bad=turn('failed',{category:'limit',lastChangeAt:now-8000,lastCheckAt:now-9000})
  const cfg=defaults
  assert.deepEqual(codes(taskSignals(bad,null,{failureStreak:3},cfg,now)),['failed','check','streak'])
  assert.deepEqual(codes(taskSignals({...bad,lastCheckAt:now-2000},null,{repeatFailure:4},cfg,now)),['failed','retry'])
  assert.deepEqual(codes(taskSignals(bad,bad,{sameError:4},cfg,now)),['failed','check','same'])
  const past={...bad,ts:now-3600000,last:now-140000}
  const p=profile('a',[past,turn('completed')],{failedTurns:4,repeatFailure:7,compactions:5,failureStreak:3})
  assert.equal(list([p])[0].pending,false)
  const old={ts:bad.ts,last:now+100,sid:'shared',key:'older',status:'failed'}
  assert.equal(list([profile('b',[old,turn('completed')])])[0].row.status,'completed')
})
test('desk separates profiles and manages snoozes, handling, undo and escalation',()=>{
  const t=turn('running',{actionFailures:4})
  const p={failureStreak:4}
  const one=profile('home',[t],p),two=profile('work',[t],p)
  const tasks=list([one,two])
  assert.equal(tasks.filter(t=>t.pending).length,2)
  const personal=tasks.find(t=>t.env==='home')
  let marks=markTask({},personal,30,now)
  assert.equal(list([one,two],marks).filter(t=>t.pending).length,1)
  assert.equal(list([one],marks,now+10*minute)[0].later,true)
  assert.equal(list([one],marks,now+30*minute)[0].later,false)
  marks=markTask(marks,personal,'done',now)
  assert.equal(list([one],marks)[0].handled,true)
  assert.doesNotMatch(JSON.stringify(marks),/private|home|shared/)
  const failed=profile('home',[turn('failed')])
  assert.equal(list([failed],marks)[0].pending,true)
  assert.notEqual(taskKey('home','shared',t),taskKey('home','shared',{...t,ts:t.ts+1}))
  assert.deepEqual(markTask(marks,personal,null,now),{})
})
test('desk hides retired scopes, broken sources, old turns, background and archived by default',()=>{
  const profiles=[profile('agent',[turn()],{},{kind:'agent'}),profile('review',[turn()],{},{kind:'review'}),
    profile('old',[turn('failed',{ts:now-10*86400000,last:now-9*86400000})]),
    profile('archive',[turn()],{},{archived:true}),{...profile('bad'),error:true},
    {...profile('pending'),status:{ready:false,healthy:true}}]
  assert.equal(list(profiles).length,0)
  assert.equal(list(profiles,{},now,settings({includeAgents:true,archived:true,days:0})).length,4)
})
test('desk primes unseen sources, only notifies new alerts and re-primes after reconnect',()=>{
  const good=profile(),bad=profile('home',[turn('failed')])
  const warm=advanceNotices(null,list([good]),[good])
  assert.deepEqual(warm.fresh,[])
  const newAlerts=advanceNotices(warm.next,list([bad]),[bad])
  assert.equal(newAlerts.fresh.length,1)
  assert.deepEqual(advanceNotices(newAlerts.next,list([bad]),[bad]).fresh,[])
  const reset=advanceNotices(newAlerts.next,[],[{...bad,error:true}])
  assert.deepEqual(advanceNotices(reset.next,list([bad]),[bad]).fresh,[])
  const other=profile('other',[turn('failed')])
  assert.deepEqual(advanceNotices(newAlerts.next,list([bad,other]),[bad,other]).fresh,[])
})
