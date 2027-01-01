import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { i18n } from '@/i18n'
import { api } from '@/ApiInstance'
import { usePlatformStore } from '@/stores/platform'
import { useUgosFolders } from '@/stores/ugosFolders'
import type { CrontabDto } from '@/__generated/model/dto'
import {
  createEmptyCronForm,
  DEFAULT_DOWNLOAD_PATH,
  mapCrontabToForm,
  targetBasePath,
  type LocalCronForm,
} from '@/utils/crontabForm'

type Crontab = CrontabDto['CrontabController/DEFAULT_CRONTAB']

function resolveDefaultTimeZone() {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC'
  } catch {
    return 'UTC'
  }
}

export function useCronForm(getDefaultAccountId: () => number) {
  const platformStore = usePlatformStore()
  const defaultTz = resolveDefaultTimeZone()
  const ugosFolders = useUgosFolders()
  const defaultTargetPath = ref(platformStore.isUgos ? '' : DEFAULT_DOWNLOAD_PATH)
  const showCronDialog = ref(false)
  const isEditing = ref(false)
  const editingId = ref<number | null>(null)
  const newCronForm = (accountId: number) =>
    createEmptyCronForm(defaultTz, accountId, defaultTargetPath.value, platformStore.isUgos)
  const cronForm = ref<LocalCronForm>(newCronForm(0))
  const formErrors = ref<Record<string, string>>({})
  const timeZones = ref<string[]>([])
  const targetPathMountWarning = ref(false)
  let mountCheckTimer: number | undefined
  let mountCheckSeq = 0

  // 仅字面目录变化时才需要重新检测，编辑表达式尾部不触发请求
  const mountCheckPath = computed(() => targetBasePath(cronForm.value.config.targetPath))

  function clearMountCheckTimer() {
    if (mountCheckTimer) {
      window.clearTimeout(mountCheckTimer)
      mountCheckTimer = undefined
    }
  }

  function clearMountWarningState() {
    clearMountCheckTimer()
    mountCheckSeq += 1
    targetPathMountWarning.value = false
  }

  function shouldSkipMountCheck(): boolean {
    return platformStore.isNas || !showCronDialog.value || !mountCheckPath.value
  }

  function scheduleTargetPathMountCheck() {
    clearMountCheckTimer()

    if (shouldSkipMountCheck()) {
      clearMountWarningState()
      return
    }

    const requestSeq = ++mountCheckSeq
    mountCheckTimer = window.setTimeout(() => {
      void runTargetPathMountCheck(requestSeq)
    }, 300)
  }

  async function runTargetPathMountCheck(requestSeq: number) {
    if (requestSeq !== mountCheckSeq) return

    if (shouldSkipMountCheck()) {
      if (requestSeq === mountCheckSeq) {
        targetPathMountWarning.value = false
      }
      return
    }

    const path = mountCheckPath.value

    try {
      const response = await api.systemConfigController.checkMountPath({
        body: { path },
      })

      if (requestSeq !== mountCheckSeq) return
      targetPathMountWarning.value = response.inDocker === true && response.mounted === false
    } catch (err) {
      if (requestSeq !== mountCheckSeq) return
      console.warn('检测保存路径挂载状态失败', err)
      targetPathMountWarning.value = false
    }
  }

  async function loadDefaultTargetPath() {
    try {
      const info = await api.systemConfigController.getSystemInfo()
      const resolved = info.defaultDownloadPath?.trim()
      if (!resolved) return
      defaultTargetPath.value = resolved
      if (
        showCronDialog.value &&
        !isEditing.value &&
        cronForm.value.config.targetPath === DEFAULT_DOWNLOAD_PATH
      ) {
        cronForm.value.config = { ...cronForm.value.config, targetPath: resolved }
      }
    } catch (err) {
      console.warn('获取默认下载路径失败', err)
    }
  }

  if (!platformStore.isUgos) void loadDefaultTargetPath()

  function openCreateCron() {
    isEditing.value = false
    editingId.value = null
    cronForm.value = newCronForm(getDefaultAccountId())
    formErrors.value = {}
    showCronDialog.value = true
  }

  function openEditCron(item: Crontab) {
    isEditing.value = true
    editingId.value = item.id
    cronForm.value = mapCrontabToForm(item, defaultTz)
    formErrors.value = {}
    showCronDialog.value = true
  }

  function buildCronFormErrors(): Record<string, string> {
    const errors: Record<string, string> = {}
    if (!cronForm.value.name || cronForm.value.name.trim() === '')
      errors.name = i18n.global.t('cronform.errors.required')
    if (cronForm.value.enabled) {
      if (!cronForm.value.config.expression || cronForm.value.config.expression.trim() === '') {
        errors.expression = i18n.global.t('cronform.errors.required')
      } else {
        const crontabExpression = cronForm.value.config.expression.split(' ')
        if (crontabExpression.length < 6) {
          errors.expression = i18n.global.t('cronform.errors.invalidExpression')
        } else {
          if (crontabExpression[0] === '*') {
            errors.expression = i18n.global.t('cronform.errors.tooFrequentPerSecond')
          } else if (crontabExpression[1] === '*') {
            errors.expression = i18n.global.t('cronform.errors.tooFrequentPerMinute')
          }
        }
      }
      if (!cronForm.value.config.timeZone || cronForm.value.config.timeZone.trim() === '')
        errors.timeZone = i18n.global.t('cronform.errors.requiredSelect')
    }
    const pathValue = cronForm.value.config.targetPath
    if (!pathValue || pathValue.trim() === '')
      errors.targetPath = i18n.global.t('cronform.errors.required')
    else if (platformStore.isUgos && !ugosFolders.authorizedRoot(pathValue))
      errors.targetPath = i18n.global.t('ugos.invalidPath')
    if (!cronForm.value.accountId)
      errors.accountId = i18n.global.t('cronform.errors.requiredSelect')

    return errors
  }

  function validateCronForm(fields?: readonly string[]): boolean {
    const errors = buildCronFormErrors()
    if (!fields) {
      formErrors.value = errors
      return Object.keys(errors).length === 0
    }
    const next = { ...formErrors.value }
    for (const field of fields) {
      if (errors[field]) next[field] = errors[field]
      else delete next[field]
    }
    formErrors.value = next
    return fields.every((field) => !(field in errors))
  }

  function buildTimeZones() {
    const fallbackTimeZones = [
      'UTC',
      'Asia/Shanghai',
      'Asia/Tokyo',
      'Europe/Berlin',
      'America/New_York',
    ]

    try {
      const intl = Intl as unknown as { supportedValuesOf?: (key: 'timeZone') => string[] }
      const list = intl.supportedValuesOf?.('timeZone')
      timeZones.value = list && list.length > 0 ? list : fallbackTimeZones
    } catch {
      timeZones.value = fallbackTimeZones
    }
  }

  watch(
    () => cronForm.value.accountId,
    () => {
      if (!isEditing.value) {
        cronForm.value.albumIds = []
      }
    },
  )

  watch(mountCheckPath, scheduleTargetPathMountCheck)

  watch(showCronDialog, (visible) => {
    if (visible) {
      scheduleTargetPathMountCheck()
      return
    }
    clearMountWarningState()
  })

  onBeforeUnmount(() => {
    clearMountWarningState()
  })

  return {
    showCronDialog,
    isEditing,
    editingId,
    cronForm,
    defaultTargetPath,
    formErrors,
    timeZones,
    targetPathMountWarning,
    openCreateCron,
    openEditCron,
    validateCronForm,
    buildTimeZones,
  }
}
