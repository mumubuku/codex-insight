// Shell snippets use a single child process or restore every affected process variable.
export function cliCommand(windows,home,action,cwd='',sid=''){
  if(!['login','open','status','resume'].includes(action)||!home)return ''
  if(action==='resume'&&!/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(sid))return ''
  if(/[\r\n\0]/.test(home+cwd))return ''
  const args={login:' login',open:'',status:' login status',resume:' resume '+sid}[action]
  const dir=['resume','open'].includes(action)&&cwd.trim()
  if(windows){
    // PowerShell additionally treats Unicode smart single quotes as string delimiters.
    if(/[\u2018-\u201b]/.test(home+cwd))return ''
    const q=s=>"'"+s.replaceAll("'","''")+"'"
    return '& { $old=@{}; $here=Get-Location; try { Get-ChildItem Env: | Where-Object { $_.Name -match "^(CODEX_|OPENAI_|INSIGHT_|CHATGPT_(ACCESS_)?TOKEN$)" } | ForEach-Object { $old[$_.Name]=$_.Value; Remove-Item -LiteralPath $_.PSPath }; $env:CODEX_HOME='+q(home)+'; '+(dir?'Set-Location -LiteralPath '+q(dir)+' -ErrorAction Stop; ':'')+'codex'+args+' } finally { Set-Location -LiteralPath $here.Path; Remove-Item -LiteralPath Env:CODEX_HOME -ErrorAction SilentlyContinue; foreach ($k in $old.Keys) { [Environment]::SetEnvironmentVariable($k,$old[$k],"Process") } } }'
  }
  const q=s=>"'"+s.replaceAll("'","'\\''")+"'"
  return '('+(dir?'cd '+q(dir)+' || exit 1; ':'')+"unset CHATGPT_ACCESS_TOKEN CHATGPT_TOKEN $(env | sed -nE 's/^((CODEX_|INSIGHT_|OPENAI_)[[:alnum:]_]*)=.*/\\1/p'); CODEX_HOME="+q(home)+' codex'+args+')'
}
