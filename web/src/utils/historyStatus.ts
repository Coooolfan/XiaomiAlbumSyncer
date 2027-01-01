export type HistoryRunStatusKind =
  'running' | 'completed' | 'partial' | 'failed' | 'interrupted' | 'unknown'

export interface HistoryRunStatusInput {
  endTime?: string | null
  running?: boolean
  detailsCount: number
  failedDetailsCount?: number
}

export interface HistoryRunStatusMeta {
  kind: HistoryRunStatusKind
  labelKey: `schedule.status.${HistoryRunStatusKind}`
  severity: 'info' | 'success' | 'warn' | 'danger' | 'secondary'
  dotClass: string
  textClass: string
}

export function resolveHistoryRunStatus(input: HistoryRunStatusInput): HistoryRunStatusMeta {
  if (!input.endTime) {
    if (input.running) {
      return {
        kind: 'running',
        labelKey: 'schedule.status.running',
        severity: 'info',
        dotClass: 'bg-blue-500',
        textClass: 'text-blue-700 dark:text-blue-400',
      }
    }
    if (input.running === false) {
      return {
        kind: 'interrupted',
        labelKey: 'schedule.status.interrupted',
        severity: 'warn',
        dotClass: 'bg-amber-500',
        textClass: 'text-amber-700 dark:text-amber-400',
      }
    }
    return {
      kind: 'unknown',
      labelKey: 'schedule.status.unknown',
      severity: 'secondary',
      dotClass: 'bg-slate-400',
      textClass: 'text-slate-500 dark:text-slate-400',
    }
  }

  const failed = input.failedDetailsCount ?? 0
  if (failed > 0) {
    if (input.detailsCount > 0 && failed >= input.detailsCount) {
      return {
        kind: 'failed',
        labelKey: 'schedule.status.failed',
        severity: 'danger',
        dotClass: 'bg-red-500',
        textClass: 'text-red-700 dark:text-red-400',
      }
    }
    return {
      kind: 'partial',
      labelKey: 'schedule.status.partial',
      severity: 'warn',
      dotClass: 'bg-amber-500',
      textClass: 'text-amber-700 dark:text-amber-400',
    }
  }

  return {
    kind: 'completed',
    labelKey: 'schedule.status.completed',
    severity: 'success',
    dotClass: 'bg-emerald-500',
    textClass: 'text-emerald-700 dark:text-emerald-400',
  }
}
