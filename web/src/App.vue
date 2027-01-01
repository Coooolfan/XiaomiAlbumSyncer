<script setup lang="ts">
import { watch } from 'vue'
import Button from 'primevue/button'
import { RouterView } from 'vue-router'
import { storeToRefs } from 'pinia'
import Toast from 'primevue/toast'
import Silk from '@/components/background/Silk.vue'
import LightRays from '@/components/background/LightRays.vue'
import ConfirmDialog from 'primevue/confirmdialog'
import { useTheme } from '@/composables/useTheme'
import { useLocale } from '@/composables/useLocale'
import { usePlatformStore } from '@/stores/platform'
import { usePreferencesStore } from '@/stores/preferences'
import { syncDocumentTitle } from '@/router'
import { initFnosBridge } from '@/utils/fnosBridge'

function reload() {
  window.location.reload()
}

const { isDark } = useTheme()
useLocale()

const platformStore = usePlatformStore()
const preferencesStore = usePreferencesStore()
const { isFnos, isUgos } = storeToRefs(platformStore)

watch(
  isUgos,
  (ugos) => {
    document.documentElement.classList.toggle('ugos', ugos)
  },
  { immediate: true },
)

watch(
  isFnos,
  (fnos) => {
    if (!fnos) return
    syncDocumentTitle()
    void initFnosBridge({
      onThemeChange: (theme) => {
        preferencesStore.themeMode = theme
      },
      onLanguageChange: (locale) => {
        preferencesStore.locale = locale
      },
    }).then(() => {
      syncDocumentTitle()
    })
  },
  { immediate: true },
)

watch(
  isDark,
  (dark) => {
    document.documentElement.classList.toggle('dark', dark)
  },
  { immediate: true },
)
</script>

<template>
  <div class="silk-container">
    <Silk
      v-if="isDark"
      :speed="2"
      :scale="1"
      color="#3A4352"
      :noise-intensity="1"
      :rotation="0"
      class="w-full h-full"
    />
    <LightRays
      v-else
      rays-origin="top-left"
      rays-color="#F2F2F2"
      :rays-speed="0.8"
      :light-spread="0.8"
      :ray-length="1.2"
      :follow-mouse="true"
      :mouse-influence="0.2"
      :noise-amount="0.1"
      :distortion="0.05"
      class-name="custom-rays"
    />
  </div>
  <Toast position="bottom-right" />
  <ConfirmDialog />
  <div class="min-h-screen text-slate-800 dark:text-slate-100">
    <main
      v-if="platformStore.ugosBlocked"
      class="flex min-h-screen items-center justify-center p-6"
    >
      <div
        class="max-w-md rounded-lg border border-slate-200/80 bg-white/70 p-6 text-center dark:border-slate-800/80 dark:bg-slate-900/60"
      >
        <h1 class="text-xl font-semibold">{{ $t('meta.appName') }}</h1>
        <p class="mt-3 text-sm" role="status">
          {{ platformStore.ugosError || $t('common.status.loading') }}
        </p>
        <Button
          v-if="platformStore.ugosError"
          class="mt-4"
          icon="pi pi-refresh"
          :label="$t('common.action.refresh')"
          size="small"
          @click="reload"
        />
      </div>
    </main>
    <RouterView v-else />
  </div>
</template>

<style scoped>
.silk-container {
  position: fixed;
  inset: 0;
  width: 100%;
  height: 100vh;
  overflow: hidden;
  z-index: -1;
  pointer-events: none;
}
</style>
