<script setup>
import {ref,computed,watch} from 'vue'
import {Terminal,Layers,FolderOpen,Plus,Check,Copy,ArrowUpRight,X,Pencil,Unlink,LockKeyhole,RefreshCw,ShieldCheck,ArrowRight,Monitor,UserRound} from 'lucide-vue-next'
import {postApi} from './profiles'
import {cliCommand} from './cliCommand'
import {fmt,short} from './useMonitor'

const props=defineProps({meta:Object,profile:String,hidden:Boolean})
const emit=defineEmits(['selected','refresh'])
const rows=computed(()=>props.meta.profiles)
const mode=ref(''),target=ref(''),name=ref(''),home=ref(''),cwd=ref(''),action=ref('login')
const picked=computed(()=>rows.value.find(x=>x.id===target.value))
const busy=ref(false),error=ref(''),done=ref(''),checked=ref({}),copied=ref(false)
const snippet=computed(()=>cliCommand(props.meta.windows,picked.value?.home,action.value,cwd.value))
const titles={create:'新建独立环境',attach:'连接已有环境',rename:'编辑环境别名',remove:'从 Insight 移除',cli:'在 Codex CLI 中使用'}
const labels={login:'登录账号',open:'打开终端',status:'检查登录'}
const alias=p=>props.hidden?'环境 '+(rows.value.indexOf(p)+1):p.name
function open(next,p){
  target.value=p?.id||'';mode.value=next;name.value=p?.name||''
  home.value='';cwd.value='';error.value='';done.value='';copied.value=false
  action.value=p?.sessions?'open':'login'
}
watch(()=>props.hidden,()=>open(''))
watch(()=>picked.value?.id,(id,old)=>{if(old&&!id&&target.value)open('')})
watch([action,cwd],()=>{done.value='';error.value='';copied.value=false})
async function submit(){
  if(busy.value||props.hidden)return
  busy.value=true;error.value='';done.value=''
  const id=target.value,op=mode.value,act=action.value
  try{
    if(op==='cli'){
      const {result}=await postApi('/api/profiles/cli',{action:act,id,cwd:cwd.value})
      if(result==='connected'||result==='unconfirmed')checked.value[id]=result
      if(target.value!==id||mode.value!=='cli'||act!==action.value)return
      done.value=result==='launched'?(act==='login'?'已请求打开登录窗口。完成官方登录后，可在此检查登录状态。':'已请求打开独立终端，请在新窗口确认环境。'):result==='connected'?'CLI 已确认登录。':'CLI 未确认登录。请在终端核对登录状态。'
      return
    }
    const res=await postApi('/api/profiles',{action:op,id,name:name.value,home:home.value})
    open('');emit('refresh')
    done.value=op==='remove'?'已从列表移除，原目录和登录状态保留。':op==='rename'?'环境名称已更新。':op==='create'?'独立环境已就绪。点击「账号与终端」完成登录。':'已连接。建立索引后即可查看分析。'
    if(op==='remove')delete checked.value[id]
  }catch(e){error.value=e.message||'操作未完成，请重试。'}
  finally{busy.value=false}
}
async function copy(){
  try{await navigator.clipboard.writeText(snippet.value);copied.value=true}catch{error.value='未能写入剪贴板，请手动选择命令。'}
}
</script>

<template>
<section class="env3">
 <div class="heading"><div><h1>环境管理</h1><p>为不同账号保留独立的工作记录，在同一个工作台查看进度。</p></div>
  <div class="tools"><button class="icon" title="刷新环境" @click="emit('refresh')"><RefreshCw/></button>
   <button class="ghost" :disabled="hidden||meta.locked" @click="open('attach')"><FolderOpen/>连接目录</button>
   <button class="solid" :disabled="hidden||meta.locked" @click="open('create')"><Plus/>新建环境</button>
  </div>
 </div>
 <div v-if="hidden||meta.locked" class="banner"><LockKeyhole :size="17"/>{{hidden?'隐私模式下隐藏别名和目录，环境编辑与启动已暂停。':'环境清单读取失败。已暂停编辑，请检查 data 目录中的 profiles 文件。'}}</div>
 <div v-if="done&&!mode" class="success" role="status"><Check/>{{done}}<button @click="done=''" aria-label="关闭反馈"><X/></button></div>
 <div class="envLayout">
  <div>
   <article class="card envCard" v-for="p in rows" :key="p.id" :class="{selected:p.id===profile}">
    <div class="envHead">
     <div class="envLogo"><UserRound v-if="p.managed"/><Monitor v-else-if="p.primary"/><Layers v-else/></div>
     <div class="identity"><div class="envTitle"><h2>{{alias(p)}}</h2><span v-if="p.id===profile">当前</span><small>{{p.primary?'启动目录':p.managed?'独立环境':'外部目录'}}</small></div>
       <p class="envPath" v-if="!hidden">{{p.home}}</p>
     </div>
     <div class="tools" v-if="!hidden&&!meta.locked">
      <button class="icon" title="编辑环境别名" @click="open('rename',p)"><Pencil/></button>
      <button class="icon" v-if="!p.primary" title="移除环境" @click="open('remove',p)"><Unlink/></button>
     </div>
    </div>
    <div class="envMetrics">
      <div><small>会话文件</small><b>{{fmt(p.sessions)}}</b></div>
      <div><small>近 5 分钟活跃</small><b>{{fmt(p.active)}}</b></div>
      <div><small>今日 Token</small><b :title="fmt(p.today)">{{p.calls?short(p.today):'—'}}</b></div>
      <div><small>累计 Token</small><b :title="fmt(p.total)">{{p.calls?short(p.total):'—'}}</b></div>
    </div>
    <p v-if="!p.healthy||p.errors||p.unreadable||(!p.sessions&&p.ready)" class="envNote">{{p.unavailable?'索引正被占用或不可读。检查写入权限，关闭重复的服务后重启。':!p.healthy?'未找到可读日志。确认目录权限或使用该环境进行一次本地对话。':p.errors||p.unreadable?'部分记录不可读，请在会话监控中查看详情。':'还没有本地日志。完成登录并开始一次会话后会自动采集。'}}</p>
    <div class="envBottom"><span :class="{warning:!p.healthy}"><i></i>{{p.healthy?(p.ready?'采集正常':'正在索引'):'采集异常'}}</span>
      <small v-if="checked[p.id]&&!hidden">{{checked[p.id]==='connected'?'上次检查已登录':'未确认登录'}}</small>
      <button class="ghost" :disabled="hidden" @click="open('cli',p)"><Terminal/>账号与终端</button>
      <button class="link" @click="emit('selected',p.id)">{{p.id===profile?'查看会话':'切换查看'}}<ArrowUpRight/></button>
    </div>
   </article>
  </div>
  <aside class="card">
   <h2><ShieldCheck/>使用多个账号</h2>
   <ol>
     <li><strong>给账号一个独立目录</strong><p>已有独立的 CODEX_HOME 就连接目录。新建环境会生成空目录，不会复制当前账号的登录信息、Skills 或配置。</p></li>
     <li><strong>在官方 CLI 完成登录</strong><p>点击「账号与终端」，按浏览器提示选择对应账号。登录由 Codex 处理，Insight 只显示核对状态。</p></li>
     <li><strong>分开工作，集中查看</strong><p>每个环境可以独立打开 CLI。右上角切换当前分析范围，工作台可汇总展示。切换查看不会改变桌面应用的登录。</p></li>
   </ol>
   <div class="cliInfo"><Terminal/><div><b>{{meta.interactive?'本机可启动 Codex CLI':meta.cli?'可检查 CLI 登录状态':'未检测到 Codex CLI'}}</b>
    <p>{{meta.interactive?'请仅连接可信的本地环境，CLI 会加载对应配置。':'可在已安装 CLI 的终端中使用复制命令。支持通过 INSIGHT_CODEX 指定程序路径。'}}</p></div>
   </div>
  </aside>
 </div>
 <div v-if="mode" class="overlay envOverlay" @click.self="!busy&&open('')" @keydown.esc="!busy&&open('')">
  <form class="card envDialog" @submit.prevent="submit" role="dialog" aria-modal="true" :aria-label="titles[mode]">
    <div class="between"><h2>{{titles[mode]}}</h2><button type="button" class="icon" title="关闭" :disabled="busy" @click="open('')"><X/></button></div>
    <template v-if="mode==='cli'&&picked">
      <p>{{picked.name}} · {{picked.home}}</p>
      <div class="envActions"><button v-for="(label,a) in labels" :key="a" :class="{active:a===action}" :disabled="busy" type="button" @click="action=a">{{label}}</button></div>
      <label v-if="action==='open'">工作目录（可选）<input v-model="cwd" maxlength="4096" placeholder="本机项目绝对路径，留空使用用户主目录"></label>
      <p>{{action==='login'?'将在该环境运行 codex login。登录前请核对浏览器所选的账号，已有登录可能发生变化。':action==='open'?'启动当前环境的交互式 CLI，不会自动提交任务。':'运行 codex login status，仅报告是否确认登录。'}}</p>
      <details :open="!meta.interactive"><summary>在 {{meta.windows?'PowerShell':'终端'}} 中手动执行</summary><code>{{snippet||'无法安全生成此路径的命令。'}}</code>
       <button type="button" class="link" @click="copy" :disabled="!snippet"><Copy/>{{copied?'已复制':'复制命令'}}</button></details>
    </template>
    <p v-else-if="mode==='remove'">确定从 Insight 断开「{{picked?.name}}」？仅移除连接。会话、登录、已打开的 CLI 和本机索引都会保留。如需删除全文索引，请先在历史搜索中关闭该环境的索引。断开后可重新连接原目录再删除。</p>
    <template v-else>
      <label>环境别名<input maxlength="36" required v-model.trim="name" placeholder="例如，个人开发" autocomplete="off"></label>
      <label v-if="mode==='attach'">Codex 根目录<input maxlength="4096" required v-model="home" :placeholder="meta.windows?'例如 D:/Codex/work':'例如 /home/me/.codex-work'" autocomplete="off"></label>
      <p v-if="mode==='attach'">填写已有 sessions 或 archived_sessions 的目录。请勿填写业务项目路径、账号密码或令牌。</p>
      <p v-else-if="mode==='create'">将在本机的独立环境目录创建空的 CODEX_HOME。创建后，请在「账号与终端」中登录对应账号。</p>
      <p v-else>别名只在 Insight 中显示，不改变 Codex 的账号或配置。</p>
    </template>
    <p class="error" role="alert" v-if="error">{{error}}</p><p class="success" role="status" v-if="done">{{done}}</p>
    <div class="envFooter"><button type="button" class="ghost" @click="open('')" :disabled="busy">{{mode==='cli'?'关闭':'取消'}}</button>
     <button type="submit" class="solid" :disabled="busy" v-if="mode!=='cli'||(action==='status'?meta.cli:meta.interactive)">{{busy?'正在处理…':mode==='cli'?labels[action]:mode==='remove'?'确认移除':mode==='rename'?'保存':mode==='create'?'创建环境':'连接环境'}}<ArrowRight/></button>
    </div>
  </form>
 </div>
</section>
</template>
<style scoped src="./environments.css"></style>
