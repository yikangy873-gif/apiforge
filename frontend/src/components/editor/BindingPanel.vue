<script setup lang="ts">
import type { ParamRow } from '../../types'
import JsonConfigEditor from './JsonConfigEditor.vue'
const props=defineProps<{modelValue:Record<string,unknown>;params:ParamRow[];previousSteps:string[];method:string}>()
const emit=defineEmits<{'update:modelValue':[value:Record<string,unknown>];invalid:[message:string]}>()
function advanced(value:unknown){if(!value||typeof value!=='object'||Array.isArray(value)){emit('invalid','参数映射必须是对象');return}emit('invalid','');emit('update:modelValue',value as Record<string,unknown>)}
function refOf(name:string):string {const v=props.modelValue[name];return v && typeof v==='object' && 'ref' in v?String(v.ref):''}
function set(name:string,value:string){const next={...props.modelValue};if(value.trim())next[name]={ref:value};else delete next[name];emit('update:modelValue',next)}
</script>
<template><div class="bindings"><strong>参数取值</strong><p>可引用请求嵌套字段、白名单请求头、上下文或之前的步骤结果。路径使用 JSON Pointer。</p><label v-for="param in params" :key="param.name"><code>:{{ param.name }}</code><input :value="refOf(param.name)" :placeholder="`/request/${method==='GET'?'query':'body'}/${param.name}`" @change="set(param.name,($event.target as HTMLInputElement).value)" /></label><p v-if="previousSteps.length">可用步骤：{{ previousSteps.map(s=>`/steps/${s}/data`).join('、') }}</p><details><summary>高级绑定：常量、默认值和对象</summary><JsonConfigEditor :model-value="modelValue" label="参数映射" @update:model-value="advanced" @invalid="emit('invalid',$event)" /><p>常量 {"literal":值}；路径 {"ref":"/request/body/customer/id","default":0}。明确的 null 不使用默认值。</p></details></div></template>
<style scoped>.bindings{font-size:12px;margin-top:14px}.bindings p{color:#8490a1;line-height:1.6}.bindings label{display:flex;gap:12px;align-items:center;margin:8px 0}.bindings code{min-width:100px}.bindings input{flex:1;min-width:0}.bindings summary{cursor:pointer;color:#51739e;margin:12px 0}</style>
