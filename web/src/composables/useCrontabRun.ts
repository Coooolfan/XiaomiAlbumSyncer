import { computed, onUnmounted, ref, watch } from 'vue'
import { api } from '@/ApiInstance'
import type { CrontabDto } from '@/__generated/model/dto'
import type { CrontabCurrentStats, CrontabHistoryGroup } from '@/__generated/model/static'

type Crontab = CrontabDto['CrontabController/DEFAULT_CRONTAB']

export const HISTORY_PAGE_SIZE = 6
const RETRY_DELAYS = [800, 2500]

export function useCrontabRun(
  props: { crontab: Crontab; expanded?: boolean; pageVisible: boolean },
  refreshList: () => void,
) {
  const lastHistory = computed(() =>
    props.crontab.histories.reduce<Crontab['histories'][number] | undefined>(
      (last, h) => (!last || h.startTime > last.startTime ? h : last),
      undefined,
    ),
  )
  const historyGroups = ref<ReadonlyArray<CrontabHistoryGroup>>([])
  const historyGroupsTotal = ref(0)
  const historyPageIndex = ref(0)
  const historyTotalPages = computed(() =>
    Math.max(1, Math.ceil(historyGroupsTotal.value / HISTORY_PAGE_SIZE)),
  )
  const historyLoading = ref(false)
  const historyError = ref(false)
  const selectedHistory = ref<CrontabHistoryGroup | null>(null)
  const currentStats = ref<CrontabCurrentStats | null>(null)
  const jvmMode = ref<string>()
  const lastFetchTime = ref(0)
  const now = ref(Date.now())
  const running = computed(
    () => props.crontab.running || historyGroups.value.some((g) => g.running && !g.endTime),
  )

  let historyRequestSeq = 0
  let historyTimer: number | undefined

  // 仅在服务端未提供分组运行标记时，才用同一执行 ID 的实时数据补充。
  function resolveGroup(g: CrontabHistoryGroup) {
    if (g.endTime || g.running != null) return g
    const activeId =
      currentStats.value?.historyId ?? (props.crontab.running ? lastHistory.value?.id : undefined)
    return activeId === g.historyId ? { ...g, running: true } : g
  }

  function updateSelection() {
    const selected = selectedHistory.value
    if (!selected) return
    const group = historyGroups.value.find((g) => g.historyId === selected.historyId)
    if (group?.runCount === 1) {
      selectedHistory.value = group
      return
    }
    // 零资产执行结束后可能被折叠，也可能因新执行被挤出本页。保留原始开始时间。
    const record = props.crontab.histories.find((h) => h.id === selected.historyId)
    const endTime = record?.endTime ?? group?.endTime
    if (endTime) {
      selectedHistory.value = {
        ...selected,
        endTime,
        running: false,
        detailsCount: record?.detailsCount ?? 0,
        failedDetailsCount: record?.failedDetailsCount ?? 0,
      }
    } else if (!selected.endTime) {
      selectedHistory.value = { ...selected, running: undefined }
    }
  }

  async function loadHistoryGroups(retry = 0, settling = false) {
    if (!props.expanded || !props.pageVisible) return
    clearTimeout(historyTimer)
    const seq = ++historyRequestSeq
    const pageIndex = historyPageIndex.value
    historyLoading.value = true
    let retryNeeded = false
    try {
      const page = await api.crontabController.listCrontabHistoryGroups({
        crontabId: props.crontab.id,
        pageIndex,
        pageSize: HISTORY_PAGE_SIZE,
      })
      if (seq !== historyRequestSeq) return
      historyError.value = false
      historyGroupsTotal.value = page.totalRowCount
      if (pageIndex >= historyTotalPages.value) {
        historyPageIndex.value = historyTotalPages.value - 1
        return
      }
      const latest = pageIndex === 0 ? page.rows[0] : undefined
      const previous = historyGroups.value[0]
      const stopped =
        previous?.running && latest?.historyId === previous.historyId && latest.running === false
      if (stopped) {
        settling = true
        retry = 0
      }
      // 任务退出和结束时间写入可能先后到达，短暂等待后再判定是否中断。
      retryNeeded =
        !page.rows.length || !!(settling && latest && !latest.endTime && !latest.running)
      historyGroups.value = page.rows.map((g) =>
        g === latest && retryNeeded && retry < RETRY_DELAYS.length
          ? { ...g, running: undefined }
          : resolveGroup(g),
      )
      updateSelection()
      const started = latest?.running && !latest.endTime && !previous?.running
      if ((started && !props.crontab.running) || (stopped && props.crontab.running)) refreshList()
    } catch {
      if (seq !== historyRequestSeq) return
      historyError.value = true
      retryNeeded = true
    } finally {
      if (seq === historyRequestSeq) {
        historyLoading.value = false
        const delay = retryNeeded ? RETRY_DELAYS[retry] : undefined
        if (delay != null) {
          historyTimer = window.setTimeout(() => loadHistoryGroups(retry + 1, settling), delay)
        } else if (running.value && (pageIndex === 0 || selectedHistory.value?.running)) {
          historyTimer = window.setTimeout(
            () => loadHistoryGroups(retryNeeded ? RETRY_DELAYS.length : 0),
            5000,
          )
        }
      }
    }
  }

  function cancelHistory() {
    historyRequestSeq++
    clearTimeout(historyTimer)
    historyLoading.value = false
  }

  watch(
    [
      () => props.pageVisible,
      () => props.expanded,
      historyPageIndex,
      () => props.crontab.running,
      () => lastHistory.value?.id,
      () => lastHistory.value?.endTime,
      () => (props.crontab.running ? undefined : lastHistory.value?.detailsCount),
      () => (props.crontab.running ? undefined : lastHistory.value?.failedDetailsCount),
    ],
    ([visible, expanded, page, active], [, , oldPage, wasActive]) => {
      cancelHistory()
      if (!expanded || oldPage !== page) {
        historyGroups.value = []
        historyError.value = false
        selectedHistory.value = null
      }
      if (expanded && visible) void loadHistoryGroups(0, !!wasActive && !active)
    },
    { immediate: true },
  )
  onUnmounted(cancelHistory)

  function gotoHistoryPage(delta: number) {
    const next = historyPageIndex.value + delta
    if (next >= 0 && next < historyTotalPages.value) historyPageIndex.value = next
  }

  // 运行时串行采样。空闲时仅在展开时读取一次 JVM 模式，并检查是否刚开始执行。
  watch(
    [running, () => props.pageVisible, () => props.expanded],
    ([active, visible, expanded], [wasActive], onCleanup) => {
      if (!active) {
        currentStats.value = null
        lastFetchTime.value = 0
      }
      if (!visible || (!active && (!expanded || wasActive))) return
      let stopped = false
      let rechecking = false
      let timer: number | undefined
      const clock =
        active && expanded
          ? window.setInterval(() => {
              now.value = Date.now()
            }, 1000)
          : undefined
      onCleanup(() => {
        stopped = true
        clearTimeout(timer)
        clearInterval(clock)
      })
      async function sample() {
        try {
          const stats = await api.crontabController.getCrontabCurrentStats({
            crontabId: props.crontab.id,
          })
          if (stopped) return
          if (stats?.jvmMode) jvmMode.value = stats.jvmMode
          if (stats?.ts || stats?.historyId != null) {
            const changed =
              currentStats.value?.historyId != null &&
              stats.historyId !== currentStats.value.historyId
            rechecking = false
            currentStats.value = stats
            now.value = lastFetchTime.value = Date.now()
            if (!active || changed) refreshList()
            if (changed && !historyLoading.value) void loadHistoryGroups()
          } else if (active && !rechecking) {
            rechecking = true
            currentStats.value = null
            lastFetchTime.value = 0
            refreshList()
          }
        } catch (error) {
          if (!stopped && active && !rechecking) {
            rechecking = true
            console.debug('Failed to fetch stats', error)
            refreshList()
          }
        } finally {
          if (!stopped && active) timer = window.setTimeout(sample, expanded ? 2000 : 5000)
        }
      }
      void sample()
    },
    { immediate: true },
  )

  return {
    lastHistory,
    historyGroups,
    historyGroupsTotal,
    historyPageIndex,
    historyTotalPages,
    historyLoading,
    historyError,
    selectedHistory,
    running,
    currentStats,
    jvmMode,
    lastFetchTime,
    now,
    gotoHistoryPage,
    loadHistoryGroups,
  }
}
