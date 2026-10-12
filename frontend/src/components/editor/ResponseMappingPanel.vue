<script setup lang="ts">
import { ref } from 'vue'
import JsonConfigEditor from './JsonConfigEditor.vue'
const props=defineProps<{modelValue:unknown;steps:string[]}>()
const emit=defineEmits<{'update:modelValue':[value:unknown];invalid:[message:string]}>()
const field=ref('data'),step=ref('')
function add(){if(!field.value.trim()||!step.value)return;const base=props.modelValue&&typeof props.modelValue==='object'&&!Array.isArray(props.modelValue)?props.modelValue:{};emit('update:modelValue',{...base,[field.value]:{ref:`/steps/${step.value}/data`}})}
</script>
<template><div class="mapping"><h2>响应映射</h2><p>将多个步骤结果组合成对象或数组。映射成功后才提交正式事务。</p><div class="builder"><input v-model="field" placeholder="响应字段" aria-label="响应字段" /><span>←</span><select v-model="step" aria-label="结果步骤"><option value="">选择步骤结果</option><option v-for="name in steps" :key="name">{{ name }}</option></select><button class="btn line" :disabled="!step||!field.trim()" @click="add">添加字段</button></div><JsonConfigEditor :model-value="modelValue" label="映射结构" :rows="7" @update:model-value="emit('update:modelValue',$event)" @invalid="emit('invalid',$event)" /><p>路径 {"ref":"/steps/customer/data"}；常量 {"literal":"成功"}。可嵌套对象、数组；缺失路径可加 default。测试结果中查看真实预览。</p></div></template>
<style scoped>h2{font-size:15px;margin-top:0}p{font-size:12px;color:#8290a3;line-height:1.7}.builder{display:flex;gap:10px;align-items:center;margin:14px 0;flex-wrap:wrap}.builder input{width:180px}</style>
