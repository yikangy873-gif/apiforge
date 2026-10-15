<script setup lang="ts">
import { computed } from 'vue'

const props = withDefaults(
  defineProps<{
    status: string | boolean
    type?: 'test' | 'enabled' | 'task' | 'general'
    text?: string
  }>(),
  {
    type: 'general',
    text: undefined
  }
)

const badgeInfo = computed(() => {
  if (props.type === 'test') {
    switch (props.status) {
      case 'passed':
        return { variant: 'badge-success', text: props.text || '测试通过' }
      case 'failed':
        return { variant: 'badge-danger', text: props.text || '测试失败' }
      case 'testing':
        return { variant: 'badge-warning', text: props.text || '测试中...' }
      case 'untested':
      default:
        return { variant: 'badge-default', text: props.text || '待测试' }
    }
  }

  if (props.type === 'enabled') {
    return props.status
      ? { variant: 'badge-success', text: props.text || '已启用' }
      : { variant: 'badge-default', text: props.text || '未启用' }
  }

  if (props.type === 'task') {
    switch (props.status) {
      case 'ready':
        return { variant: 'badge-success', text: props.text || '已完成' }
      case 'generating':
        return { variant: 'badge-primary', text: props.text || '生成中' }
      case 'validating':
        return { variant: 'badge-primary', text: props.text || '校验中' }
      case 'understanding':
        return { variant: 'badge-primary', text: props.text || '分析中' }
      case 'preparing_context':
        return { variant: 'badge-primary', text: props.text || '准备上下文' }
      case 'queued':
        return { variant: 'badge-warning', text: props.text || '排队中' }
      case 'needs_clarification':
        return { variant: 'badge-warning', text: props.text || '待澄清' }
      case 'failed':
        return { variant: 'badge-danger', text: props.text || '失败' }
      case 'cancelled':
        return { variant: 'badge-default', text: props.text || '已取消' }
      case 'timed_out':
        return { variant: 'badge-danger', text: props.text || '已超时' }
      case 'interrupted':
        return { variant: 'badge-danger', text: props.text || '已中断' }
      default:
        return { variant: 'badge-default', text: props.text || String(props.status) }
    }
  }

  return { variant: 'badge-default', text: props.text || String(props.status) }
})
</script>

<template>
  <span :class="['badge', badgeInfo.variant]">
    <span class="badge-dot" />
    <span>{{ badgeInfo.text }}</span>
  </span>
</template>
