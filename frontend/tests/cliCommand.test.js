import test from 'node:test'
import assert from 'node:assert/strict'
import {cliCommand} from '../src/cliCommand.js'
test('only predefined actions and an exact session id can be used',()=>{
  assert.equal(cliCommand(false,'/home/agent','raw'),'')
  assert.equal(cliCommand(true,'D:/demo','resume','','other; test'),'')
  assert.equal(cliCommand(true,'D:/demo\nnew','open'),'')
  assert.equal(cliCommand(false,'/home/demo','resume','','12345678-1234-1234-1234-123456789abc').includes('codex resume '),true)
})
test('CLI commands escape paths and isolate provider settings',()=>{
  const win=cliCommand(true,"C:\\profiles\\Ann's lab",'open',"D:\\Ann's work")
  assert.ok(win.includes("Ann''s lab")&&win.includes("Ann''s work")&&win.includes('finally'))
  const unix=cliCommand(false,"/home/test's path",'status')
  assert.ok(unix.includes("'\\''")&&unix.includes('codex login status')&&unix.includes('OPENAI_'))
})
