<script setup lang="ts">
import { computed, defineAsyncComponent, ref, watch, type Component } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { storeToRefs } from 'pinia'
import {
  DEFAULT_SETTING_SECTION,
  getVisibleSettingSectionGroups,
  getVisibleSettingSectionItems,
  getVisibleSettingSectionKeys,
} from '@/utils/settingSections'
import { usePlatformStore } from '@/stores/platform'
import SystemConfigCard from '@/components/settings/SystemConfigCard.vue'

const route = useRoute()
const router = useRouter()
const { t } = useI18n()
const { gatewayAuth, isFnos } = storeToRefs(usePlatformStore())

const visibleGroups = computed(() =>
  getVisibleSettingSectionGroups(gatewayAuth.value, isFnos.value),
)
const visibleItems = computed(() => getVisibleSettingSectionItems(gatewayAuth.value, isFnos.value))
const visibleKeys = computed(() => getVisibleSettingSectionKeys(gatewayAuth.value, isFnos.value))

const sectionComponents: Record<string, Component> = {
  system: SystemConfigCard,
  appearance: defineAsyncComponent(() => import('@/components/settings/AppearanceCard.vue')),
  notify: defineAsyncComponent(() => import('@/components/settings/NotifyConfigCard.vue')),
  accounts: defineAsyncComponent(() => import('@/components/settings/PassTokenCard.vue')),
  password: defineAsyncComponent(() => import('@/components/settings/PasswordCard.vue')),
  passkey: defineAsyncComponent(() => import('@/components/settings/PasskeyCard.vue')),
  oidc: defineAsyncComponent(() => import('@/components/settings/OidcCard.vue')),
  mcp: defineAsyncComponent(() => import('@/components/settings/McpTokenCard.vue')),
  import: defineAsyncComponent(() => import('@/components/settings/ImportV2Card.vue')),
  about: defineAsyncComponent(() => import('@/components/settings/OpenSourceCard.vue')),
}

const activeKey = ref<string>(
  visibleKeys.value.has(String(route.query.section))
    ? String(route.query.section)
    : DEFAULT_SETTING_SECTION,
)

const activeComponent = computed(() => sectionComponents[activeKey.value] ?? SystemConfigCard)

const activeSection = computed(() => {
  for (const group of visibleGroups.value) {
    const item = group.items.find((i) => i.key === activeKey.value)
    if (item) return { item, groupLabelKey: group.labelKey }
  }
  return { item: visibleItems.value[0], groupLabelKey: visibleGroups.value[0].labelKey }
})

function select(key: string) {
  if (!visibleKeys.value.has(key)) return
  activeKey.value = key
}

watch(visibleKeys, (keys) => {
  if (!keys.has(activeKey.value)) {
    activeKey.value = DEFAULT_SETTING_SECTION
  }
})

watch(activeKey, (key) => {
  if (route.query.section !== key) {
    router.replace({ query: { ...route.query, section: key } })
  }
})

watch(
  () => route.query.section,
  (section) => {
    const key = String(section ?? '')
    if (visibleKeys.value.has(key)) {
      if (key !== activeKey.value) {
        activeKey.value = key
      }
    } else if (key && activeKey.value !== DEFAULT_SETTING_SECTION) {
      activeKey.value = DEFAULT_SETTING_SECTION
    } else if (key) {
      router.replace({ query: { ...route.query, section: DEFAULT_SETTING_SECTION } })
    }
  },
)
</script>

<template>
  <div class="mx-auto max-w-4xl px-4 py-6 sm:px-6">
    <div class="min-w-0">
      <h1 class="truncate text-xl font-semibold tracking-tight text-slate-800 dark:text-slate-100">
        {{ t(activeSection.item.labelKey) }}
      </h1>
      <p class="mt-1 text-sm text-slate-500 dark:text-slate-400">
        {{ t('nav.settings') }} · {{ t(activeSection.groupLabelKey) }}
      </p>
    </div>

    <!-- Mobile section picker -->
    <div class="mt-5 w-full overflow-x-auto md:hidden">
      <div class="flex gap-1">
        <button
          v-for="item in visibleItems"
          :key="item.key"
          type="button"
          class="shrink-0 rounded-md px-2.5 py-1.5 text-[14px] transition-colors"
          :class="
            item.key === activeKey
              ? 'bg-slate-200/70 text-slate-900 dark:bg-slate-700/60 dark:text-slate-100 font-medium'
              : 'text-slate-500 dark:text-slate-400'
          "
          @click="select(item.key)"
        >
          {{ t(item.labelKey) }}
        </button>
      </div>
    </div>

    <!-- Active section -->
    <div
      class="mt-5 min-w-0 rounded-lg border border-slate-200/80 bg-white/70 p-5 backdrop-blur-sm dark:border-slate-800/80 dark:bg-slate-900/60"
    >
      <component :is="activeComponent" :key="activeKey" />
    </div>
  </div>
</template>
