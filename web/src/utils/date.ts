export function formatDateTime(timestamp: number | null | undefined, locale: string): string {
  if (!timestamp) return '-'
  return new Date(timestamp).toLocaleString(locale, {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  })
}
