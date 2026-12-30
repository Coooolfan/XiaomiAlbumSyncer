import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { api } from '@/ApiInstance'

export type AppPlatform = 'standalone' | 'fnos' | (string & {})

export const usePlatformStore = defineStore('platform', () => {
  const platform = ref<AppPlatform>('standalone')
  const gatewayAuth = ref(false)
  const loaded = ref(false)

  let loadPromise: Promise<void> | null = null

  const isFnos = computed(() => platform.value === 'fnos')

  function applyPlatformInfo(info: { platform?: string; gatewayAuth?: boolean }) {
    if (typeof info.platform === 'string' && info.platform.trim()) {
      platform.value = info.platform.trim()
    }
    if (typeof info.gatewayAuth === 'boolean') {
      gatewayAuth.value = info.gatewayAuth
    }
    loaded.value = true
  }

  async function ensureLoaded(): Promise<void> {
    if (loaded.value) return
    if (loadPromise) return loadPromise

    loadPromise = api.authController
      .getAuthMethods()
      .then((resp) => {
        applyPlatformInfo(resp)
      })
      .catch((error) => {
        console.warn('Failed to load platform info:', error)
      })
      .finally(() => {
        loadPromise = null
      })

    return loadPromise
  }

  return {
    platform,
    gatewayAuth,
    loaded,
    isFnos,
    applyPlatformInfo,
    ensureLoaded,
  }
})
