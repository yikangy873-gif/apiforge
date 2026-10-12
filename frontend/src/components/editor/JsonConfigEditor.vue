<script setup lang="ts">
import { ref, watch } from 'vue'
const props = withDefaults(defineProps<{ modelValue: unknown; label: string; rows?: number; optional?: boolean; objectOnly?: boolean; stringValues?: boolean }>(), { rows: 4 })
const emit = defineEmits<{ 'update:modelValue': [value: unknown]; invalid: [message: string] }>()
const raw = ref(''), error = ref('')
watch(() => props.modelValue, value => { const next = value === undefined ? '' : JSON.stringify(value, null, 2); try { if (JSON.stringify(JSON.parse(raw.value)) === JSON.stringify(value)) return } catch { /* fresh external value */ } raw.value = next; error.value = ''; emit('invalid', '') }, { immediate:true, deep:true })
function change() {
  try { const parsed: unknown = !raw.value.trim() && props.optional ? undefined : JSON.parse(raw.value); if(props.objectOnly && (!parsed||typeof parsed!=='object'||Array.isArray(parsed)))throw new Error();if(props.stringValues&&Object.values(parsed as Record<string,unknown>).some(v=>typeof v!=='string'))throw new Error();error.value=''; emit('invalid',''); emit('update:modelValue', parsed) }
  catch { error.value=`${props.label}须为有效${props.objectOnly?'对象':''} JSON${props.stringValues?'，所有值须为字符串':''}`; emit('invalid',error.value) }
}
</script>
<template><label class="json-field">{{ label }}<textarea v-model="raw" :rows="rows" spellcheck="false" @input="change" /><span v-if="error" class="badbox">{{ error }}</span></label></template>
<style scoped>.json-field{display:flex;flex-direction:column;gap:7px;font-size:12px;color:#64758c}.json-field textarea{font:12px/1.6 ui-monospace,monospace;width:100%;min-height:76px;border:1px solid #dce4ee;border-radius:6px;padding:10px;box-sizing:border-box}</style>
