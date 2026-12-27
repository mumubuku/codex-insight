import test from 'node:test'
import assert from 'node:assert/strict'
import {buildSearch,highlight,localEdge} from '../src/searchTools.js'

const form={query:' hello   世界 ',kind:'all',archive:'any',scope:'',from:'',to:'',preview:false,includeAgents:false,allProfiles:false}

test('historical searches stay within selected environment by default',()=>{
  const data=buildSearch(form,'environment-A').data
  assert.equal(data.profile,'environment-A')
  assert.equal(data.query,'hello 世界')
  assert.deepEqual([data.preview,data.allProfiles,data.includeAgents],[false,false,false])
  for (const query of [' ','123456789'.repeat(20),'a b c d e f g h i'])assert(buildSearch({...form,query},'a').error)
  assert(buildSearch(form,'').error)
})

test('dates include the last selected day using local midnight',()=>{
  const q=buildSearch({...form,from:'2026-03-08',to:'2026-03-08'},'a').data
  assert.equal(q.from,new Date(2026,2,8).getTime())
  assert.equal(q.to,new Date(2026,2,9).getTime())
  assert.equal(localEdge(''),0)
  assert(buildSearch({...form,from:'2026-09-05',to:'2026-09-04'},'a').error)
})

test('highlight keeps HTML and regex punctuation as literal text',()=>{
  const text='git src/C++.cpp [ok] <X> git GIT $1 * ?'
  const pieces=highlight(text,'gIt C++ [ok] <x> $1 * ?')
  assert.equal(pieces.map(x=>x.text).join(''),text)
  assert.deepEqual(pieces.filter(x=>x.match).map(x=>x.text),['git','C++','[ok]','<X>','git','GIT','$1','*','?'])
})
