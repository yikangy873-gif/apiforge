<script setup lang="ts">
defineProps<{
  title: string
  description?: string
  actionText?: string
}>()

const emit = defineEmits<{
  (e: 'action'): void
}>()
</script>

<template>
  <div class="empty-state">
    <div class="empty-icon">📂</div>
    <h4 class="empty-title">{{ title }}</h4>
    <p v-if="description" class="empty-desc">{{ description }}</p>
    <div v-if="actionText" class="empty-action">
      <button type="button" class="btn btn-primary" @click="emit('action')">
        {{ actionText }}
      </button>
    </div>
  </div>
</template>

<style scoped>
.empty-state {
  text-align: center;
  padding: 3rem 1.5rem;
  background-color: #ffffff;
  border: 1px dashed var(--color-border);
  border-radius: var(--radius-lg);
}

.empty-icon {
  font-size: 2.5rem;
  margin-bottom: 0.75rem;
}

.empty-title {
  font-size: 1rem;
  font-weight: 600;
  color: var(--color-text-main);
  margin-bottom: 0.375rem;
}

.empty-desc {
  font-size: 0.875rem;
  color: var(--color-text-muted);
  max-width: 400px;
  margin: 0 auto 1.25rem;
  line-height: 1.4;
}

.empty-action {
  margin-top: 1rem;
}
</style>
