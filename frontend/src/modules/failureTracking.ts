import type { RecordData } from '../api'

export const repairStates = {
  PENDING: '待处理', IN_PROGRESS: '修复中', PENDING_VERIFICATION: '待验证', VERIFIED: '已验证', REOPENED: '已重开',
}
export const stateColors = {
  PENDING: 'neutral', IN_PROGRESS: 'info', PENDING_VERIFICATION: 'warning', VERIFIED: 'success', REOPENED: 'danger',
}
export const priorities = { P0: '阻塞演示或关键业务', P1: '核心回答错误', P2: '一般问题' }
export const categories = {
  FACT_ERROR: '事实错误', MISSING_CONDITION: '条件遗漏', FALSE_PROMISE: '错误承诺',
  IMPROPER_REFUSAL: '拒答不当', TOOL_ERROR: '工具使用异常', OTHER: '其他',
}
export type Category = keyof typeof categories
export function categoryLabel(value?: string | null) {
  return value && Object.prototype.hasOwnProperty.call(categories, value) ? categories[value as Category] : '未分类'
}
export function scenarioTags(text: string) {
  return [...new Set(text.split(/[,，]/).map(tag => tag.trim()).filter(Boolean))]
}
export const evidenceLabels = {
  input: '案例输入', actual_answer: '原始回答', reference_answer: '参考答案', pass_criteria: '通过标准', trace: '异常轨迹',
}
export type ReasonEvidence = {
  evidence?: { field: keyof typeof evidenceLabels; quote: string }[]
  checks?: string[]
}
export type ReasonReview = ReasonEvidence & {
  source: string; model?: string; edited: boolean; confirmed_by: string; confirmed_at: string
  original_draft?: string; suggested_category?: Category | null; confirmed_category?: Category | null
  suggested_tags?: string[]; confirmed_tags?: string[]; category_edited?: boolean; tags_edited?: boolean
}
export const actions = {
  ASSIGN: '分派负责人', SET_PRIORITY: '设置优先级', CLASSIFY: '确认分类',
  START: '开始处理', SUBMIT_FIX: '提交修复', REOPEN: '重开案例',
}
export type Action = keyof typeof actions
export const eventNames = {
  ...actions, VERIFICATION_PASS: '验证通过', VERIFICATION_FAIL: '验证失败', REGRESSION_FAIL: '回归失败并重开',
  BASIS_CHANGED: '验证依据变化',
}
export const effects = {
  VERIFICATION_PASS: '验证通过', VERIFICATION_FAIL: '验证失败，返回修复中', REGRESSION_FAIL: '回归失败，案例已重开',
  LATE: '较早的测试，仅留历史', UNVERIFIED_VERSION: '版本未核实，仅留历史', VERSION_MISMATCH: '版本不符，仅留历史',
}
export type VerificationTarget = { round_id: string; target_agent_id: string; target_version: string }
export type Answer = { id: string; actual_output: string; actual_version?: string }
export type BatchAnswer = Answer & Partial<VerificationTarget> & { failure_case_id: string; agent_name: string }
export type RepairStatus = keyof typeof repairStates
export type TrackingSummary = {
  repair_status: RepairStatus
  assignee_id: string | null
  priority: keyof typeof priorities | null
  category: Category | null
  scenario_tags?: string[]
  target_agent_id: string | null
  target_version: string | null
  round_id: string | null
  verified_retest_id: string | null
  last_tested_at: string | null
  basis_changed: boolean
}
export type Tracking = TrackingSummary & {
  fix_note: string | null; last_retest_id: string | null; round_started_at: string | null; revision: number
}
export type TrackingEvent = {
  id: string; revision: number; action: keyof typeof eventNames; actor: string; created_at: string; round_id: string | null
  before: Record<string, string | string[] | null>; after: Record<string, string | string[] | null>
  reason: string | null; retest_id: string | null
}
export type TrackingDetail = {
  tracking: Tracking; events: TrackingEvent[]; allowed_actions: Action[]; assignees: string[]
}
import { agentSource } from './agentSources'
export function agentName(agents: RecordData[], id: string | null) {
  const a = agents.find(agent => agent.id === id)
  return a ? a.name + ' · ' + agentSource(a.adapter) + ' · v' + a.version : id || '未指定'
}
