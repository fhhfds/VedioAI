<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'

export interface SelectOption {
  value: string
  label: string
  hint?: string
}

const props = withDefaults(defineProps<{
  modelValue: string
  options: ReadonlyArray<SelectOption>
  placeholder?: string
  ariaLabel?: string
  disabled?: boolean
  placement?: 'down' | 'up'
  size?: 'sm' | 'md'
}>(), {
  placeholder: '请选择',
  ariaLabel: '',
  disabled: false,
  placement: 'down',
  size: 'md',
})

const emit = defineEmits<{
  'update:modelValue': [value: string]
}>()

const open = ref(false)
const root = ref<HTMLElement>()

const activeOption = computed(() =>
  props.options.find((item) => item.value === props.modelValue) ?? null,
)

function toggle() {
  if (props.disabled) return
  open.value = !open.value
}

function choose(value: string) {
  emit('update:modelValue', value)
  open.value = false
}

function onPointerDown(event: PointerEvent) {
  if (event.target instanceof Node && !root.value?.contains(event.target)) {
    open.value = false
  }
}

function onKeydown(event: KeyboardEvent) {
  if (!open.value) return
  if (event.key === 'Escape') {
    event.preventDefault()
    open.value = false
    return
  }
  if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
    event.preventDefault()
    if (props.options.length === 0) return
    const idx = props.options.findIndex((o) => o.value === props.modelValue)
    const step = event.key === 'ArrowDown' ? 1 : -1
    const nextIdx = (idx + step + props.options.length) % props.options.length
    const next = props.options[nextIdx]
    if (next) emit('update:modelValue', next.value)
  }
}

onMounted(() => {
  document.addEventListener('pointerdown', onPointerDown)
})

onUnmounted(() => {
  document.removeEventListener('pointerdown', onPointerDown)
})
</script>

<template>
  <div ref="root" :class="['studio-select-root', size, { open }]" @keydown="onKeydown">
    <button
      type="button"
      class="select-trigger"
      :disabled="disabled"
      :aria-label="ariaLabel || placeholder"
      :aria-expanded="open"
      aria-haspopup="listbox"
      @click="toggle"
    >
      <span class="trigger-label" :class="{ muted: !activeOption }">
        {{ activeOption?.label || placeholder }}
      </span>
      <svg
        class="trigger-chevron"
        width="13"
        height="13"
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        stroke-width="2"
        stroke-linecap="round"
        stroke-linejoin="round"
        aria-hidden="true"
      >
        <path d="m6 9 6 6 6-6" />
      </svg>
    </button>

    <Transition name="select-pop">
      <ul
        v-if="open"
        :class="['select-menu', placement]"
        role="listbox"
        :aria-label="ariaLabel || placeholder"
      >
        <li v-if="options.length === 0" class="select-empty">暂无可选项</li>
        <li
          v-for="item in options"
          :key="item.value"
          role="option"
          :aria-selected="item.value === modelValue"
        >
          <button
            type="button"
            class="select-option"
            :class="{ selected: item.value === modelValue }"
            @click="choose(item.value)"
          >
            <span class="option-main">
              <span class="option-label">{{ item.label }}</span>
              <span v-if="item.hint" class="option-hint mono">{{ item.hint }}</span>
            </span>
            <svg
              v-if="item.value === modelValue"
              class="option-check"
              width="14"
              height="14"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="2.4"
              stroke-linecap="round"
              stroke-linejoin="round"
              aria-hidden="true"
            >
              <polyline points="20 6 9 17 4 12" />
            </svg>
          </button>
        </li>
      </ul>
    </Transition>
  </div>
</template>

<style scoped>
.studio-select-root {
  position: relative;
  display: inline-block;
  min-width: 0;
}

.select-trigger {
  display: inline-flex;
  width: 100%;
  height: 38px;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 0 11px 0 12px;
  border: 1px solid var(--line-strong);
  border-radius: 9px;
  background: var(--panel);
  color: var(--text);
  font-size: var(--fs-meta);
  font-weight: 540;
  cursor: pointer;
  transition: border-color 140ms ease, background-color 140ms ease, color 140ms ease;
}

.studio-select-root.sm .select-trigger {
  height: 36px;
  padding: 0 10px 0 11px;
  border-radius: 8px;
  font-size: var(--fs-meta);
}

.select-trigger:hover:not(:disabled),
.studio-select-root.open .select-trigger {
  border-color: var(--amber-line);
  background: var(--hover);
}

.select-trigger:disabled {
  cursor: not-allowed;
  opacity: 0.45;
}

.trigger-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.trigger-label.muted {
  color: var(--muted);
}

.trigger-chevron {
  flex: 0 0 auto;
  color: var(--muted);
  transition: transform 180ms var(--ease-spring), color 140ms ease;
}

.studio-select-root.open .trigger-chevron {
  color: var(--amber);
  transform: rotate(180deg);
}

.select-menu {
  position: absolute;
  left: 0;
  z-index: 60;
  min-width: max(100%, 200px);
  max-width: min(360px, 86vw);
  max-height: 260px;
  margin: 0;
  padding: 5px;
  overflow-y: auto;
  list-style: none;
  border: 1px solid var(--line-strong);
  border-radius: 11px;
  background: var(--elevated);
  box-shadow: var(--shadow-popover);
}

.select-menu.down {
  top: calc(100% + 6px);
}

.select-menu.up {
  bottom: calc(100% + 6px);
}

.select-empty {
  padding: 12px;
  color: var(--muted);
  font-size: var(--fs-meta);
  text-align: center;
}

.select-option {
  display: flex;
  width: 100%;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 10px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text-secondary);
  font-size: var(--fs-ui);
  text-align: left;
  cursor: pointer;
  transition: background-color 120ms ease, color 120ms ease;
}

.select-option:hover {
  background: var(--hover);
  color: var(--text);
}

.select-option.selected {
  background: var(--amber-soft);
  color: var(--text);
  font-weight: 580;
}

.option-main {
  display: grid;
  min-width: 0;
  gap: 1px;
}

.option-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.option-hint {
  color: var(--muted);
  font-size: var(--fs-micro);
}

.option-check {
  flex: 0 0 auto;
  color: var(--amber);
}

.select-pop-enter-active,
.select-pop-leave-active {
  transition: opacity 130ms ease, transform 160ms var(--ease-spring);
}

.select-pop-enter-from,
.select-pop-leave-to {
  opacity: 0;
  transform: translateY(-4px) scale(0.98);
}

.select-menu.up.select-pop-enter-from,
.select-menu.up.select-pop-leave-to {
  transform: translateY(4px) scale(0.98);
}
</style>
