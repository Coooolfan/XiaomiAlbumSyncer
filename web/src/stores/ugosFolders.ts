import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { getUgosSharedFolders } from '@/ApiInstance'

export const useUgosFolders = defineStore('ugosFolders', () => {
  const paths = ref<string[]>([])
  const labels = ref<Record<string, string>>({})
  const options = computed(() =>
    paths.value.map((path) => ({ path, label: labels.value[path] || path })),
  )
  const loading = ref(false)
  const failed = ref(false)

  async function refresh() {
    if (loading.value) return
    loading.value = true
    failed.value = false
    try {
      const response = await getUgosSharedFolders()
      labels.value = response.labels ?? {}
      paths.value = response.paths
        .map((path) => path.replace(/\/+$/, ''))
        .filter((path) => path.startsWith('/'))
    } catch {
      paths.value = []
      failed.value = true
    } finally {
      loading.value = false
    }
  }

  function matchedRoot(path: string) {
    const target = path.trim()
    return paths.value.find((root) => target === root || target.startsWith(`${root}/`))
  }

  function authorizedRoot(path: string) {
    if (
      loading.value ||
      path
        .trim()
        .split('/')
        .some((part) => part === '..' || part === '.')
    )
      return undefined
    return matchedRoot(path)
  }

  return { paths, options, loading, failed, refresh, matchedRoot, authorizedRoot }
})
