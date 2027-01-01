import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { api } from '@/ApiInstance'
import { i18n } from '@/i18n'
import { isUgosHost, ugosError } from '@/utils/ugos'

export type AppPlatform = 'standalone' | 'fnos' | 'ugos' | (string & {})

export const usePlatformStore = defineStore('platform', () => {
  const platform = ref<AppPlatform>('standalone')
  const gatewayAuth = ref(false)
  const loaded = ref(false)

  let loadPromise: Promise<void> | null = null

  const isFnos = computed(() => platform.value === 'fnos')
  const isUgos = computed(() => platform.value === 'ugos' && gatewayAuth.value)
  const isNas = computed(() => isFnos.value || isUgos.value)
  const ugosBlocked = computed(() => !!ugosError.value || (isUgosHost && !isUgos.value))

  function applyPlatformInfo(info: { platform?: string; gatewayAuth?: boolean }) {
    // 宿主标记仅用于引导鉴权。网关与页面不匹配时禁止进入普通登录页。
    const name = typeof info?.platform === 'string' ? info.platform.trim() : ''
    if (isUgosHost ? info?.platform !== 'ugos' || info.gatewayAuth !== true : name === 'ugos') {
      ugosError.value = i18n.global.t('ugos.gatewayFailed')
      return
    }
    if (name) platform.value = name
    if (typeof info.gatewayAuth === 'boolean') {
      gatewayAuth.value = info.gatewayAuth
    }
    loaded.value = true
  }

  async function ensureLoaded(): Promise<void> {
    if (loaded.value || ugosError.value) return
    if (loadPromise) return loadPromise

    loadPromise = api.authController
      .getAuthMethods()
      .then((resp) => {
        applyPlatformInfo(resp)
      })
      .catch((error) => {
        if (isUgosHost) {
          ugosError.value ||= i18n.global.t('ugos.gatewayFailed')
          return
        }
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
    isUgos,
    isNas,
    ugosError,
    ugosBlocked,
    applyPlatformInfo,
    ensureLoaded,
  }
})
