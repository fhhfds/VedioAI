import { defineStore } from 'pinia'
import { ref } from 'vue'

export type StudioTheme = 'dark' | 'light'

const STORAGE_KEY = 'vedioai-theme'

function readInitialTheme(): StudioTheme {
  try {
    const saved = window.localStorage.getItem(STORAGE_KEY)
    if (saved === 'light' || saved === 'dark') return saved
  } catch {
    // Ignore storage access failures in restricted browsing contexts.
  }
  return 'dark'
}

export const useThemeStore = defineStore('theme', () => {
  const theme = ref<StudioTheme>(readInitialTheme())

  function apply(next: StudioTheme) {
    theme.value = next
    document.documentElement.dataset.theme = next
    try {
      window.localStorage.setItem(STORAGE_KEY, next)
    } catch {
      // Ignore storage write failures.
    }
  }

  function initialize() {
    apply(theme.value)
  }

  function toggle() {
    apply(theme.value === 'dark' ? 'light' : 'dark')
  }

  return {
    theme,
    apply,
    initialize,
    toggle,
  }
})
