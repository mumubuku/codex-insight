import {test} from 'node:test'
import assert from 'node:assert/strict'
import {buildForest, searchGroups} from '../src/branchForest.js'

const row=(id,parent,extra={})=>({id,parent,kind:'user',indexed:true,...extra})
const snapshot=[
  row('A',null,{messages:3,compactions:2,title:'Private topic',calls:2,total:14}),
  row('B','A',{messages:4,compactions:1,project:'Archive',calls:1,total:11}),
  row('C','A',{messages:2,model:'Demo',calls:0,total:999}),
  row('D','B',{messages:5,calls:1,total:7,kind:'agent'}),
  row('E','D',{messages:1,kind:'review'}),
  row('F',null,{indexed:false})
]

test('group metadata counts every indexed node once, even when the input is reordered',()=>{
  for(const records of [snapshot,snapshot.slice().reverse()]){
    const {groups,background,nodes}=buildForest(records)
    assert.equal(background,2)
    assert.equal(groups.length,2)
    const [main,single]=groups
    assert.deepEqual(main.nodes.map(n=>n.id),['A','B','C'])
    assert.equal(nodes.get('B').parent.id,'A')
    assert.equal(main.messages,9)
    assert.equal(main.total,25)
    assert.equal(main.withUsage,2)
    assert.equal(main.compactions,3)
    assert.equal(main.layers,2)
    assert.equal(main.width,2)
    assert.equal(single.indexed,0)
    assert.equal(single.layers,1)
    assert.equal(single.root.id,'F')
  }
  const g=buildForest(snapshot,true).groups[0]
  assert.equal(g.total,32)
  assert.equal(g.background,2)
  assert.equal(g.layers,4)
  assert.equal(g.nodes.length,5)
  assert.equal(snapshot[1].parent,'A')
})

test('only allowed fields are searchable while titles are hidden',()=>{
  const {groups}=buildForest(snapshot)
  const search=(q,hidden)=>searchGroups(groups,q,hidden,'all').flatMap(r=>r.matches.map(n=>n.id))
  assert.deepEqual(search(' PRIVATE ',false),['A'])
  assert.deepEqual(search('private',true),[])
  assert.deepEqual(search('archive',true),[])
  assert.deepEqual(search('demo',true),['C'])
  assert.deepEqual(search('b',true),['B'])
  assert.equal(searchGroups(groups,'',false,'single').length,1)
  assert.equal(searchGroups(groups,'',false,'linked').length,1)
  assert.equal(searchGroups(groups,'',false,'broken').length,0)
  assert.deepEqual(buildForest([]).groups,[])
})

test('absent and filtered parents are not counted as sessions',()=>{
  const missing=[row('A','gone'),row('B','gone'),row('C','A'),row('D','bot'),row('bot',null,{kind:'agent'})]
  const {groups}=buildForest(missing)
  assert.equal(groups.length,2)
  assert.equal(groups[0].root.reason,'missing')
  assert.equal(groups[1].root.reason,'filtered')
  assert.deepEqual(groups[0].nodes.map(n=>n.id),['A','C','B'])
  assert.equal(groups[0].layers,2)
  assert.equal(searchGroups(groups,'',false,'broken').length,2)
  assert.equal(buildForest([...missing,row('gone')],true).groups[0].root.id,'gone')
})

test('cycles break deterministically without losing attached children',()=>{
  const records=[row('X','B'),row('C','A'),row('A','B'),row('B','C'),row('Z','Z')]
  for(const input of [records,records.slice().reverse()]){
    const {groups}=buildForest(input)
    assert.deepEqual(groups.map(n=>n.root.id),['A','Z'])
    assert.equal(groups[0].root.reason,'cycle')
    assert.equal(groups[1].root.reason,'cycle')
    assert.deepEqual(groups.flatMap(g=>g.nodes.map(n=>n.id)),['A','C','B','X','Z'])
  }
})

test('a long chain and a broad tree do not depend on recursive traversal',()=>{
  const input=Array.from({length:12000},(_,i)=>row(String(i),i?String(i-1):null))
  const g=buildForest(input.slice().reverse()).groups[0]
  assert.equal(g.layers,input.length)
  assert.equal(g.width,1)
  assert.ok(g.nodes.every(n=>n.column===0))
  const fan=buildForest(input.map((s,i)=>({...s,parent:i?'0':null}))).groups[0]
  assert.equal(fan.width,input.length-1)
  assert.equal(fan.layers,2)
  assert.equal(fan.root.column,(fan.width-1)/2)
  assert.equal(new Set(fan.root.children.map(n=>n.column)).size,input.length-1)
})
