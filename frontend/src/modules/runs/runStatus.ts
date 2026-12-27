export type RunStatusLevel = 'neutral' | 'info' | 'warning'

export interface RunStatusInput {
  status?: string | null
  requestCount?: number | null
  maxRequests?: number | null
  cancelRequested?: boolean | null
}

export interface RunStatusMessage {
  title: string
  description: string
  level: RunStatusLevel
}

export interface RunStatusGuide extends RunStatusMessage {
  budget: RunStatusMessage
}

function describeStatus(input: Readonly<RunStatusInput>): RunStatusMessage {
  // 终态先于取消标记：已经结束的批次不再显示“等待收尾”。
  switch (input.status) {
    case 'CANCELLED':
      return {
        title: '已取消',
        description: '本批次已结束。取消不代表此前完成的调用结果被删除，请查看案例结果。',
        level: 'neutral',
      }
    case 'COMPLETED_WITH_ERRORS':
      return {
        title: '已完成 · 含执行异常',
        description: '本批次已结束，存在执行状态不是“调用成功”的案例，请查看具体执行状态和原因。这不等于全部业务失败。',
        level: 'warning',
      }
    case 'COMPLETED':
      return {
        title: '已完成',
        description: '本批次已结束，各案例的调用执行成功；回答是否符合要求，请查看业务判定。',
        level: 'neutral',
      }
  }

  if (input.status !== 'QUEUED' && input.status !== 'RUNNING') {
    const status = typeof input.status === 'string' ? input.status.trim() : ''
    return {
      title: '状态暂无法识别',
      description: status
        ? `当前状态为“${status}”，暂无法解释其含义，请刷新后查看。`
        : '当前未提供批次状态，请刷新后查看。',
      level: 'warning',
    }
  }

  if (input.cancelRequested === true) {
    return {
      title: '已请求取消 · 等待收尾',
      description: '系统将停止为待执行案例发起新调用；已经开始的调用可能继续收尾，已完成结果会保留。请以批次最终状态为准。',
      level: 'warning',
    }
  }

  const cancellationNote = input.cancelRequested === false
    ? ''
    : ' 当前未提供有效的取消请求标记，无法确认是否已请求取消。'
  return input.status === 'QUEUED'
    ? {
        title: '排队中',
        description: '批次处于排队状态，等待后台调度处理。取消请求或请求预算用尽可能阻止调用。' + cancellationNote,
        level: 'info',
      }
    : {
        title: '运行中',
        description: '批次正在处理，可能仍有待执行、调用中或等待重试的案例；运行中不等于业务通过。' + cancellationNote,
        level: 'info',
      }
}

function isRequestCount(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
}

function describeBudget(input: Readonly<RunStatusInput>): RunStatusMessage {
  const { requestCount, maxRequests, status } = input
  if (!isRequestCount(requestCount) || !isRequestCount(maxRequests) || maxRequests === 0) {
    return {
      title: '请求预算信息不完整',
      description: '暂无法显示完整的请求预算使用情况。',
      level: 'warning',
    }
  }

  const exhausted = requestCount >= maxRequests
  // 只有确认仍在排队或运行时，才说明后续调用与收尾行为。
  const pendingNote = exhausted && (status === 'QUEUED' || status === 'RUNNING')
    ? ' 待执行案例不会再发起调用；已有调用可能仍在收尾。'
    : ''
  return {
    title: exhausted ? '请求预算已用尽' : '请求预算',
    description: `已使用 ${requestCount} / ${maxRequests} 次请求预算。重试也会消耗次数；这不是金额或案例完成进度。${pendingNote}`,
    level: exhausted ? 'warning' : 'neutral',
  }
}

/** 只解释批次字段；不推断单条调用状态或业务判定，不修改输入。 */
export function getRunStatusGuide(input: Readonly<RunStatusInput> = {}): RunStatusGuide {
  return { ...describeStatus(input), budget: describeBudget(input) }
}
