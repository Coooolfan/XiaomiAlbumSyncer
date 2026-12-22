import { ref, type Ref } from 'vue'
import { api } from '@/ApiInstance'
import { i18n } from '@/i18n'
import type { CrontabDto } from '@/__generated/model/dto'
import type { CrontabCreateInput, CrontabUpdateInput } from '@/__generated/model/static'
import { buildSubmitConfig, type LocalCronForm } from '@/utils/crontabForm'
import { formatErrorMessage } from '@/utils/error'

type Crontab = CrontabDto['CrontabController/DEFAULT_CRONTAB']

export type CronActionKind =
  'delete' | 'execute' | 'executeExif' | 'executeRewriteFs' | 'clearHistory'

type ToastLike = {
  add: (options: { severity: string; summary: string; detail?: string; life?: number }) => void
}

type CrontabsStore = {
  createCrontab: (body: CrontabCreateInput) => Promise<unknown>
  updateCrontab: (crontabId: number, body: CrontabUpdateInput) => Promise<unknown>
  deleteCrontab: (crontabId: number) => Promise<void>
}

type UseCronActionsOptions = {
  crontabsStore: CrontabsStore
  toast: ToastLike
  fetchCrontabs: () => Promise<void>
  cronForm: Ref<LocalCronForm>
  isEditing: Ref<boolean>
  editingId: Ref<number | null>
  showCronDialog: Ref<boolean>
  validateCronForm: () => boolean
}

type ActionConfig = {
  run: (crontabId: number) => Promise<unknown>
  successKey: string
  successLife: number
  errorKey: string
  errorLife: number
  includeErrorDetail: boolean
  logLabel: string
}

export function useCronActions(options: UseCronActionsOptions) {
  const {
    crontabsStore,
    toast,
    fetchCrontabs,
    cronForm,
    isEditing,
    editingId,
    showCronDialog,
    validateCronForm,
  } = options

  const saving = ref(false)
  const updatingRow = ref<number | null>(null)
  const activeAction = ref<{ kind: CronActionKind; id: number } | null>(null)
  const actionLoading = ref(false)

  const actionConfigs: Record<CronActionKind, ActionConfig> = {
    delete: {
      run: (crontabId) => crontabsStore.deleteCrontab(crontabId),
      successKey: 'schedule.toast.deleted',
      successLife: 1500,
      errorKey: 'schedule.toast.deleteFailed',
      errorLife: 1800,
      includeErrorDetail: false,
      logLabel: '删除计划任务失败',
    },
    execute: {
      run: (crontabId) => api.crontabController.executeCrontab({ crontabId }),
      successKey: 'schedule.toast.triggered',
      successLife: 2000,
      errorKey: 'schedule.toast.triggerFailed',
      errorLife: 2200,
      includeErrorDetail: true,
      logLabel: '立即执行触发失败',
    },
    executeExif: {
      run: (crontabId) => api.crontabController.executeCrontabExifTime({ crontabId }),
      successKey: 'schedule.toast.exifTriggered',
      successLife: 2000,
      errorKey: 'schedule.toast.triggerFailed',
      errorLife: 2200,
      includeErrorDetail: true,
      logLabel: '立即执行 EXIF 填充失败',
    },
    executeRewriteFs: {
      run: (crontabId) => api.crontabController.executeCrontabRewriteFileSystemTime({ crontabId }),
      successKey: 'schedule.toast.fsRewriteTriggered',
      successLife: 2000,
      errorKey: 'schedule.toast.triggerFailed',
      errorLife: 2200,
      includeErrorDetail: true,
      logLabel: '立即执行文件系统时间重写失败',
    },
    clearHistory: {
      run: (crontabId) => api.crontabController.clearCrontabHistory({ crontabId }),
      successKey: 'schedule.toast.historyCleared',
      successLife: 1800,
      errorKey: 'schedule.toast.clearFailed',
      errorLife: 2200,
      includeErrorDetail: true,
      logLabel: '清理任务历史失败',
    },
  }

  function requestAction(kind: CronActionKind, row: Crontab) {
    activeAction.value = { kind, id: row.id }
  }

  function closeAction() {
    activeAction.value = null
  }

  async function submitCron() {
    if (!validateCronForm()) return
    saving.value = true
    try {
      const { accountId, ...body } = {
        ...cronForm.value,
        config: buildSubmitConfig(cronForm.value),
      }
      if (isEditing.value && editingId.value !== null) {
        await crontabsStore.updateCrontab(editingId.value, body)
        toast.add({
          severity: 'success',
          summary: i18n.global.t('schedule.toast.updated'),
          life: 1600,
        })
      } else {
        await crontabsStore.createCrontab({ ...body, accountId })
        toast.add({
          severity: 'success',
          summary: i18n.global.t('schedule.toast.created'),
          life: 1600,
        })
      }
      showCronDialog.value = false
      await fetchCrontabs()
    } catch (err) {
      console.error('保存计划任务失败', err)
      toast.add({
        severity: 'error',
        summary: i18n.global.t('common.toast.saveFailed'),
        detail: i18n.global.t('schedule.toast.retryLater'),
        life: 2200,
      })
    } finally {
      saving.value = false
    }
  }

  async function toggleEnabled(row: Crontab) {
    updatingRow.value = row.id
    try {
      await crontabsStore.updateCrontab(row.id, {
        name: row.name,
        description: row.description,
        enabled: !row.enabled,
        config: row.config,
        albumIds: row.albumIds,
      })
      toast.add({
        severity: 'success',
        summary: i18n.global.t('schedule.toast.updated'),
        life: 1600,
      })
    } catch (err) {
      console.error('更新启用状态失败', err)
      toast.add({
        severity: 'error',
        summary: i18n.global.t('schedule.toast.updateFailed'),
        life: 1800,
      })
    } finally {
      updatingRow.value = null
    }
  }

  async function confirmAction() {
    if (!activeAction.value) return
    const { kind, id } = activeAction.value
    const cfg = actionConfigs[kind]
    actionLoading.value = true
    try {
      await cfg.run(id)
      toast.add({
        severity: 'success',
        summary: i18n.global.t(cfg.successKey),
        life: cfg.successLife,
      })
      closeAction()
      await fetchCrontabs()
    } catch (err) {
      console.error(cfg.logLabel, err)
      toast.add({
        severity: 'error',
        summary: i18n.global.t(cfg.errorKey),
        detail: cfg.includeErrorDetail ? formatErrorMessage(err) : undefined,
        life: cfg.errorLife,
      })
    } finally {
      actionLoading.value = false
    }
  }

  return {
    saving,
    updatingRow,
    activeAction,
    actionLoading,
    requestAction,
    closeAction,
    submitCron,
    toggleEnabled,
    confirmAction,
  }
}
