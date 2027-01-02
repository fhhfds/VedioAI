<script setup lang="ts">
import { nextTick, ref, watch } from 'vue'

import { AuthApiError, reauthenticate } from '@/api/auth'
import PasswordField from '@/components/auth/PasswordField.vue'

const props = defineProps<{
  open: boolean
  title?: string
  description?: string
}>()

const emit = defineEmits<{
  close: []
  success: [{ validUntil: string }]
}>()

const password = ref('')
const errorMessage = ref('')
const submitting = ref(false)
const input = ref<HTMLInputElement>()

watch(() => props.open, async (open) => {
  if (!open) return
  password.value = ''
  errorMessage.value = ''
  await nextTick()
  document.getElementById('reauth-password')?.focus()
})

async function submit() {
  if (submitting.value) return
  if (!password.value) {
    errorMessage.value = '请输入当前密码。'
    return
  }

  submitting.value = true
  errorMessage.value = ''
  try {
    const result = await reauthenticate(password.value)
    password.value = ''
    emit('success', result)
    emit('close')
  } catch (error) {
    errorMessage.value = error instanceof AuthApiError
      ? error.message
      : '验证失败，请稍后重试。'
    password.value = ''
    input.value?.focus()
  } finally {
    submitting.value = false
  }
}

function close() {
  if (!submitting.value) emit('close')
}
</script>

<template>
  <Teleport to="body">
    <div v-if="open" class="reauth-backdrop" @click.self="close" @keydown.esc="close">
      <section
        class="reauth-dialog"
        role="dialog"
        aria-modal="true"
        aria-labelledby="reauth-title"
        tabindex="-1"
      >
        <h2 id="reauth-title">{{ title || '确认当前密码' }}</h2>
        <p class="reauth-description">
          {{ description || '请输入当前密码。' }}
        </p>
        <form class="auth-form" @submit.prevent="submit">
          <PasswordField
            v-model="password"
            id="reauth-password"
            label="当前密码"
            autocomplete="current-password"
            :maxlength="1024"
          />
          <p v-if="errorMessage" class="auth-message auth-field-error" role="alert">{{ errorMessage }}</p>
          <div class="reauth-actions">
            <button class="reauth-secondary" type="button" :disabled="submitting" @click="close">取消</button>
            <button class="primary" type="submit" :disabled="submitting">
              {{ submitting ? '验证中…' : '确认' }}
            </button>
          </div>
        </form>
      </section>
    </div>
  </Teleport>
</template>

<style scoped>
.reauth-backdrop {
  position: fixed;
  z-index: 100;
  inset: 0;
  display: grid;
  place-items: center;
  padding: 16px;
  background: var(--backdrop);
  backdrop-filter: blur(4px);
}

.reauth-dialog {
  width: min(100%, 420px);
  padding: 22px;
  border: 1px solid var(--line-strong);
  border-radius: 16px;
  background: var(--elevated);
  box-shadow: var(--shadow-popover);
}

.reauth-dialog h2 {
  margin: 0 0 6px;
  font-size: var(--fs-title);
  font-weight: 620;
  letter-spacing: -0.02em;
}

.reauth-description {
  margin: 0;
  color: var(--text-secondary);
  font-size: var(--fs-ui);
  line-height: 1.6;
}

.reauth-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.reauth-secondary {
  height: 40px;
  padding: 0 16px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: transparent;
  color: var(--text-secondary);
  font-size: var(--fs-ui);
  font-weight: 560;
  cursor: pointer;
}

.reauth-secondary:hover:not(:disabled) {
  border-color: var(--line-strong);
  background: var(--hover);
  color: var(--text);
}
</style>