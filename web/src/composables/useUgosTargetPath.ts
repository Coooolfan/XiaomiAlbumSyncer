import { computed, watch } from 'vue'
import { storeToRefs } from 'pinia'
import { usePlatformStore } from '@/stores/platform'
import { useUgosFolders } from '@/stores/ugosFolders'

interface UseUgosTargetPathOptions {
  getTargetPath: () => string
  setTargetPath: (path: string) => void
  isEditing: () => boolean
  visible: () => boolean
}

export function useUgosTargetPath(options: UseUgosTargetPathOptions) {
  const { isUgos } = storeToRefs(usePlatformStore())
  const ugosFolders = useUgosFolders()
  const ugosRoot = computed(() => ugosFolders.matchedRoot(options.getTargetPath()))
  const validUgosPath = computed(() => !!ugosFolders.authorizedRoot(options.getTargetPath()))

  const ugosSubfolder = computed({
    get: () => {
      const root = ugosRoot.value
      return root ? options.getTargetPath().trimStart().slice(root.length).replace(/^\/+/, '') : ''
    },
    set: (value: string | undefined) => {
      const root = ugosRoot.value
      if (!root) return
      const suffix = (value ?? '').replace(/^\/+/, '')
      options.setTargetPath(suffix ? `${root}/${suffix}` : root)
    },
  })

  function selectUgosFolder(root: string) {
    const current = ugosRoot.value
    const suffix = current ? options.getTargetPath().trim().slice(current.length) : ''
    options.setTargetPath(root + suffix)
  }

  function onDialogOpen() {
    if (isUgos.value) void ugosFolders.refresh()
  }

  watch(
    () => ugosFolders.paths,
    (paths) => {
      if (!isUgos.value || !options.visible() || options.isEditing() || options.getTargetPath())
        return
      if (paths.length === 1 && paths[0]) options.setTargetPath(paths[0])
    },
  )

  return {
    isUgos,
    ugosFolders,
    ugosRoot,
    validUgosPath,
    ugosSubfolder,
    selectUgosFolder,
    onDialogOpen,
  }
}
