<script setup lang="ts">
defineProps<{ name: string; size?: number }>()
const paths: Record<string, string> = {
  app: 'M8 4H5a1 1 0 0 0-1 1v14a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1V5a1 1 0 0 0-1-1h-3M9 3h6v4H9zM8 12h8M8 16h5',
  database: 'M20 5c0 2-3.6 3-8 3S4 7 4 5s3.6-3 8-3 8 1 8 3ZM4 5v14c0 2 3.6 3 8 3s8-1 8-3V5M4 12c0 2 3.6 3 8 3s8-1 8-3',
  back: 'M19 12H5m6-6-6 6 6 6',
  chevron: 'm8 10 4 4 4-4',
  play: 'm8 4 12 8-12 8V4Z',
  save: 'M5 3h12l4 4v14H3V3h2Zm2 0v7h10V3M7 21v-7h10v7',
  publish: 'M12 16V3m-5 5 5-5 5 5M4 14v6h16v-6',
  plus: 'M12 5v14M5 12h14',
  sync: 'M20 7v5h-5M4 17v-5h5M6 6a8 8 0 0 1 13 3M5 15a8 8 0 0 0 13 3',
  code: 'm8 6-6 6 6 6m8-12 6 6-6 6m-3-14-2 16',
  expand: 'M8 3H3v5m13-5h5v5M3 16v5h5m13-5v5h-5',
  close: 'm6 6 12 12M6 18 18 6',
  help: 'M9 9a3 3 0 1 1 5 2c-2 1-2 2-2 3m0 3h.01M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0Z',
  settings: 'm9 3 1-1h4l1 3 3 1 3 2-1 3v3l1 3-3 2-3 1-1 2h-4l-1-2-3-1-3-2 1-3v-3L3 8l3-2 3-1V3Zm7 9a4 4 0 1 1-8 0 4 4 0 0 1 8 0Z',
  clock: 'M12 6v6l4 2M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0Z',
  check: 'm5 12 4 4L19 6',
  copy: 'M8 8h13v13H8V8ZM16 8V3H3v13h5',
  trash: 'M3 6h18M9 6V3h6v3M5 6l1 15h12l1-15M10 10v7m4-7v7',
  edit: 'm15 4 5 5M4 20l5-1L21 7l-5-5L4 14v6Z',
  light: 'M9 18h6m-5 3h4M8 14a6 6 0 1 1 8 0l-1 3H9l-1-3Z',
  book: 'M12 5v16M12 5C8 2 4 3 2 4v15c4-2 7-1 10 2 3-3 6-4 10-2V4c-2-1-6-2-10 1Z',
}
</script>

<template>
  <svg :width="size || 16" :height="size || 16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true" class="ui-icon">
    <path :d="paths[name] || paths.code" />
  </svg>
</template>

<style scoped>
.ui-icon { flex-shrink: 0; vertical-align: middle; }
</style>
