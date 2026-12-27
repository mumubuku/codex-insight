import {ref,shallowRef,onMounted,onBeforeUnmount,computed} from 'vue'

export const envUrl=(path,id)=>id?path+(path.includes('?')?'&':'?')+'profile='+encodeURIComponent(id):path
let token=''
async function catalog(){
  const response=await fetch('/api/profiles',{cache:'no-store',signal:AbortSignal.timeout(12000)})
  if(!response.ok)throw Error('无法连接环境服务。')
  const data=await response.json()
  token=data.token
  return data
}
export async function postApi(path,payload){
  if(!token)await catalog()
  const response=await fetch(path,{method:'POST',headers:{'Content-Type':'application/json','X-Insight-Token':token},
    body:JSON.stringify(payload),cache:'no-store',signal:AbortSignal.timeout(22000)})
  if(!response.ok){
    if(response.status===403)token=''
    const message=await response.json().then(r=>r.message).catch(()=>null)
    const error=Error(message||({403:'服务已重启，请重新操作。',404:'请求已过期，请重新执行。',429:'已有任务在运行，请稍后再试。'}[response.status])||'本机操作未完成，请稍后重试。')
    error.status=response.status
    throw error
  }
  return response.json()
}
export function useProfiles(){
  const meta=shallowRef({profiles:[]}),profile=ref(''),syncError=ref(false)
  const profiles=computed(()=>meta.value.profiles)
  const current=computed(()=>profiles.value.find(p=>p.id===profile.value))
  let timer,request=0,inFlight=0
  function choose(id){
    if(!profiles.value.some(p=>p.id===id))return false
    profile.value=id
    try{sessionStorage.setItem('insight.env',id)}catch{}
    return true
  }
  async function refresh(){
    const ticket=++request
    inFlight++
    try{
      const data=await catalog()
      if(ticket!==request)return
      let stored=''
      try{stored=sessionStorage.getItem('insight.env')}catch{}
      meta.value=data
      if(!current.value)choose(stored)||choose(data.profiles[0]?.id)
      syncError.value=false
    }catch{if(ticket===request)syncError.value=true}
    finally{inFlight--}
  }
  onMounted(()=>{refresh();timer=setInterval(()=>{if(!inFlight)refresh()},10000)})
  onBeforeUnmount(()=>{clearInterval(timer);request++})
  return {profiles,profile,current,meta,refresh,choose,syncError}
}
