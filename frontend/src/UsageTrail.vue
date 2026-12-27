<script setup>
import {ref,watch,onMounted,onBeforeUnmount} from 'vue'
import {init,use} from 'echarts/core'
import {CanvasRenderer} from 'echarts/renderers'
import {BarChart,LineChart} from 'echarts/charts'
import {GridComponent,TooltipComponent} from 'echarts/components'
import {fmt,stamp,short} from './useMonitor'
import {share,pct} from './turnInsights'

use([CanvasRenderer,BarChart,LineChart,GridComponent,TooltipComponent])
const props=defineProps({rows:Array,dark:Boolean,relative:Boolean})
const canvas=ref(null)
let graph,resize
function draw(){
  if(!graph)return
  const axis=props.dark?'#b4bbd1':'#5e667d',rule=props.dark?'#34384e':'#ecedf5'
  const rows=props.rows
  const data=rows.map(t=>props.relative?share(t.used,t.window):t.used>=0?t.used:null)
  const max=Math.max(...data,0)
  const packs=rows.map(t=>t.compactions||0)
  const hasPacks=packs.some(n=>n>0)
  graph.setOption({
    animation:false,
    grid:{top:15,left:53,right:hasPacks?35:21,bottom:30},
    tooltip:{trigger:'axis',confine:true,renderMode:'richText',backgroundColor:props.dark?'#1b1f2e':'#fff',borderColor:rule,
      textStyle:{color:axis,fontSize:12},formatter:params=>{
        const t=rows[params[0]?.dataIndex]
        if(!t)return ''
        return [stamp(t.ts),'轮末占用　'+pct(share(t.used,t.window)),'用量 / 窗口　'+fmt(t.used)+' / '+(t.window>0?fmt(t.window):'—'),'压缩　'+fmt(t.compactions)+' 次'].join('\n')
      }},
    xAxis:{type:'category',data:rows.map((_,i)=>i),axisLine:{show:false},axisTick:{show:false},
      axisLabel:{color:axis,fontSize:11,hideOverlap:true,interval:Math.max(0,Math.ceil(rows.length/5)-1),formatter:n=>stamp(rows[Number(n)].ts).slice(5,16).replace(' ','\n')}},
    yAxis:[
      {type:'value',min:0,max:props.relative?Math.max(100,Math.ceil(max/25)*25):undefined,splitNumber:4,
        splitLine:{lineStyle:{color:rule,type:'dashed'}},axisLabel:{color:axis,fontSize:11,formatter:n=>props.relative?n+'%':short(n)}},
      {type:'value',min:0,minInterval:1,splitNumber:3,show:hasPacks,axisLabel:{color:axis,fontSize:11},splitLine:{show:false}}
    ],
    series:[
      {type:'line',data,symbol:'circle',showSymbol:true,symbolSize:rows.length>30?3:6,
        itemStyle:{color:props.dark?'#ae9bff':'#7455ed'},lineStyle:{width:2.2}},
      {type:'bar',yAxisIndex:1,data:packs,itemStyle:{color:'#e69a47',opacity:.55,borderRadius:[3,3,0,0]},barMaxWidth:16}
    ]
  },true)
}
onMounted(()=>{
  graph=init(canvas.value)
  resize=new ResizeObserver(()=>graph?.resize())
  resize.observe(canvas.value)
  draw()
})
watch(()=>[props.rows,props.dark,props.relative],draw)
onBeforeUnmount(()=>{resize?.disconnect();graph?.dispose();graph=null})
</script>
<template><div class="trail" ref="canvas" role="img" aria-label="按轮次查看上下文采样和压缩次数"></div></template>
<style scoped>.trail{height:245px;min-width:0;width:100%}</style>
