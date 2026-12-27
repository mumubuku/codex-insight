import {ref,shallowRef,watch,onBeforeUnmount} from 'vue'

// Only the analysis screens request turn summaries. Append-only sequence numbers let a
// changed turn replace itself without re-downloading the rest of the user's history.
import {envUrl} from './profiles'
export function useTurns(overview,enabled,profile){
  const turns=shallowRef([]), ready=ref(false), pending=ref(false), error=ref(false)
  let records=new Map(), seq=0, controller, scope, queued=false, stopped=false
  function clear(){
    controller?.abort()
    records=new Map()
    turns.value=[]
    ready.value=false
    error.value=false
    seq=0
  }
  async function refresh(){
    if(stopped||!enabled.value||!overview.value.status?.ready)return
    if(pending.value){queued=true;return}
    const {turnEpoch:epoch,turnSeq:until,status}=overview.value
    if(!Number.isSafeInteger(until)){error.value=true;return}
    if(ready.value&&seq===until){error.value=false;return}
    const src=scope, abort=controller=new AbortController()
    pending.value=true
    try{
      const changed=[]
      let after=seq
      while(after<until){
        const timeout=setTimeout(()=>abort.abort(),18000)
        try{
          const res=await fetch(envUrl('/api/turns?after='+after+'&until='+until,profile.value),{signal:abort.signal,cache:'no-store'})
          if(!res.ok)throw Error()
          const page=await res.json()
          if(src!==scope||stopped)return
          if(page.instance!==status.instance||page.epoch!==epoch||!Number.isSafeInteger(page.next)||
            page.next<=after||page.next>until||!Array.isArray(page.turns))throw Error()
          changed.push(...page.turns)
          after=page.next
        }finally{clearTimeout(timeout)}
      }
      for(const row of changed)records.set(row.sid+'/'+row.key,row)
      seq=until
      turns.value=Array.from(records.values()).sort((a,b)=>a.ts-b.ts||a.firstAt-b.firstAt)
      ready.value=true;error.value=false
    }catch{if(src===scope&&!stopped)error.value=true}
    finally{
      pending.value=false
      if(queued){queued=false;refresh()}
    }
  }
  watch([overview,enabled],()=>{
    const next=(overview.value.status?.instance||'')+':'+overview.value.turnEpoch
    if(next!==scope){scope=next;clear()}
    refresh()
  },{immediate:true,flush:'sync'})
  onBeforeUnmount(()=>{stopped=true;controller?.abort()})
  return {turns,ready,pending,error,refresh}
}
