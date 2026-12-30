import { computed, onBeforeUnmount, ref, watch, type Ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { storeToRefs } from 'pinia'
import { useToast } from 'primevue/usetoast'
import { api } from '@/ApiInstance'
import { usePlatformStore } from '@/stores/platform'
import {
  authorizeFnosSharedFolder,
  isPathWithinAuthorizedFolders,
  normalizePosixPath,
  pickFnosSharedFolder,
} from '@/utils/fnosBridge'
import { DEFAULT_DOWNLOAD_PATH } from '@/utils/crontabForm'

interface UseFnosTargetPathOptions {
  getTargetPath: () => string
  setTargetPath: (path: string) => void
  isEditing: () => boolean
  visible: () => boolean
  useExpressionPath: Ref<boolean>
}

export function useFnosTargetPath(options: UseFnosTargetPathOptions) {
  const { t, locale } = useI18n()
  const toast = useToast()
  const { isFnos } = storeToRefs(usePlatformStore())

  const sharedFolders = ref<string[]>([])
  const sharedFoldersLoaded = ref(false)
  const pickingFolder = ref(false)
  const authorizingFolder = ref(false)
  const semanticPath = ref<string | null>(null)
  let convertTimer: number | undefined
  let convertSeq = 0

  const displayPath = computed(() => {
    if (semanticPath.value) return semanticPath.value
    const rawPath = options.getTargetPath().trim()
    if (!rawPath) return ''
    if (
      !options.isEditing() &&
      rawPath === DEFAULT_DOWNLOAD_PATH &&
      sharedFoldersLoaded.value &&
      !isPathWithinAuthorizedFolders(rawPath, sharedFolders.value)
    ) {
      return ''
    }
    return rawPath
  })

  const fixedPathUnauthorized = computed(() => {
    if (!isFnos.value || !sharedFoldersLoaded.value || options.useExpressionPath.value) return false
    const rawPath = options.getTargetPath().trim()
    if (!rawPath || !rawPath.startsWith('/') || rawPath.includes('${')) return false
    return !isPathWithinAuthorizedFolders(rawPath, sharedFolders.value)
  })

  async function refreshSharedFolders() {
    if (!isFnos.value) return
    try {
      const resp = await api.fnosController.getSharedFolders()
      sharedFolders.value = [...resp.paths]
      sharedFoldersLoaded.value = resp.available || resp.paths.length > 0
      if (
        !options.isEditing() &&
        !options.useExpressionPath.value &&
        options.getTargetPath() === DEFAULT_DOWNLOAD_PATH &&
        sharedFoldersLoaded.value &&
        !isPathWithinAuthorizedFolders(DEFAULT_DOWNLOAD_PATH, sharedFolders.value)
      ) {
        options.setTargetPath(sharedFolders.value[0] ?? '')
      }
    } catch (error) {
      console.warn('获取飞牛共享授权目录失败:', error)
      sharedFoldersLoaded.value = false
    }
  }

  function clearConvertTimer() {
    if (convertTimer !== undefined) {
      window.clearTimeout(convertTimer)
      convertTimer = undefined
    }
  }

  function schedulePathConvert() {
    clearConvertTimer()
    convertSeq += 1

    if (!isFnos.value || !options.visible() || options.useExpressionPath.value) {
      semanticPath.value = null
      return
    }

    const rawPath = options.getTargetPath().trim()
    if (!rawPath || !rawPath.startsWith('/') || rawPath.includes('${')) {
      semanticPath.value = null
      return
    }

    const normalized = normalizePosixPath(rawPath)
    const reqSeq = convertSeq
    convertTimer = window.setTimeout(async () => {
      try {
        const resp = await api.fnosController.convertPaths({
          body: { paths: [normalized], language: locale.value },
        })
        if (reqSeq !== convertSeq) return
        const matched = resp.items.find((item) => item.path === normalized) ?? resp.items[0]
        semanticPath.value = matched?.semanticPath ?? null
      } catch {
        if (reqSeq === convertSeq) semanticPath.value = null
      }
    }, 250)
  }

  async function runFolderAction<
    T extends { status: 'success' | 'cancel' | 'error'; error?: string },
  >(
    busyFlag: Ref<boolean>,
    action: () => Promise<T>,
    onSuccess?: (result: T) => void | Promise<void>,
    refreshAlways = false,
  ) {
    if (!isFnos.value || busyFlag.value) return
    busyFlag.value = true
    try {
      const result = await action()
      if (refreshAlways) {
        await refreshSharedFolders()
      }
      if (result.status === 'success') {
        await onSuccess?.(result)
      } else if (result.status === 'error') {
        toast.add({
          severity: 'error',
          summary: t('cronform.fnos.authFailed'),
          detail: result.error || t('cronform.fnos.authFailedDetail'),
          life: 3000,
        })
      }
    } finally {
      busyFlag.value = false
    }
  }

  function pickFolder() {
    return runFolderAction(pickingFolder, pickFnosSharedFolder, async (result) => {
      if (!result.paths[0]) return
      options.setTargetPath(result.paths[0])
      await refreshSharedFolders()
      schedulePathConvert()
    })
  }

  function reauthorizePath() {
    const rawPath = options.getTargetPath().trim()
    if (!rawPath) return Promise.resolve()
    return runFolderAction(
      authorizingFolder,
      () => authorizeFnosSharedFolder(normalizePosixPath(rawPath)),
      () => {
        toast.add({
          severity: 'success',
          summary: t('cronform.fnos.authSuccess'),
          life: 2500,
        })
      },
      true,
    )
  }

  function authorizeParentFolder() {
    return runFolderAction(pickingFolder, pickFnosSharedFolder, async () => {
      await refreshSharedFolders()
      toast.add({
        severity: 'success',
        summary: t('cronform.fnos.parentAuthorized'),
        life: 2500,
      })
    })
  }

  function onDialogOpen() {
    if (!isFnos.value) return
    void refreshSharedFolders()
    schedulePathConvert()
  }

  function onDialogClose() {
    clearConvertTimer()
    semanticPath.value = null
  }

  watch(
    [options.getTargetPath, options.useExpressionPath, locale, options.visible, isFnos],
    schedulePathConvert,
  )

  onBeforeUnmount(clearConvertTimer)

  return {
    isFnos,
    pickingFolder,
    authorizingFolder,
    displayPath,
    fixedPathUnauthorized,
    pickFolder,
    reauthorizePath,
    authorizeParentFolder,
    onDialogOpen,
    onDialogClose,
  }
}
