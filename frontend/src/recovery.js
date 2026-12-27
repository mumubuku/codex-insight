export const errors={limit:'用量上限',rate:'请求限流',server:'服务端异常',network:'连接异常',auth:'身份验证',context:'上下文超限',other:'其他错误'}
export const kinds={test:'测试命令',build:'构建命令',deploy:'部署命令',commit:'提交或推送命令',change:'文件变更',tool:'外部工具',command:'命令'}
export const topic={test:'测试验证',review:'检查审阅',debug:'问题排查',implement:'开发改动',explain:'解释分析',build:'构建部署',data:'数据查询',docs:'文档整理',other:'未归类'}
export function state(t,now){
  if(!t)return '无相邻记录'
  if(t.status==='failed')return errors[t.category]||errors.other
  if(t.status==='interrupted')return '已中断'
  if(t.status==='completed')return '正常结束'
  if(t.status==='running'&&t.last>0&&now-t.last<=1800000)return '尚未结束'
  return '缺少结束记录'
}
export function recoveryRows(view,now){
  const flat=[]
  for(const {session,history,rows} of view.active){
    const chosen=new Set(rows)
    for(let i=0;i<history.length;i++){
      const row=history[i]
      if(!chosen.has(row))continue
      const prev=history[i-1],next=history[i+1]
      const failed=row.status==='failed',stopped=row.status==='interrupted'
      const missing=state(row,now)==='缺少结束记录'
      const repeat=failed&&prev?.status==='failed'
      const last=!next&&(failed||stopped||missing)
      const key=row.sid+'/'+row.key
      flat.push({session,key,row,prev,next,failed,stopped,missing,repeat,last})
    }
  }
  return flat.sort((a,b)=>b.row.ts-a.row.ts||a.key.localeCompare(b.key))
}
const actions={
 limit:'确认可用额度已恢复，再继续未完成的步骤。',
 rate:'等请求限制解除，避免连续重试。先检查最后一次操作是否返回了结果。',
 auth:'先确认本机登录状态。不要向会话发送密钥或登录凭据。',
 network:'核对连接和本地进度。中途断线时，远端操作可能已经生效。',
 context:'先整理已完成、约束和遗留事项，必要时带上这份交接信息新开会话。',
 server:'先核对服务状态和本轮最后一次返回，确认没有重复执行风险。',
 other:'检查原会话最后的报错信息，先定位原因再继续。'
}
export function advice(item,now){
  const {row:t,prev,next,repeat}=item
  const a=[]
  if(next)a.push('后面还有其他轮次。先核对后续进度，避免重做已处理的任务。')
  if(repeat)a.push('连续两轮报错。先查清重复失败的环节，再决定是否重试。')
  if(t.status==='failed')a.push(actions[t.category]||actions.other)
  else if(t.status==='interrupted')a.push('核对中断原因和当前任务目标，保留用户已经确认的修改。')
  else if(t.status==='completed')a.push('本轮有正常结束记录。需要继续时，先核对原需求的验收条件。')
  else if(state(t,now)==='尚未结束')a.push('本轮近期还有活动，请先回原会话查看进度，避免启动重复任务。')
  else a.push('日志里未找到结束信号。先回原会话核实是否仍在执行。')
  if(t.resume&&prev?.status==='failed')a.push('这是报错后的续做轮次。请一并核对上一轮的操作。')
  if(t.actions.commit||t.actions.deploy)a.push('命令中出现了提交、推送或部署信号。先回查目标端状态，未经确认不要重复执行。')
  if(t.lastChangeAt>=0){
    a.push(t.lastCheckAt>t.lastChangeAt?'修改后发现构建或测试命令正常退出，请核查覆盖范围和结果。':'最后一次修改后，未识别到正常退出的构建或测试命令。请按项目要求复核。')
  }
  if(t.actionFailures)a.push('有 '+t.actionFailures+' 条操作返回失败标记，核实是否已经在后续步骤处理。')
  if(!t.calls)a.push('本轮缺少响应级用量记录，无法判断实际消耗。')
  return a
}
export function handoff(item,now){
 const t=item.row
 const steps=Object.entries(t.actions).map(([k,n])=>(kinds[k]||'操作')+' × '+n).join('、')
 return [
   '请在当前会话中核对 '+new Date(t.ts).toLocaleString('zh-CN',{hour12:false})+' 这一轮的目标与最新进度。',
   '本轮日志状态为'+state(t,now)+'。'+(steps?'可见操作包括'+steps+'。':'未识别到操作记录。'),
   ...advice(item,now),
   '先说明已完成、尚未验证和下一步，再按原需求继续。不要重复已生效的操作，也不要扩大原有授权范围。'
 ].join('\n')
}
