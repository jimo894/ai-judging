export type RecordData = Record<string, any>
export class ApiError extends Error {
  constructor(message: string, public status: number, public code?: string, public payload?: RecordData) { super(message) }
}
export async function api(path: string, method = 'GET', body?: unknown, extra: Record<string, string> = {}): Promise<any> {
  const headers: Record<string, string> = { ...(body ? { 'Content-Type': 'application/json' } : {}), ...extra }
  // Obtain the current session's token for each mutation, including login and registration.
  // This also handles session rotation and signing in/out in another browser tab.
  if (!['GET', 'HEAD', 'OPTIONS'].includes(method)) {
    const csrf = await api('/auth/csrf')
    headers[csrf.header_name] = csrf.token
  }
  const response = await fetch('/api/v1' + path, { method, credentials: 'same-origin', headers, body: body ? JSON.stringify(body) : undefined })
  if (!response.ok) {
    const error = await response.json().catch(() => ({ message: `请求失败 (${response.status})` }))
    if (response.status === 401 && !path.startsWith('/auth/')) window.dispatchEvent(new Event('session-expired'))
    throw new ApiError(error.message + (error.details?.length ? '\n' + error.details.map((d: RecordData) => `第 ${d.line} 行：${d.message}`).join('\n') : ''), response.status, error.code, error)
  }
  if (response.status === 204) return null
  return response.headers.get('content-type')?.includes('text/html') ? response.text() : response.json()
}
export function download(text: string, filename: string, type = 'text/html;charset=utf-8') {
  const url = URL.createObjectURL(new Blob([text], { type }))
  const link = document.createElement('a'); link.href = url; link.download = filename; link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
