<script setup lang="ts">
import { ref, computed } from 'vue'
import { useRoute } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import AppHeader from '@/components/layout/AppHeader.vue'
import AppSidebar from '@/components/layout/AppSidebar.vue'

const route = useRoute()
const authStore = useAuthStore()

const sidebarOpen = ref(false)

const isLoginPage = computed(() => {
  return route.path === '/login' || !authStore.isAuthenticated.value
})

function toggleSidebar() {
  sidebarOpen.value = !sidebarOpen.value
}

function closeSidebar() {
  sidebarOpen.value = false
}
</script>

<template>
  <div v-if="isLoginPage" class="auth-wrapper">
    <RouterView />
  </div>

  <div v-else class="app-layout">
    <AppHeader
      :sidebar-open="sidebarOpen"
      @toggle-sidebar="toggleSidebar"
    />

    <div class="layout-body">
      <!-- Backdrop for mobile sidebar -->
      <div
        v-if="sidebarOpen"
        class="sidebar-mobile-backdrop"
        @click="closeSidebar"
      />

      <AppSidebar
        :open="sidebarOpen"
        @close="closeSidebar"
      />

      <main class="app-main">
        <RouterView />
      </main>
    </div>
  </div>
</template>

<style scoped>
.auth-wrapper {
  min-height: 100vh;
}

.app-layout {
  min-height: 100vh;
  display: flex;
  flex-direction: column;
}

.layout-body {
  flex: 1;
  display: flex;
  position: relative;
  min-height: calc(100vh - 56px);
  min-width: 0;
}

.app-main {
  flex: 1;
  overflow-y: auto;
  min-width: 0;
  background-color: var(--color-bg-app);
}

.sidebar-mobile-backdrop {
  display: none;
}

@media (max-width: 768px) {
  .sidebar-mobile-backdrop {
    display: block;
    position: fixed;
    top: 56px;
    bottom: 0;
    left: 0;
    right: 0;
    background-color: rgba(15, 23, 42, 0.4);
    z-index: 90;
  }
}
</style>
