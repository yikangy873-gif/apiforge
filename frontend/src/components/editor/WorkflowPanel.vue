<script setup lang="ts">
import { computed, reactive, toRaw } from 'vue'
import type { SqlAsset, WorkflowConfig, WorkflowStep } from '../../types'
import { moveStep } from '../../flowConfig'
import CodeEditor from '../CodeEditor.vue'
import JsonConfigEditor from './JsonConfigEditor.vue'
import BindingPanel from './BindingPanel.vue'
import FlowParams from './FlowParams.vue'
const props=defineProps<{modelValue:WorkflowConfig;assets:SqlAsset[];method:string}>()
const emit=defineEmits<{'update:modelValue':[value:WorkflowConfig];invalid:[messages:string[]];promote:[index:number]}>()
const steps=computed(()=>props.modelValue.steps)
const problems=reactive<Record<string,string>>({})
let nextKey=0
const keys=new WeakMap<WorkflowStep,string>()
function stepKey(step:WorkflowStep):string {const raw=toRaw(step);let key=keys.get(raw);if(!key){key='step'+(++nextKey);keys.set(raw,key)}return key}
function invalid(key:string,error:string){problems[key]=error;emit('invalid',Object.values(problems).filter(Boolean))}
function update(next:WorkflowStep[]){emit('update:modelValue',{...props.modelValue,steps:next})}
function patch(index:number,fields:Partial<WorkflowStep>){update(steps.value.map((step,i)=>{if(i!==index)return step;const next={...step,...fields};keys.set(next,stepKey(step));return next}))}
function add(type:'sql'|'assert'){
 let n=steps.value.length+1;while(steps.value.some(s=>s.name===`step${n}`))n++
 update([...steps.value,type==='sql'?{name:`step${n}`,type,sql:'SELECT 1 AS value',params:[],bindings:{},output:'many'}:{name:`step${n}`,type,condition:{op:'eq',left:{literal:1},right:{literal:1}},errorCode:'ASSERT_FAILED',errorMessage:'业务条件未满足'}])
}
function duplicate(index:number){const copy=JSON.parse(JSON.stringify(steps.value[index])) as WorkflowStep;let name=copy.name+'_copy';while(steps.value.some(s=>s.name===name))name+='_copy';copy.name=name;const next=steps.value.slice();next.splice(index+1,0,copy);update(next)}
function remove(index:number){const prefix=stepKey(steps.value[index]!)+'/';for(const key of Object.keys(problems))if(key.startsWith(prefix))delete problems[key];emit('invalid',Object.values(problems).filter(Boolean));update(steps.value.filter((_,i)=>i!==index))}
function assetFor(step:WorkflowStep){return props.assets.find(a=>a.code===step.sqlAssetCode)}
function selectAsset(index:number,code:string){const asset=props.assets.find(a=>a.code===code);patch(index,{sqlAssetCode:code||undefined,sqlRevision:asset?.latestRevision})}
function paramsFor(step:WorkflowStep){return step.sqlAssetCode?assetFor(step)?.revisions.find(r=>r.revision===step.sqlRevision)?.params??[]:step.params??[]}
</script>
<template><div class="flow-editor"><div class="flow-head"><div><h2>流程步骤</h2><p>按顺序在同一数据库事务中执行。任一步失败，整个流程回滚。</p></div><div class="actions"><button class="btn line" :disabled="steps.length>=20" @click="add('sql')">＋SQL 步骤</button><button class="btn line" :disabled="steps.length>=20" @click="add('assert')">＋业务断言</button></div></div>
<label class="headers">允许读取的请求头（逗号分隔）<input :value="(modelValue.allowedHeaders??[]).join(', ')" placeholder="x-tenant-id, x-trace-id" @change="emit('update:modelValue',{...modelValue,allowedHeaders:($event.target as HTMLInputElement).value.split(',').map(s=>s.trim().toLowerCase()).filter(Boolean)})" /></label>
<article v-for="(step,index) in steps" :key="stepKey(step)" class="step-card"><div class="step-heading"><span class="step-number">{{ index+1 }}</span><input :value="step.name" aria-label="步骤名称" @change="patch(index,{name:($event.target as HTMLInputElement).value})" /><span class="kind">{{ step.type==='assert'?'业务断言':'SQL' }}</span><div class="actions"><button :disabled="index===0" aria-label="上移步骤" @click="update(moveStep(steps,index,-1))">↑</button><button :disabled="index===steps.length-1" aria-label="下移步骤" @click="update(moveStep(steps,index,1))">↓</button><button :disabled="steps.length>=20" @click="duplicate(index)">复制</button><button @click="remove(index)">删除</button></div></div>
<template v-if="step.type==='sql'"><div class="step-options"><label>SQL 来源<select :value="step.sqlAssetCode??''" @change="selectAsset(index,($event.target as HTMLSelectElement).value)"><option value="">独立 SQL</option><option v-for="asset in assets" :key="asset.id" :value="asset.code">{{ asset.name }} · {{ asset.code }}</option></select></label><label v-if="step.sqlAssetCode">固定版本<select :value="step.sqlRevision" @change="patch(index,{sqlRevision:Number(($event.target as HTMLSelectElement).value)})"><option v-for="r in assetFor(step)?.revisions??[]" :key="r.revision" :value="r.revision">v{{ r.revision }}</option></select></label><label>结果<select :value="step.output??'many'" @change="patch(index,{output:($event.target as HTMLSelectElement).value as WorkflowStep['output']})"><option value="many">many · 数组</option><option value="one">one · 单对象（最多一行）</option><option value="none">none · 不保留行</option></select></label></div>
<CodeEditor label="步骤 SQL" v-if="!step.sqlAssetCode" :model-value="step.sql??''" @update:model-value="patch(index,{sql:$event})" />
<pre v-else class="asset-sql">{{ assetFor(step)?.revisions.find(r=>r.revision===step.sqlRevision)?.sql || '引用版本未加载，请重新选择' }}</pre>
<button v-if="!step.sqlAssetCode" class="btn ghost btn-sm" @click="emit('promote',index)">将此步骤存入 SQL 库</button><FlowParams v-if="!step.sqlAssetCode" :model-value="step.params??[]" @update:model-value="patch(index,{params:$event})" @invalid="invalid(stepKey(step)+'/params',$event)" />
<BindingPanel :model-value="step.bindings??{}" :params="paramsFor(step)" :previous-steps="steps.slice(0,index).map(s=>s.name)" :method="method" @update:model-value="patch(index,{bindings:$event})" @invalid="invalid(stepKey(step)+'/bindings',$event)" />
<details><summary>条件执行（可选）</summary><JsonConfigEditor :model-value="step.condition" label="执行条件" optional @update:model-value="patch(index,{condition:$event})" @invalid="invalid(stepKey(step)+'/condition',$event)" /><p class="hint">条件不满足时跳过。示例：{"op":"exists","value":{"ref":"/request/body/id"}}</p></details></template>
<template v-else><JsonConfigEditor :model-value="step.condition" label="断言条件" @update:model-value="patch(index,{condition:$event})" @invalid="invalid(stepKey(step)+'/condition',$event)" /><p class="hint">支持 eq / ne / gt / gte / lt / lte / exists / notNull / and / or。</p><div class="step-options"><label>错误码<input :value="step.errorCode" @input="patch(index,{errorCode:($event.target as HTMLInputElement).value})" /></label><label>错误消息<input :value="step.errorMessage" @input="patch(index,{errorMessage:($event.target as HTMLInputElement).value})" /></label></div></template>
</article><p v-if="!steps.length" class="hint">添加第一个 SQL 步骤开始编排。</p></div></template>
<style scoped>.flow-head,.step-heading,.actions{display:flex;align-items:center;gap:10px}.flow-head{justify-content:space-between;flex-wrap:wrap;margin-bottom:16px}.flow-head h2{font-size:16px;margin:0}.flow-head p,.hint{font-size:12px;color:#8090a4;line-height:1.7}.step-card{border:1px solid #dfe6ef;border-radius:8px;padding:18px;margin-top:16px;background:#fbfcfe}.step-heading{margin-bottom:14px}.step-heading>input{width:190px}.step-heading>.actions{margin-left:auto}.step-heading button{border:1px solid #dce5ef;background:white;border-radius:4px;padding:5px 9px;color:#657996;cursor:pointer}.step-heading button:disabled{opacity:.4}.step-number{border-radius:50%;background:#e8f0ff;color:#3973ce;padding:5px 10px;font-size:12px}.kind{font-size:11px;color:#7a8da6}.step-options{display:flex;gap:16px;margin:12px 0;flex-wrap:wrap}.step-options label,.headers{display:flex;flex-direction:column;gap:7px;font-size:12px;color:#65758b}.headers input{max-width:540px}.asset-sql{background:#eff3f8;padding:12px;white-space:pre-wrap;font-size:12px}summary{font-size:12px;color:#51739e;cursor:pointer;margin-top:15px}</style>
