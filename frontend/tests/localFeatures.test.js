import test from 'node:test'
import assert from 'node:assert/strict'
import {sizeLabel,indexSummary,ownsNotifications,trayPatch} from '../src/localFeatures.js'

test('index progress, idle/empty state and binary storage units',()=>{
  assert.equal(sizeLabel(0),'0 B')
  assert.equal(sizeLabel(1536),'1.5 KiB')
  assert.equal(sizeLabel(2**30),'1.0 GiB')
  assert.equal(sizeLabel(-1),'—')
  assert.equal(indexSummary({state:'building',total:0}).progress,0)
  assert.equal(indexSummary({state:'building',total:3,indexed:2}).progress,67)
  assert.equal(indexSummary({state:'ready',total:0,indexed:0}).progress,100)
  assert.equal(indexSummary({state:'error'}).label,'需检查')
})
test('an installed tray owns notices even while paused, headless fallback stays usable',()=>{
  assert.equal(ownsNotifications({enabled:true,available:true,paused:true}),true)
  assert.equal(ownsNotifications({enabled:true,available:false}),false)
  assert.equal(ownsNotifications({enabled:false,available:true}),false)
  assert.equal(ownsNotifications(null),false)
})
test('tray rules do not leak browser options, alter a paused tray, or treat zero as absent',()=>{
  const marks={'abcd-xyz':{done:true,reason:'input',until:0}}
  const cfg=trayPatch({enabled:true,paused:true},true,false,{notify:true,fresh:0,minutes:5,other:'private'},marks)
  assert.equal(cfg.options.fresh,0)
  assert.equal(cfg.options.minutes,5)
  assert.deepEqual(cfg.marks,marks)
  assert(!('paused' in cfg||'notify' in cfg.options||'other' in cfg.options))
  assert.equal(trayPatch({enabled:true},true,true,{},{}).paused,false)
  assert.equal(trayPatch({enabled:false},true,false,{},{}).paused,false)
})
