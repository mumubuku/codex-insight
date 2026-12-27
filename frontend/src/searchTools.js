export const searchKinds=[
  ['all','全部内容'], ['title','会话标题'], ['user','我的消息'], ['assistant','助手回复'],
  ['file','文件路径'], ['command','命令'], ['error','错误'], ['code','代码']
]
export const kindName=Object.fromEntries(searchKinds)

export function localEdge(value, next=false) {
  if (!value) return 0
  const [year,month,day]=value.split('-').map(Number)
  const time=new Date(year,month-1,day+Number(next)).getTime()
  return Number.isFinite(time)&&time>=0?time:NaN
}
export function buildSearch(form,profile){
  const query=form.query.trim().replace(/\s+/gu,' ')
  if (!query) return {error:'请输入搜索关键词'}
  if (query.length>160||query.split(' ').length>8) return {error:'最多 8 个关键词，共 160 个字符'}
  const from=localEdge(form.from),to=localEdge(form.to,true)
  if (!Number.isFinite(from)||!Number.isFinite(to)||(to>0&&from>=to)) return {error:'请检查起止日期'}
  if (!profile) return {error:'请选择可用的环境'}
  return {data:{profile,query,kind:form.kind,scope:form.scope.trim(),archive:form.archive,
    from,to,allProfiles:form.allProfiles,includeAgents:form.includeAgents,preview:form.preview}}
}

// Return literal segments only. No HTML or user-supplied regular expressions.
export function highlight(text,query){
  const terms=[...new Set(query.split(' ').filter(Boolean))].sort((a,b)=>b.length-a.length)
  if (!terms.length) return [{text,match:false}]
  const pattern=terms.map(t=>t.replace(/[$.*+?^{}()|[\]\\]/g,'\\$&')).join('|')
  return text.split(new RegExp('('+pattern+')','iu')).map((text,i)=>({text,match:i%2===1})).filter(s=>s.text)
}
