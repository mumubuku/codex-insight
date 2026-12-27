import test from 'node:test'
import assert from 'node:assert/strict'
import {advice,handoff,recoveryRows,state} from '../src/recovery.js'

const seed=(key,status,extra={})=>({sid:'test',key,status,ts:0,last:0,calls:2,actions:{},lastCheckAt:-1,lastChangeAt:-1,...extra})
function entries(history,rows=history){
 return recoveryRows({active:[{session:{id:'test',title:'PRIVATE_TITLE'},history,rows}]},2000000)
}
test('retains the actual neighbors across a date filter and distinguishes repeat errors',()=>{
 const hist=[seed('1','failed'),seed('2','failed',{category:'auth',resume:true}),seed('3','completed')]
 const [x]=entries(hist,[hist[1]])
 assert.equal(x.prev,hist[0]);assert.equal(x.next,hist[2]);assert(x.repeat);assert(!x.last)
 assert.equal(state(x.row,0),'身份验证')
 assert.match(handoff(x,0),/重复失败/)
})
test('warns before replaying a commit, never copies title, identifier or raw commands',()=>{
 const [x]=entries([seed('one','interrupted',{actions:{commit:1},lastCheckAt:4,lastChangeAt:5,calls:0})])
 assert(x.last)
 const text=handoff(x,0)
 assert.match(text,/先回查/);assert.match(text,/未识别/);assert.match(text,/缺少响应/)
 assert.doesNotMatch(text,/PRIVATE_TITLE|one|test/)
})
test('missing completion is not an error, recent open tasks are not marked stale',()=>{
 const live=seed('open','running',{last:2000000})
 assert(!entries([live])[0].last)
 assert.equal(state(live,4000000),'缺少结束记录')
 const [unknown]=entries([seed('inf','unknown')])
 assert.equal(unknown.failed,false);assert(unknown.missing)
 const [done]=entries([seed('done','completed',{lastChangeAt:100,lastCheckAt:150})])
 assert.match(advice(done,0).join(' '),/核查覆盖范围/)
 assert.equal(done.last,false)
})
