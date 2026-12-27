// The API already deduplicates usage by response ID. Group only the visible
// sessions here, without folding a parent's usage into any one child.
export const isBackground = s => s.kind==='agent'||s.kind==='review'

function node(id, session, reason='') {
  return {id, session, reason, parent:null, children:[], group:null}
}

function order(a,b){
  return (a.session?.created||0)-(b.session?.created||0)||a.id.localeCompare(b.id)
}

// A corrupt chain might be self-referential. Drop exactly one edge in each
// loop, always the same edge even if the live overview changes sort order.
function cutCycles(nodes){
  const done=new Set()
  for(const start of nodes){
    if(done.has(start))continue
    const path=new Set()
    let n=start
    while(n&&!done.has(n)){
      if(path.has(n)){
        let cut=n
        for(let p=n.parent;p!==n;p=p.parent)if(p.id<cut.id)cut=p
        cut.parent=null
        cut.reason='cycle'
        break
      }
      path.add(n)
      n=n.parent
    }
    for(const p of path)done.add(p)
  }
}

function describe(root){
  const g={root,nodes:[],plot:[],width:0,depth:0,updated:0,background:0,
    indexed:0,withUsage:0,messages:0,compactions:0,total:0}
  const stack=[root]
  while(stack.length){
    const n=stack.pop()
    n.group=g
    n.level=n.parent?n.parent.level+1:0
    g.depth=Math.max(n.level,g.depth)
    g.plot.push(n)
    for(let i=n.children.length-1;i>=0;i--)stack.push(n.children[i])
    if(!n.children.length)n.column=g.width++
    const s=n.session
    if(!s)continue // A common absent parent is just a visual anchor.
    g.nodes.push(n)
    n.number=g.nodes.length
    if(isBackground(s))g.background++
    g.updated=Math.max(g.updated,s.updated||0)
    if(s.indexed!==false){
      g.indexed++
      g.messages+=s.messages||0
      g.compactions+=s.compactions||0
    }
    if(s.calls>0){
      g.withUsage++
      g.total+=s.total||0
    }
  }
  // Postorder layout without recursion, even for a very long linear history.
  for(let i=g.plot.length-1;i>=0;i--){
    const n=g.plot[i], cs=n.children
    if(cs.length)n.column=(cs[0].column+cs.at(-1).column)/2
  }
  g.layers=g.depth+(root.session?1:0)
  return g
}

export function buildForest(sessions,includeBackground=false){
  const all=new Map(sessions.filter(s=>s?.id).map(s=>[s.id,s]))
  const nodes=new Map()
  let background=0
  for(const s of all.values()){
    if(isBackground(s)){
      background++
      if(!includeBackground)continue
    }
    nodes.set(s.id,node(s.id,s))
  }
  for(const n of nodes.values()){
    const parent=n.session?.parent
    if(!parent)continue
    if(!nodes.has(parent))nodes.set(parent,node(parent,null,all.has(parent)?'filtered':'missing'))
    n.parent=nodes.get(parent)
  }
  cutCycles(nodes.values())
  const roots=[]
  for(const n of nodes.values()){
    if(n.parent)n.parent.children.push(n)
    else roots.push(n)
  }
  for(const n of nodes.values())n.children.sort(order)
  const groups=roots.map(describe)
  groups.sort((a,b)=>b.nodes.length-a.nodes.length||b.updated-a.updated||order(a.root,b.root))
  return {groups,nodes,background}
}

export function searchGroups(groups,query,hidden,scope){
  const term=query.trim().toLowerCase()
  const out=[]
  for(const group of groups){
    if(scope==='linked'&&group.nodes.length<2)continue
    if(scope==='single'&&(group.nodes.length!==1||group.root.reason))continue
    if(scope==='broken'&&!group.root.reason)continue
    const matches=term?group.nodes.filter(({session:s})=>
      [s.id,s.model,hidden?'':s.title,hidden?'':s.project]
        .some(v=>v?.toLowerCase().includes(term))):group.nodes
    if(matches.length)out.push({group,matches})
  }
  return out
}
