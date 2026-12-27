import {computed,ref,reactive,shallowRef,onMounted,onBeforeUnmount,watch} from 'vue'
import {advanceNotices,markTask,settings,taskList} from './desk.js'
import {postApi} from './profiles.js'
import {ownsNotifications,trayPatch} from './localFeatures.js'

const PREFERENCES='insight3.desk.options',DECISIONS='insight3.desk.tasks'
function load(key){
  try{return JSON.parse(localStorage.getItem(key))||{}}catch{return {}}
}
function permission(){
  return typeof Notification==='undefined'?'unsupported':Notification.permission
}
export function useDesk(profiles,profile,hidden){
  const cfg=shallowRef(settings(load(PREFERENCES)))
  const marks=shallowRef(load(DECISIONS))
  const tray=shallowRef(null),trayError=ref(''),traySaving=ref(false)
  let trayVersion=0,writes=Promise.resolve(),queued=0
  async function trayStatus(){
    if(!alive||queued)return
    const v=++trayVersion
    try{
      const r=await fetch('/api/tray',{cache:'no-store',signal:AbortSignal.timeout(6500)})
      if(!r.ok)throw Error()
      const state=await r.json()
      if(!alive||v!==trayVersion)return
      const restore=ownsNotifications(state)&&!ownsNotifications(tray.value)
      tray.value=state
      if(restore){
        if(state.options)apply({...state.options,notify:cfg.value.notify},false)
        if(state.marks)marks.value=state.marks
      }
    }catch{
      if(v===trayVersion&&alive&&!tray.value)tray.value={error:'无法连接托盘服务，请稍后重试。'}
    }
  }
  function writeTray(patch){
    queued++
    trayVersion++
    const next=writes.then(async()=>{
      try{
        tray.value=await postApi('/api/tray',patch)
        trayError.value=''
        return true
      }catch{
        trayError.value='托盘设置未同步，请确认本地服务正在运行并重试。'
        return false
      }finally{queued--}
    })
    writes=next
    return next
  }
  async function configure(options,enabled,resume){
    if(traySaving.value)return false
    traySaving.value=true
    try{
      if(tray.value?.available){
        const ok=await writeTray(trayPatch(tray.value,enabled,resume,options,marks.value))
        if(!ok)return false
      }
      apply(options)
      return true
    }finally{traySaving.value=false}
  }
  const data=shallowRef(null),loading=ref(false),offline=ref(false)
  const permissionState=ref(permission()),storageFailed=ref(false),noticeFailed=ref(false)
  const tasks=computed(()=>taskList(data.value,cfg.value,marks.value))
  const count=computed(()=>tasks.value.filter(t=>t.pending).length)
  const failures=computed(()=>(data.value?.profiles||[]).filter(p=>p.error||!p.status?.healthy||!p.status?.ready))
  const now=computed(()=>data.value?.now||Date.now())
  const windowOptions=[5,15,30,60]
  let alive=false,request,timer,notices=null,previousWindow=0
  const scope=computed(()=>profiles.value.map(p=>p.id).sort().join('|'))
  function save(key,value){
    try{localStorage.setItem(key,JSON.stringify(value))}
    catch{storageFailed.value=true}
  }
  function mark(t,action){
    marks.value=markTask(marks.value,t,action,now.value)
    save(DECISIONS,marks.value)
    if(tray.value?.available)writeTray({marks:marks.value})
  }
  function apply(options,persist=true){
    const old=cfg.value
    cfg.value=settings(options)
    if(persist)save(PREFERENCES,cfg.value)
    notices=null
    if(old.minutes!==cfg.value.minutes){data.value=null;refresh()}
  }
  async function allow(){
    if(permission()==='default'){
      try{await Notification.requestPermission()}catch{noticeFailed.value=true}
    }
    permissionState.value=permission()
    return permissionState.value==='granted'
  }
  function report(){
    permissionState.value=permission()
    const group=advanceNotices(notices,tasks.value,data.value.profiles)
    notices=group.next
    if(ownsNotifications(tray.value)||!cfg.value.notify||permissionState.value!=='granted'||!group.fresh.length)return
    // No environment/session metadata in system notifications, even when titles are visible.
    const tag='insight-desk-'+group.fresh[0].key
    try{
      const item=new Notification('Codex Insight · 有新任务需要核对',{
        tag,body:'新增 '+group.fresh.length+' 个会话提醒。请在工作台查看依据和后续进展。'
      })
      item.onclick=()=>{window.focus();item.close()}
      item.onerror=()=>{noticeFailed.value=true}
      noticeFailed.value=false
    }catch{noticeFailed.value=true}
  }
  async function refresh(){
    if(!alive)return
    request?.abort()
    const task=request=new AbortController(),minutes=cfg.value.minutes
    const timeout=setTimeout(()=>task.abort(),30000)
    loading.value=true
    try{
      const response=await fetch('/api/desk?minutes='+minutes,{cache:'no-store',signal:task.signal})
      if(!response.ok)throw Error()
      const next=await response.json()
      if(!Array.isArray(next.profiles)||!Number.isFinite(next.now))throw Error()
      if(task!==request||!alive)return
      data.value=next
      if(previousWindow!==minutes)notices=null
      previousWindow=minutes
      offline.value=false
      report()
    }catch{
      if(task===request&&alive){offline.value=true;notices=null}
    }finally{
      clearTimeout(timeout)
      if(task===request&&alive)loading.value=false
    }
  }
  function sync(e){
    if(e.key===DECISIONS||e.key===null)marks.value=load(DECISIONS)
    if(e.key===PREFERENCES||e.key===null)apply(load(PREFERENCES),false)
  }
  function visibility(){
    if(document.visibilityState==='visible'&&!loading.value){trayStatus();refresh()}
  }
  watch(scope,(next,old)=>{
    if(!alive||next===old)return
    data.value=null;notices=null;refresh()
  })
  onMounted(()=>{
    alive=true
    trayStatus()
    refresh()
    timer=setInterval(()=>{trayStatus();if(!loading.value)refresh()},8000)
    window.addEventListener('storage',sync)
    document.addEventListener('visibilitychange',visibility)
  })
  onBeforeUnmount(()=>{
    alive=false
    clearInterval(timer);request?.abort()
    window.removeEventListener('storage',sync)
    document.removeEventListener('visibilitychange',visibility)
  })
  return reactive({cfg,data,now,tasks,count,failures,loading,offline,storageFailed,permissionState,
    tray,trayError,traySaving,configure,testTray:()=>writeTray({test:true}),
    noticeFailed,windowOptions,refresh,apply,mark,allow})
}
