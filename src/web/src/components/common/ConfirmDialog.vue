<script setup lang="ts">
import { nextTick, onUnmounted, ref, watch } from 'vue'

const props = withDefaults(defineProps<{
  open: boolean
  title: string
  message: string
  confirmLabel?: string
  danger?: boolean
  loading?: boolean
  error?: string
}>(), {
  confirmLabel: '确认',
  danger: false,
  loading: false,
  error: '',
})

const emit = defineEmits<{ cancel: []; confirm: [] }>()

const cancelButton = ref<HTMLButtonElement>()

function cancel() {
  if (!props.loading) emit('cancel')
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') cancel()
}

watch(() => props.open, async (open) => {
  if (open) {
    document.addEventListener('keydown', onKeydown)
    document.body.style.overflow = 'hidden'
    await nextTick()
    cancelButton.value?.focus()
  } else {
    document.removeEventListener('keydown', onKeydown)
    document.body.style.overflow = ''
  }
})

onUnmounted(() => {
  document.removeEventListener('keydown', onKeydown)
  document.body.style.overflow = ''
})
</script>

<template>
  <Teleport to="body">
    <Transition name="confirm">
      <div v-if="open" class="confirm-backdrop" @mousedown.self="cancel">
        <section
          class="confirm-dialog"
          role="alertdialog"
          aria-modal="true"
          aria-labelledby="confirm-title"
          aria-describedby="confirm-message"
        >
          <div class="confirm-icon" :class="{ danger }" aria-hidden="true">
            <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
              <path d="M4 7h16" />
              <path d="M9 7V5a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2" />
              <path d="M6 7l1 13a1 1 0 0 0 1 1h8a1 1 0 0 0 1-1l1-13" />
              <path d="M10 11v6M14 11v6" />
            </svg>
          </div>

          <div class="confirm-body">
            <h2 id="confirm-title">{{ title }}</h2>
            <p id="confirm-message">{{ message }}</p>
            <p v-if="error" class="confirm-error" role="alert">{{ error }}</p>
          </div>

          <div class="confirm-actions">
            <button
              ref="cancelButton"
              class="confirm-cancel"
              type="button"
              :disabled="loading"
              @click="cancel"
            >取消</button>
            <button
              class="confirm-submit"
              :class="{ danger }"
              type="button"
              :disabled="loading"
              @click="emit('confirm')"
            >{{ loading ? '处理中…' : confirmLabel }}</button>
          </div>
        </section>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.confirm-backdrop {
  position: fixed;
  z-index: 110;
  inset: 0;
  display: grid;
  place-items: center;
  padding: 16px;
  background: var(--backdrop);
  backdrop-filter: blur(4px);
}

.confirm-dialog {
  display: grid;
  width: min(100%, 420px);
  grid-template-columns: 42px minmax(0, 1fr);
  gap: 14px;
  padding: 20px;
  border: 1px solid var(--line-strong);
  border-radius: 16px;
  background: var(--elevated);
  box-shadow: var(--shadow-popover);
}

.confirm-icon {
  display: grid;
  width: 42px;
  height: 42px;
  place-items: center;
  border: 1px solid var(--amber-line);
  border-radius: 11px;
  background: var(--amber-soft);
  color: var(--amber);
}

.confirm-icon.danger {
  border-color: var(--error-line);
  background: var(--error-soft);
  color: var(--error);
}

.confirm-body h2 {
  margin: 2px 0 6px;
  font-size: var(--fs-title);
  font-weight: 620;
  letter-spacing: -0.02em;
}

.confirm-body p {
  margin: 0;
  color: var(--text-secondary);
  font-size: var(--fs-ui);
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.confirm-body .confirm-error {
  margin-top: 8px;
  color: var(--error);
  font-size: var(--fs-meta);
}

.confirm-actions {
  display: flex;
  grid-column: 1 / -1;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 4px;
}

.confirm-cancel,
.confirm-submit {
  min-width: 84px;
  height: 40px;
  padding: 0 16px;
  border-radius: 9px;
  cursor: pointer;
  font: inherit;
  font-size: var(--fs-ui);
  font-weight: 600;
  transition: background-color 140ms ease, border-color 140ms ease, transform 120ms ease;
}

.confirm-cancel {
  border: 1px solid var(--line);
  background: transparent;
  color: var(--text-secondary);
}

.confirm-submit {
  border: 1px solid transparent;
  background: var(--cta-bg);
  color: var(--cta-ink);
}

.confirm-submit.danger {
  border-color: var(--error);
  background: var(--error);
  color: #fff;
}

.confirm-cancel:hover:not(:disabled) {
  border-color: var(--line-strong);
  background: var(--hover);
  color: var(--text);
}

.confirm-submit:hover:not(:disabled) {
  filter: brightness(1.06);
}

.confirm-cancel:active:not(:disabled),
.confirm-submit:active:not(:disabled) {
  transform: scale(0.978);
}

.confirm-cancel:disabled,
.confirm-submit:disabled {
  cursor: wait;
  opacity: 0.55;
}

.confirm-enter-active,
.confirm-leave-active {
  transition: opacity 160ms ease;
}

.confirm-enter-active .confirm-dialog,
.confirm-leave-active .confirm-dialog {
  transition: transform 200ms var(--ease-spring), opacity 160ms ease;
}

.confirm-enter-from,
.confirm-leave-to {
  opacity: 0;
}

.confirm-enter-from .confirm-dialog,
.confirm-leave-to .confirm-dialog {
  opacity: 0;
  transform: translateY(8px) scale(0.98);
}

@media (max-width: 480px) {
  .confirm-dialog {
    grid-template-columns: 1fr;
  }

  .confirm-icon {
    width: 38px;
    height: 38px;
  }

  .confirm-actions {
    display: grid;
    grid-template-columns: 1fr 1fr;
  }
}
</style>