import { ref, type Ref } from 'vue'

export type FetchOptions = { force?: boolean }

export function useAsyncList<T>(
  loader: () => Promise<ReadonlyArray<T>>,
  transform?: (list: ReadonlyArray<T>) => ReadonlyArray<T>,
) {
  const items = ref<ReadonlyArray<T>>([]) as Ref<ReadonlyArray<T>>
  const loading = ref(false)
  const loaded = ref(false)
  const error = ref<unknown | null>(null)

  async function fetch(options: FetchOptions = {}) {
    if (loaded.value && !options.force) return items.value
    loading.value = true
    error.value = null
    try {
      const list = await loader()
      items.value = transform ? transform(list) : list
      loaded.value = true
      return items.value
    } catch (err) {
      error.value = err
      throw err
    } finally {
      loading.value = false
    }
  }

  function refresh() {
    return fetch({ force: true })
  }

  function reset() {
    items.value = []
    loaded.value = false
    error.value = null
  }

  return { items, loading, loaded, error, fetch, refresh, reset }
}
