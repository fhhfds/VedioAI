<script setup lang="ts">
import { useThemeStore } from '@/stores/theme'

const themeStore = useThemeStore()
</script>

<template>
  <div class="auth-layout">
    <div class="auth-topbar">
      <button
        class="auth-theme-btn"
        type="button"
        :title="themeStore.theme === 'dark' ? '切换为日间纸感' : '切换为暗房模式'"
        @click="themeStore.toggle()"
      >
        <svg
          v-if="themeStore.theme === 'dark'"
          width="14"
          height="14"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          stroke-width="2"
          aria-hidden="true"
        >
          <path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z" />
        </svg>
        <svg
          v-else
          width="14"
          height="14"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          stroke-width="2"
          aria-hidden="true"
        >
          <circle cx="12" cy="12" r="4" />
          <path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M6.34 17.66l-1.41 1.41M19.07 4.93l-1.41 1.41" />
        </svg>
        <span>{{ themeStore.theme === 'dark' ? '暗房模式' : '日间纸感' }}</span>
      </button>
    </div>

    <main class="auth-main">
      <RouterLink class="auth-wordmark" :to="{ name: 'media' }">
        <span class="auth-brand-mark" aria-hidden="true">
          <svg width="18" height="18" viewBox="0 0 20 20" fill="none">
            <rect x="2.2" y="3.5" width="15.6" height="13" rx="2.4" stroke="currentColor" stroke-width="1.6" />
            <path d="M8.5 7.2L13.2 10L8.5 12.8V7.2Z" fill="var(--amber)" />
          </svg>
        </span>
        <span>VedioAI</span>
      </RouterLink>

      <section class="auth-panel" aria-labelledby="auth-heading">
        <RouterView />
      </section>

      <RouterLink class="auth-return" :to="{ name: 'media' }">返回素材库</RouterLink>
    </main>
  </div>
</template>
