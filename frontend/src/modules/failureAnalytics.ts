export const metrics = {
  TOTAL: '案例总数', PENDING_CONFIRMATION: '待确认', MISSING_CRITERIA: '缺少通过标准',
  UNTESTED: '可复测但未测', BASIS_CHANGED: '依据已变化', LATEST_PASS: '最近通过', LATEST_FAIL: '最近失败',
  PENDING_VERIFICATION: '待验证', VERIFIED: '已验证', REOPENED: '已重开', UNASSIGNED: '未分配',
}
export type Metric = keyof typeof metrics

export function newAnalyticsView() {
  return {
    date_from: '', date_to: '', source_type: '', status: '',
    priority: '', assignee_id: '', category: '', unresolved: false,
    days: 7, metric: 'TOTAL' as Metric, page: 1, series: 'count' as 'count' | 'verified' | 'reopened',
  }
}
export type AnalyticsView = ReturnType<typeof newAnalyticsView>
