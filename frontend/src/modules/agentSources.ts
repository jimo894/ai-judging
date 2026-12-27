const names: Record<string, string> = {
  MOCK: '模拟 Agent', SIMULATED: '模拟运行', HTTP: '外部 HTTP', EXTERNAL: '外部 HTTP',
  LOCAL_QWEN: '本地千问', MANUAL: '手动录入',
}
export const agentSource = (value?: string) => (value && names[value]) || '来源未知'
