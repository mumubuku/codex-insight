import {ref,shallowRef, onMounted, onBeforeUnmount,watch} from 'vue'
import {envUrl} from './profiles'
export const fmt=n => n==null || n<0?'—':Number(n).toLocaleString('en-US')
export const short=n => n==null||n<0?'—':n>=1e9?(n/1e9).toFixed(2)+'B':n>=1e6?(n/1e6).toFixed(2)+'M':n>=1e3?(n/1e3).toFixed(1)+'K':fmt(n)
export const ratio=s=>s&&s.window>0&&s.used!=null&&s.used>=0?s.used/s.window*100:-1
export const percent=n=>n<0?'—':n.toFixed(1)+'%'
export const clock=t=>new Date(t).toLocaleTimeString('zh-CN',{hour12:false})
export const date=t=>new Date(t).toLocaleDateString('sv-SE')
export const stamp=t=>!t?'暂无记录':date(t)+' '+clock(t)
export const ago=(t,now)=>!t?'—':now-t<60000?'刚刚':now-t<3600000?Math.floor((now-t)/60000)+' 分钟前':now-t<86400000?Math.floor((now-t)/3600000)+' 小时前':date(t).slice(5)
export const cls=n=>n>=90?'hot':n>=80?'warm':''
export const sum=(rows,key)=>rows.reduce((n,s)=>n+s[key],0)

async function json(url){
  const controller=new AbortController(), timeout=setTimeout(()=>controller.abort(),12000)
  try{
    const res=await fetch('/api/'+url,{cache:'no-store',signal:controller.signal})
    if (!res.ok) throw Error(res.status)
    return await res.json()
  } finally{clearTimeout(timeout)}
}
export function useMonitor(selected,profile) {
  const empty=()=>({sessions:[],packs:[],daily:[],hours:[]})
  const overview=shallowRef(empty()),status=shallowRef({})
  const detail=shallowRef(null),now=ref(Date.now()),online=ref(false),pending=ref(false),failed=ref(false)
  let event,interval,lastSeen=0,lastFetch=0,version=0,epoch=0,queued=false,stopped=false
  function acceptStatus(s){
    if(status.value.instance && s.instance && s.instance!==status.value.instance){
      // A restarted process can reuse a revision or point at a different Codex home.
      epoch++
      version++
      overview.value=empty()
      selected.value=''
      detail.value=null
    }
    status.value=s
    now.value=lastSeen=Date.now()
  }
  async function loadDetail(){
    const id=selected.value, generation=++version
    failed.value=false
    if(!id)return
    try{
      const r=await json(envUrl('session/'+encodeURIComponent(id),profile.value))
      if(generation===version&&id===selected.value) detail.value=r
    }catch{if(generation===version){failed.value=true;detail.value=null}}
  }
  watch(selected,()=>{detail.value=null;loadDetail()},{flush:'sync'})
  async function reload(force=false){
    if(stopped||!profile.value)return
    if(pending.value){queued ||= force;return}
    pending.value=true
    const requestedEpoch=epoch
    try{
      const v=await json(envUrl('overview',profile.value))
      if(stopped||requestedEpoch!==epoch)return
      acceptStatus(v.status)
      lastFetch=Date.now()
      online.value=true
      if(Array.isArray(v.sessions)){
        const prev=overview.value.sessions.find(s=>s.id===selected.value)
        overview.value=v
        const cur=v.sessions.find(s=>s.id===selected.value)
        if(cur&&(force||failed.value||!prev||cur.calls!==prev.calls||cur.measured!==prev.measured||cur.compactions!==prev.compactions))loadDetail()
      }
    }catch{if(requestedEpoch===epoch)online.value=false}
    finally{
      pending.value=false
      if(queued){queued=false;reload(true)}
    }
  }
  function connect(id){
    event?.close()
    version++;epoch++
    status.value={};overview.value=empty()
    online.value=false;selected.value='';detail.value=null
    lastFetch=0
    reload(true)
    if(!window.EventSource)return
    const source=event=new EventSource(envUrl('/api/events',id))
    let opened=false
    event.onopen=()=>{if(event===source&&opened)reload(true);opened=true}
    event.addEventListener('scan',e=>{
      if(event!==source)return
      let s
      try{s=JSON.parse(e.data)}catch{online.value=false;return}
      const previous=epoch
      acceptStatus(s)
      if(previous!==epoch)reload(true)
      else if(s.ready&&(s.revision!==overview.value.revision||failed.value||!online.value))reload()
      else if(!s.ready)online.value=true
    })
    event.onerror=()=>{if(event===source)online.value=false}
  }
  watch(profile,connect,{flush:'sync'})
  onMounted(()=>{
    if(profile.value)connect(profile.value)
    interval=setInterval(()=>{
      now.value=Date.now()
      if (pending.value)return
      if (now.value-lastFetch>=30000) reload(true)
      else if(!online.value||now.value-lastSeen>Math.max(6000,(overview.value.interval||2000)*3)) reload()
    },2000)
  })
  onBeforeUnmount(()=>{stopped=true;version++;event?.close();clearInterval(interval)})
  return {overview, status,detail,now,online,pending,failed,reload,loadDetail}
}
