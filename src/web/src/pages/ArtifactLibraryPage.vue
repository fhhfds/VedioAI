<script setup lang="ts">
import { ref } from 'vue'

const filter = ref<'ALL' | 'HIGHLIGHT' | 'NARRATION' | 'SUBTITLE'>('ALL')

const filters = [
  { value: 'ALL', label: '全部' },
  { value: 'HIGHLIGHT', label: '高光成片' },
  { value: 'NARRATION', label: 'AI 解说' },
  { value: 'SUBTITLE', label: '字幕包' },
] as const
</script>

<template>
  <section class="page">
    <header class="page-header">
      <h1>成果库</h1>
      <div class="segmented" role="group" aria-label="成果类型筛选">
        <button
          v-for="item in filters"
          :key="item.value"
          type="button"
          class="seg-btn"
          :class="{ active: filter === item.value }"
          @click="filter = item.value"
        >{{ item.label }}</button>
      </div>
    </header>

    <section class="artifacts-empty">
      <div class="empty-icon" aria-hidden="true">
        <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round">
          <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4" />
          <polyline points="7 10 12 15 17 10" />
          <line x1="12" y1="15" x2="12" y2="3" />
        </svg>
      </div>
      <h2>暂无已导出成果</h2>
      <div class="empty-actions">
        <RouterLink class="primary" :to="{ name: 'media' }">前往素材库</RouterLink>
        <RouterLink class="btn-ghost" :to="{ name: 'highlights' }">前往高光打点</RouterLink>
      </div>
    </section>
  </section>
</template>

<style scoped>
.segmented {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 3px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--inset);
}

.seg-btn {
  height: 28px;
  padding: 0 10px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 540;
  cursor: pointer;
  transition: background-color 140ms ease, color 140ms ease;
}

.seg-btn:hover {
  color: var(--text);
}

.seg-btn.active {
  background: var(--elevated);
  color: var(--text);
  box-shadow: 0 1px 2px rgb(0 0 0 / 16%), inset 0 0 0 1px var(--line);
}

.artifacts-empty {
  display: grid;
  justify-items: center;
  gap: 14px;
  padding: 64px 20px;
  border: 1px dashed var(--line-strong);
  border-radius: 14px;
  text-align: center;
}

.empty-icon {
  display: grid;
  width: 44px;
  height: 44px;
  place-items: center;
  border: 1px solid var(--line);
  border-radius: 11px;
  background: var(--panel);
  color: var(--amber);
}

.artifacts-empty h2 {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
}

.empty-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
</style>