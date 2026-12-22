<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import Dialog from 'primevue/dialog'
import Button from 'primevue/button'
import type { CronActionKind } from '@/composables/useCronActions'

const { t } = useI18n()

const props = defineProps<{
  kind: CronActionKind | null
  loading: boolean
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'confirm'): void
}>()

const dialogConfigs: Record<
  CronActionKind,
  {
    headerKey: string
    messageKey?: string
    appliesToAllFiles?: boolean
    confirmLabelKey: string
    severity: 'danger' | 'warning' | 'info'
  }
> = {
  delete: {
    headerKey: 'schedule.dialog.delete.header',
    messageKey: 'schedule.dialog.delete.message',
    confirmLabelKey: 'common.action.delete',
    severity: 'danger',
  },
  execute: {
    headerKey: 'schedule.dialog.execute.header',
    messageKey: 'schedule.dialog.execute.message',
    confirmLabelKey: 'schedule.dialog.run',
    severity: 'warning',
  },
  executeExif: {
    headerKey: 'schedule.dialog.executeExif.header',
    messageKey: 'schedule.dialog.executeExif.message',
    appliesToAllFiles: true,
    confirmLabelKey: 'schedule.dialog.run',
    severity: 'info',
  },
  executeRewriteFs: {
    headerKey: 'schedule.dialog.executeRewriteFs.header',
    messageKey: 'schedule.dialog.executeRewriteFs.message',
    appliesToAllFiles: true,
    confirmLabelKey: 'schedule.dialog.run',
    severity: 'info',
  },
  clearHistory: {
    headerKey: 'schedule.dialog.clearHistory.header',
    confirmLabelKey: 'schedule.dialog.clear',
    severity: 'danger',
  },
}

const activeConfig = computed(() => (props.kind ? dialogConfigs[props.kind] : null))

const visible = computed({
  get: () => props.kind !== null,
  set: (value: boolean) => {
    if (!value) emit('close')
  },
})
</script>

<template>
  <Dialog
    v-if="activeConfig"
    v-model:visible="visible"
    modal
    :header="t(activeConfig.headerKey)"
    class="w-full sm:w-105"
  >
    <div
      v-if="props.kind === 'clearHistory'"
      class="text-sm text-slate-700 dark:text-slate-200 space-y-2"
    >
      <div>{{ t('schedule.dialog.clearHistory.line1') }}</div>
      <div>{{ t('schedule.dialog.clearHistory.line2') }}</div>
      <div>
        {{ t('schedule.dialog.clearHistory.line3a') }}
        <bold class="text-amber-700 dark:text-amber-400">{{
          t('schedule.dialog.clearHistory.line3b')
        }}</bold>
        {{ t('schedule.dialog.clearHistory.line3c') }}
      </div>
    </div>
    <div v-else class="text-sm text-slate-700 dark:text-slate-200">
      {{ t(activeConfig.messageKey!) }}
      <template v-if="activeConfig.appliesToAllFiles">
        <br />{{ t('schedule.dialog.appliesToAllFiles') }}
      </template>
    </div>

    <template #footer>
      <div class="flex items-center justify-end gap-2 w-full">
        <Button
          :label="t('common.action.cancel')"
          severity="secondary"
          text
          @click="emit('close')"
        />
        <Button
          :label="t(activeConfig.confirmLabelKey)"
          :severity="activeConfig.severity"
          :loading="props.loading"
          @click="emit('confirm')"
        />
      </div>
    </template>
  </Dialog>
</template>
