<script setup>
import {ref, onMounted,onBeforeUnmount,watch} from 'vue'
import {init,use,graphic} from 'echarts/core'
import {CanvasRenderer} from 'echarts/renderers'
import {LineChart,BarChart} from 'echarts/charts'
import {GridComponent,TooltipComponent} from 'echarts/components'
import {short,fmt} from './useMonitor'
use([CanvasRenderer,LineChart,BarChart,GridComponent,TooltipComponent])
const props=defineProps({data:Array,labels:Array,color:String,small:Boolean,fixed:Boolean,dark:Boolean,bars:Boolean})
const box=ref(null)
let chart,obs
function paint(){
  if(!chart)return
  const color=props.color||'#7455ed',grid=props.dark?'#343649':'#ecedf3',fg=props.dark?'#afb2c5':'#81889d'
  const fill=new graphic.LinearGradient(0,0,0,1,[{offset:0,color:color+'43'},{offset:1,color:color+'02'}])
  const max=Math.max(...props.data,1)
  chart.setOption({
    animation:false,grid:props.small?{top:6,left:2,right:2,bottom:1}:{left:48,top:14,bottom:26,right:16},
    tooltip:{trigger:'axis',confine:true,renderMode:'richText',backgroundColor:props.dark?'#26283c':'#fff',
      borderColor:grid,textStyle:{fontSize:12,color:props.dark?'#fff':'#20253c'},
      formatter:params=>{const p=params[0];return p? p.axisValue+'   '+(props.fixed?p.value.toFixed(1)+'%':fmt(p.value)):''}},
    xAxis:{type:'category',data:props.labels,show:!props.small,boundaryGap:props.bars,
      axisLine:{show:false},axisTick:{show:false},axisLabel:{hideOverlap:true,color:fg,fontSize:11,interval:Math.max(0,Math.ceil(props.labels.length/5)-1)}},
    yAxis:{type:'value',show:!props.small,max:props.fixed?Math.max(100,Math.ceil(max/25)*25):undefined,min:0,
      splitNumber:4,axisLabel:{color:fg,fontSize:11,formatter:v=>props.fixed?v+'%':short(v)},splitLine:{lineStyle:{color:grid,type:'dashed'}}},
    series:[{type:props.bars?'bar':'line',data:props.data,showSymbol:props.data.length===1,smooth:props.small?0.27:false,
      symbol:'circle',symbolSize:6,barMaxWidth:33,lineStyle:{width:props.small?1.8:2.4,color:color},
      areaStyle:{color:fill},itemStyle:{color:color,borderRadius:[4,4,0,0]}}]
  },true)
}
onMounted(()=>{
  chart=init(box.value)
  obs=new ResizeObserver(()=>chart?.resize())
  obs.observe(box.value)
  paint()
})
watch(()=>[props.data,props.labels,props.color,props.dark],paint)
onBeforeUnmount(()=>{obs?.disconnect();chart?.dispose();chart=null})
</script>
<template><div ref="box" :class="small?'spark':'chart'" role="img"></div></template>
