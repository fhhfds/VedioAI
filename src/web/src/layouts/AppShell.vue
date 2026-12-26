<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'

import { AuthApiError, fetchAuthPolicy } from '@/api/auth'
import { useAuthStore } from '@/stores/auth'
import { useTasksStore } from '@/stores/tasks'
import { useThemeStore } from '@/stores/theme'

const navGroups = [
  {
    label: '资产输入',
    items: [
      { to: 'media', label: '素材库', icon: 'media', featured: false },
    ],
  },
  {
    label: 'AI 创作台',
    items: [
      { to: 'study', label: '学习工作台', icon: 'study', featured: true },
      { to: 'narration', label: 'AI 解说', icon: 'narration', featured: false },
      { to: 'analysis', label: '视频分析', icon: 'analysis', featured: false },
    ],
  },
  {
    label: '成片交付',
    items: [
      { to: 'artifacts', label: '成果库', icon: 'artifacts', featured: false },
    ],
  },
] as const

const mobileLinks = [
  { to: 'media', label: '素材库' },
  { to: 'study', label: '学习台' },
  { to: 'narration', label: 'AI 解说' },
  { to: 'analysis', label: '分析' },
  { to: 'artifacts', label: '成果库' },
] as const

type Panel = 'tasks' | 'account'
const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const themeStore = useThemeStore()
const tasksStore = useTasksStore()

const activePanel = ref<Panel | null>(null)
const actions = ref<HTMLElement>()
const taskButton = ref<HTMLButtonElement>()
const accountButton = ref<HTMLButtonElement>()
const logoutError = ref('')
const loggingOut = ref(false)
const idleSeconds = ref(1800)
const lastActivity = ref(Date.now())
let idleTimer: number | undefined
let idleLoggingOut = false

const account = computed(() =>
  auth.session.status === 'authenticated' ? auth.session.account.user : null,
)
const accountInitial = computed(() => account.value?.nickname.trim().charAt(0).toUpperCase() ?? '')
const hasFinishedTasks = computed(() =>
  tasksStore.tasks.some((item) => item.status === 'done' || item.status === 'error'),
)

function togglePanel(panel: Panel) {
  logoutError.value = ''
  activePanel.value = activePanel.value === panel ? null : panel
}

async function signOut() {
  if (loggingOut.value) return

  logoutError.value = ''
  loggingOut.value = true
  try {
    await auth.logout()
    activePanel.value = null
    await router.replace({ name: 'login' })
  } catch (error) {
    logoutError.value = error instanceof AuthApiError
      ? error.message
      : '退出登录失败，请稍后重试。'
  } finally {
    loggingOut.value = false
  }
}

function markActivity() {
  lastActivity.value = Date.now()
}

async function checkIdle() {
  if (auth.session.status !== 'authenticated' || idleLoggingOut) return
  if (Date.now() - lastActivity.value < idleSeconds.value * 1000) return

  idleLoggingOut = true
  try {
    await auth.logout()
  } catch {
    auth.markAnonymous()
  }
  await router.replace({ name: 'login', query: { idle: '1' } })
}

function onVisibilityChange() {
  if (document.visibilityState === 'visible') {
    void checkIdle()
    markActivity()
  }
}

async function closeOnEscape(event: KeyboardEvent) {
  if (!activePanel.value) return
  event.preventDefault()
  const trigger = activePanel.value === 'tasks' ? taskButton.value : accountButton.value
  activePanel.value = null
  await nextTick()
  trigger?.focus()
}

function closeOnOutsideClick(event: PointerEvent) {
  if (event.target instanceof Node && !actions.value?.contains(event.target)) {
    activePanel.value = null
  }
}

watch(() => route.fullPath, () => { activePanel.value = null })

watch(() => auth.session.status, async (status) => {
  if (status !== 'anonymous') return
  activePanel.value = null
  if (route.meta.requiresAuth) {
    await router.replace({ name: 'login' })
  }
})

onMounted(() => {
  document.addEventListener('pointerdown', closeOnOutsideClick)
  document.addEventListener('pointerdown', markActivity)
  document.addEventListener('keydown', markActivity)
  document.addEventListener('touchstart', markActivity, { passive: true })
  document.addEventListener('visibilitychange', onVisibilityChange)
  idleTimer = window.setInterval(() => void checkIdle(), 15_000)
  void fetchAuthPolicy()
    .then((policy) => { idleSeconds.value = policy.idleTimeoutSeconds })
    .catch(() => {})
})

onUnmounted(() => {
  document.removeEventListener('pointerdown', closeOnOutsideClick)
  document.removeEventListener('pointerdown', markActivity)
  document.removeEventListener('keydown', markActivity)
  document.removeEventListener('touchstart', markActivity)
  document.removeEventListener('visibilitychange', onVisibilityChange)
  if (idleTimer !== undefined) window.clearInterval(idleTimer)
})
</script>

<template>
  <div class="shell">
    <aside class="sidebar">
      <div class="sidebar-top">
        <RouterLink class="brand" :to="{ name: 'media' }">
          <span class="brand-mark" aria-hidden="true">
            <svg width="16" height="16" viewBox="0 0 20 20" fill="none">
              <rect x="2.2" y="3.5" width="15.6" height="13" rx="2.4" stroke="currentColor" stroke-width="1.6" />
              <path d="M8.5 7.2L13.2 10L8.5 12.8V7.2Z" fill="var(--amber)" />
            </svg>
          </span>
          <span class="brand-name">VedioAI</span>
        </RouterLink>

        <nav class="nav-groups" aria-label="主导航">
          <div v-for="group in navGroups" :key="group.label" class="nav-group">
            <div class="nav-group-label">{{ group.label }}</div>
            <div class="nav">
              <RouterLink
                v-for="link in group.items"
                :key="link.to"
                :to="{ name: link.to }"
                :class="['nav-link', { featured: link.featured }]"
              >
                <span class="nav-link-main">
                  <svg
                    v-if="link.icon === 'media'"
                    class="nav-icon"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    stroke-width="1.8"
                    stroke-linecap="round"
                    stroke-linejoin="round"
                    aria-hidden="true"
                  >
                    <rect x="2" y="4" width="20" height="16" rx="2.5" />
                    <path d="M7 4v16M17 4v16M2 9h5M17 9h5M2 15h5M17 15h5" />
                  </svg>
                  <svg
                    v-else-if="link.icon === 'study'"
                    class="nav-icon"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    stroke-width="1.8"
                    stroke-linecap="round"
                    stroke-linejoin="round"
                    aria-hidden="true"
                  >
                    <path d="M2 5.5A2.5 2.5 0 0 1 4.5 3H9a3 3 0 0 1 3 3v14a2 2 0 0 0-2-2H4.5A2.5 2.5 0 0 1 2 15.5Z" />
                    <path d="M22 5.5A2.5 2.5 0 0 0 19.5 3H15a3 3 0 0 0-3 3v14a2 2 0 0 1 2-2h5.5a2.5 2.5 0 0 0 2.5-2.5Z" />
                  </svg>
                  <svg
                    v-else-if="link.icon === 'analysis'"
                    class="nav-icon"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    stroke-width="1.8"
                    stroke-linecap="round"
                    stroke-linejoin="round"
                    aria-hidden="true"
                  >
                    <circle cx="11" cy="11" r="6" />
                    <path d="M15.5 15.5 21 21" />
                  </svg>
                  <svg
                    v-else-if="link.icon === 'narration'"
                    class="nav-icon"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    stroke-width="1.8"
                    stroke-linecap="round"
                    stroke-linejoin="round"
                    aria-hidden="true"
                  >
                    <path d="M12 2a3 3 0 0 0-3 3v7a3 3 0 0 0 6 0V5a3 3 0 0 0-3-3Z" />
                    <path d="M19 10v2a7 7 0 0 1-14 0v-2" />
                    <line x1="12" y1="19" x2="12" y2="22" />
                  </svg>
                  <svg
                    v-else
                    class="nav-icon"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    stroke-width="1.8"
                    stroke-linecap="round"
                    stroke-linejoin="round"
                    aria-hidden="true"
                  >
                    <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4" />
                    <polyline points="7 10 12 15 17 10" />
                    <line x1="12" y1="15" x2="12" y2="3" />
                  </svg>
                  <span class="nav-label">{{ link.label }}</span>
                </span>
                <span
                  v-if="link.to === 'media' && tasksStore.mediaTotal !== null"
                  class="nav-badge mono"
                >{{ tasksStore.mediaTotal }}</span>
              </RouterLink>
            </div>
          </div>
        </nav>
      </div>
    </aside>

    <div class="workspace">
      <header class="topbar">
        <span class="location">{{ route.meta.title }}</span>

        <div ref="actions" class="topbar-actions" @keydown.esc="closeOnEscape">
          <button
            class="topbar-pill"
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
            <span class="topbar-pill-label">{{ themeStore.theme === 'dark' ? '暗房模式' : '日间纸感' }}</span>
          </button>

          <div class="topbar-control">
            <button
              ref="taskButton"
              class="topbar-pill"
              type="button"
              aria-label="任务队列"
              :aria-expanded="activePanel === 'tasks'"
              aria-controls="task-panel"
              @click="togglePanel('tasks')"
            >
              <span
                class="task-dot"
                :class="{ active: tasksStore.activeCount > 0 }"
                aria-hidden="true"
              ></span>
              <span class="topbar-pill-label">任务队列</span>
              <span v-if="tasksStore.activeCount > 0" class="task-count mono">{{ tasksStore.activeCount }}</span>
            </button>

            <Transition name="pop">
              <section v-if="activePanel === 'tasks'" id="task-panel" class="popover task-panel" aria-label="任务队列">
                <div class="task-panel-header">
                  <h2>任务队列</h2>
                  <button
                    v-if="hasFinishedTasks"
                    class="task-clear"
                    type="button"
                    @click="tasksStore.clearFinished()"
                  >清理已完成</button>
                </div>

                <p v-if="tasksStore.tasks.length === 0" class="task-empty">暂无进行中的任务</p>

                <ul v-else class="task-list">
                  <li v-for="item in tasksStore.tasks" :key="item.id" class="task-item">
                    <div class="task-item-top">
                      <span class="task-item-name" :title="item.name">{{ item.name }}</span>
                      <span :class="['task-item-pct', 'mono', item.status]">
                        {{ item.status === 'error' ? '失败' : item.progress !== null ? `${item.progress}%` : '处理中' }}
                      </span>
                    </div>
                    <div class="task-item-stage">{{ item.stage }}</div>
                    <div v-if="item.progress !== null" class="task-bar">
                      <span :class="item.status" :style="{ width: `${Math.min(100, Math.max(0, item.progress))}%` }"></span>
                    </div>
                  </li>
                </ul>
              </section>
            </Transition>
          </div>

          <div class="topbar-control">
            <button
              ref="accountButton"
              class="account-button"
              type="button"
              aria-label="账户"
              :aria-expanded="activePanel === 'account'"
              aria-controls="account-panel"
              @click="togglePanel('account')"
            >
              <span v-if="accountInitial" class="account-initial" aria-hidden="true">{{ accountInitial }}</span>
              <svg v-else viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true">
                <circle cx="12" cy="8" r="3.2" />
                <path d="M5.5 19a6.5 6.5 0 0 1 13 0" stroke-linecap="round" />
              </svg>
            </button>

            <Transition name="pop">
              <nav v-if="activePanel === 'account'" id="account-panel" class="popover account-panel" aria-label="账户">
                <template v-if="account">
                  <div class="account-identity">
                    <strong>{{ account.nickname }}</strong>
                    <span>{{ account.email }}</span>
                  </div>
                  <RouterLink :to="{ name: 'account-security' }" @click="activePanel = null">账户安全</RouterLink>
                  <RouterLink
                    v-if="auth.hasRole('ADMIN')"
                    :to="{ name: 'admin-users' }"
                    @click="activePanel = null"
                  >账号管理</RouterLink>
                  <button class="account-signout" type="button" :disabled="loggingOut" @click="signOut">
                    {{ loggingOut ? '退出中…' : '退出登录' }}
                  </button>
                  <p v-if="logoutError" class="account-error" role="alert">{{ logoutError }}</p>
                </template>
                <template v-else>
                  <RouterLink :to="{ name: 'login' }" @click="activePanel = null">登录</RouterLink>
                  <RouterLink :to="{ name: 'register' }" @click="activePanel = null">注册</RouterLink>
                </template>
              </nav>
            </Transition>
          </div>
        </div>
      </header>

      <main :class="['content', { 'full-bleed': Boolean(route.meta.fullBleed) }]">
        <RouterView />
      </main>
    </div>

    <nav class="mobile-nav" aria-label="移动导航">
      <RouterLink
        v-for="link in mobileLinks"
        :key="link.to"
        :to="{ name: link.to }"
        class="mobile-nav-link"
      >{{ link.label }}</RouterLink>
    </nav>
  </div>
</template>

<style scoped>
.shell {
  display: grid;
  grid-template-columns: 228px minmax(0, 1fr);
  min-height: 100vh;
  min-height: 100dvh;
  background: var(--bg);
}

.sidebar {
  position: sticky;
  top: 0;
  display: flex;
  height: 100dvh;
  flex-direction: column;
  justify-content: space-between;
  padding: 14px;
  border-right: 1px solid var(--line);
  background: var(--rail);
  user-select: none;
}

.brand {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 10px;
  border-radius: 9px;
  color: var(--text);
  font-size: 15px;
  font-weight: 650;
  letter-spacing: -0.03em;
}

.brand-mark {
  display: grid;
  width: 28px;
  height: 28px;
  flex: 0 0 28px;
  place-items: center;
  border: 1px solid var(--line-strong);
  border-radius: 7px;
  background: var(--elevated);
  color: var(--text);
}

.nav-groups {
  display: grid;
  gap: 20px;
  margin-top: 22px;
}

.nav-group-label {
  padding: 0 10px 6px;
  color: var(--muted);
  font-size: 11px;
  font-weight: 550;
  letter-spacing: 0.06em;
}

.nav {
  display: grid;
  gap: 2px;
}

.nav-link {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8.5px 10px;
  border-radius: 8px;
  color: var(--text-secondary);
  font-size: 13.5px;
  font-weight: 530;
  transition: background-color 150ms ease, color 150ms ease;
}

.nav-link-main {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 10px;
}

.nav-icon {
  width: 16px;
  height: 16px;
  flex: 0 0 16px;
  opacity: 0.84;
}

.nav-link.featured {
  color: var(--text);
  font-weight: 600;
}

.nav-link.featured .nav-icon {
  color: var(--amber);
  opacity: 1;
}

.nav-link:hover {
  background: var(--hover);
  color: var(--text);
}

.nav-link.router-link-active {
  background: var(--elevated);
  color: var(--text);
  box-shadow: inset 0 0 0 1px var(--line);
}

.nav-link.router-link-active::before {
  position: absolute;
  top: 8px;
  bottom: 8px;
  left: 0;
  width: 2.5px;
  border-radius: 2px;
  background: var(--amber);
  content: '';
}

.nav-badge {
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--hover);
  color: var(--text-secondary);
  font-size: 11px;
}

.workspace {
  display: flex;
  min-width: 0;
  flex-direction: column;
}

.topbar {
  position: sticky;
  top: 0;
  z-index: 20;
  display: flex;
  height: 56px;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 0 24px;
  border-bottom: 1px solid var(--line);
  background: var(--bg);
}

.location {
  overflow: hidden;
  font-size: 14px;
  font-weight: 600;
  letter-spacing: -0.01em;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.topbar-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.topbar-control {
  position: relative;
}

.topbar-pill {
  display: inline-flex;
  height: 32px;
  align-items: center;
  gap: 7px;
  padding: 0 11px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 550;
  cursor: pointer;
  transition: background-color 150ms ease, color 150ms ease, border-color 150ms ease;
}

.topbar-pill:hover,
.topbar-pill[aria-expanded='true'] {
  border-color: var(--line-strong);
  background: var(--hover);
  color: var(--text);
}

.task-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--muted);
}

.task-dot.active {
  background: var(--amber);
  animation: studioPulse 1.8s ease-in-out infinite;
}

.task-count {
  color: var(--amber);
  font-size: 11px;
}

.account-button {
  display: grid;
  width: 32px;
  height: 32px;
  place-items: center;
  padding: 0;
  border: 1px solid var(--line-strong);
  border-radius: 50%;
  background: var(--elevated);
  color: var(--text);
  cursor: pointer;
  transition: border-color 150ms ease, opacity 150ms ease;
}

.account-button:hover,
.account-button[aria-expanded='true'] {
  border-color: var(--amber-line);
}

.account-initial {
  font-size: 12.5px;
  font-weight: 650;
  line-height: 1;
}

.popover {
  position: absolute;
  top: calc(100% + 8px);
  right: 0;
  z-index: 40;
  border: 1px solid var(--line-strong);
  border-radius: 12px;
  background: var(--elevated);
  box-shadow: var(--shadow-popover);
}

.task-panel {
  width: min(340px, calc(100vw - 28px));
  max-height: min(460px, calc(100dvh - 84px));
  overflow: auto;
  padding: 14px;
}

.task-panel-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding-bottom: 10px;
  margin-bottom: 10px;
  border-bottom: 1px solid var(--line);
}

.task-panel-header h2 {
  margin: 0;
  font-size: 13px;
  font-weight: 620;
}

.task-clear {
  padding: 2px 6px;
  border: 0;
  border-radius: 5px;
  background: transparent;
  color: var(--muted);
  font-size: 11.5px;
  cursor: pointer;
}

.task-clear:hover {
  background: var(--hover);
  color: var(--text);
}

.task-empty {
  margin: 12px 0;
  color: var(--muted);
  font-size: 12.5px;
  text-align: center;
}

.task-list {
  display: grid;
  gap: 8px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.task-item {
  padding: 10px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: var(--panel);
}

.task-item-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12.5px;
  font-weight: 560;
}

.task-item-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.task-item-pct {
  flex: 0 0 auto;
  font-size: 11px;
  color: var(--amber);
}

.task-item-pct.done {
  color: var(--ok);
}

.task-item-pct.error {
  color: var(--error);
}

.task-item-stage {
  margin-top: 3px;
  color: var(--muted);
  font-size: 11.5px;
}

.task-bar {
  height: 4px;
  margin-top: 8px;
  overflow: hidden;
  border-radius: 999px;
  background: var(--inset);
}

.task-bar span {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: var(--amber);
  transition: width 180ms ease;
}

.task-bar span.done {
  background: var(--ok);
}

.task-bar span.error {
  background: var(--error);
}

.account-panel {
  width: 210px;
  padding: 7px;
}

.account-identity {
  display: grid;
  gap: 2px;
  margin-bottom: 6px;
  padding: 8px 10px 10px;
  border-bottom: 1px solid var(--line);
}

.account-identity strong {
  overflow: hidden;
  font-size: 13px;
  font-weight: 620;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.account-identity span {
  overflow: hidden;
  color: var(--muted);
  font-size: 12px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.account-panel a,
.account-signout {
  display: block;
  width: 100%;
  padding: 8px 10px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 13px;
  text-align: left;
  cursor: pointer;
  transition: background-color 140ms ease, color 140ms ease;
}

.account-panel a:hover {
  background: var(--hover);
  color: var(--text);
}

.account-signout {
  color: var(--error);
}

.account-signout:hover:not(:disabled) {
  background: var(--error-soft);
}

.account-signout:disabled {
  cursor: progress;
  opacity: 0.6;
}

.account-error {
  margin: 6px 8px 2px;
  color: var(--error);
  font-size: 12px;
  line-height: 1.5;
}

.content {
  width: min(1440px, 100%);
  margin: 0 auto;
  padding: 24px 24px 56px;
}

.content.full-bleed {
  display: flex;
  width: 100%;
  max-width: none;
  height: calc(100dvh - 56px);
  margin: 0;
  padding: 0;
  overflow: hidden;
  flex-direction: column;
}

.mobile-nav {
  display: none;
}

.pop-enter-active,
.pop-leave-active {
  transition: opacity 150ms ease, transform 180ms var(--ease-spring);
}

.pop-enter-from,
.pop-leave-to {
  opacity: 0;
  transform: translateY(-4px) scale(0.98);
}

@media (821px <= width <= 1080px) {
  .shell {
    grid-template-columns: 76px minmax(0, 1fr);
  }

  .sidebar {
    padding-inline: 10px;
  }

  .brand {
    justify-content: center;
    padding-inline: 0;
  }

  .brand-name,
  .nav-group-label,
  .nav-label,
  .nav-badge {
    display: none;
  }

  .nav-link {
    justify-content: center;
    padding: 10px;
  }
}

@media (max-width: 820px) {
  .shell {
    display: block;
  }

  .sidebar {
    display: none;
  }

  .topbar {
    padding-inline: 16px;
  }

  .topbar-pill-label {
    display: none;
  }

  .content {
    padding: 20px 16px 84px;
  }

  .content.full-bleed {
    height: calc(100dvh - 56px - 56px);
    padding: 0;
  }

  .mobile-nav {
    position: fixed;
    inset: auto 0 0;
    z-index: 30;
    display: grid;
    grid-template-columns: repeat(5, minmax(0, 1fr));
    gap: 4px;
    padding: 8px 8px calc(8px + env(safe-area-inset-bottom));
    border-top: 1px solid var(--line);
    background: var(--rail);
  }

  .mobile-nav-link {
    padding: 7px 4px;
    border-radius: 8px;
    color: var(--text-secondary);
    font-size: 12px;
    font-weight: 550;
    text-align: center;
  }

  .mobile-nav-link.router-link-active {
    background: var(--elevated);
    color: var(--text);
  }
}
</style>
