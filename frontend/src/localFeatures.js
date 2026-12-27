import {settings} from './desk.js'

export function sizeLabel(n){
  if(!Number.isFinite(n)||n<0)return '—'
  const units=['B','KiB','MiB','GiB','TiB']
  let i=0
  while(n>=1024&&i<units.length-1){i++;n/=1024}
  return n.toFixed(i===0?0:1)+' '+units[i]
}
export function indexSummary(s){
  const names={ready:'已就绪',building:'建立中',error:'需检查',off:'未开启'}
  const progress=s?.total>0?Math.round(100*s.indexed/s.total):0
  return {label:names[s?.state]||'读取中',progress:s?.state==='ready'?100:Math.min(100,Math.max(0,progress||0))}
}
export function ownsNotifications(tray){
  return !!(tray?.available&&tray?.enabled)
}
// A tray paused in its own menu must stay paused when an unrelated rule is edited.
export function trayPatch(previous,enabled,resume,values,marks){
  const {notify,...options}=settings(values)
  const patch={enabled,options,marks}
  if(!enabled||!previous?.enabled||resume)patch.paused=false
  return patch
}
