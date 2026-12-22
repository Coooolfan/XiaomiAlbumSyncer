import { defineStore } from 'pinia'
import { ref, watch, type Ref } from 'vue'
import { detectLocale, type AppLocale } from '@/i18n'

export type ThemeMode = 'system' | 'light' | 'dark'

const THEME_KEY = 'app:themeMode'
const LEGACY_BG_KEY = 'app:bgMode'
const HEAT_KEY = 'app:optimizeHeatmap'
const LOCALE_KEY = 'app:locale'

function hasStorage(): boolean {
  return typeof window !== 'undefined' && typeof window.localStorage !== 'undefined'
}

export const usePreferencesStore = defineStore('preferences', () => {
  const themeMode = ref<ThemeMode>('system')
  const optimizeHeatmap = ref(true)
  const locale = ref<AppLocale>(detectLocale())
  const loaded = ref(false)

  function loadFromStorage() {
    if (!hasStorage()) {
      loaded.value = true
      return
    }
    try {
      window.localStorage.removeItem(LEGACY_BG_KEY)
      const themeSaved = window.localStorage.getItem(THEME_KEY) as ThemeMode | null
      if (themeSaved === 'system' || themeSaved === 'light' || themeSaved === 'dark') {
        themeMode.value = themeSaved
      }
    } catch {}

    try {
      const heatSaved = window.localStorage.getItem(HEAT_KEY)
      optimizeHeatmap.value =
        heatSaved === null ? true : !(heatSaved === '0' || heatSaved === 'false')
    } catch {}

    try {
      const localeSaved = window.localStorage.getItem(LOCALE_KEY)
      if (localeSaved === 'zh-CN' || localeSaved === 'en-US') {
        locale.value = localeSaved
      }
    } catch {}

    loaded.value = true
  }

  function watchPersist<T>(source: Ref<T>, key: string, serialize: (val: T) => string = String) {
    watch(
      source,
      (val) => {
        if (!loaded.value || !hasStorage()) return
        try {
          window.localStorage.setItem(key, serialize(val))
        } catch {}
      },
      { immediate: false },
    )
  }

  loadFromStorage()
  watchPersist(themeMode, THEME_KEY)
  watchPersist(optimizeHeatmap, HEAT_KEY, (val) => (val ? '1' : '0'))
  watchPersist(locale, LOCALE_KEY)

  return {
    themeMode,
    optimizeHeatmap,
    locale,
    loaded,
  }
})
