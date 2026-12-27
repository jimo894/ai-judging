import { spawn, spawnSync } from 'node:child_process'
import { existsSync, mkdirSync, rmSync, watchFile, unwatchFile } from 'node:fs'
import { createServer } from 'node:net'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { setTimeout as delay } from 'node:timers/promises'

const root = fileURLToPath(new URL('../', import.meta.url))
const dir = join(root, '.tools', 'reason-ai')
const server = join(dir, 'runtime', 'llama-server.exe')
const model = 'qwen2.5-1.5b-instruct'
const weights = `${model}-q4_k_m.gguf`
const jar = join(root, 'backend', 'target', 'agentlens.jar')
const host = '127.0.0.1'
const port = Number(process.env.SERVER_PORT || 8080)
const endpoint = `http://${host}:18980`
const controller = new AbortController()
const stopFile = join(root, 'logs', 'stop-local-ai.request')

// Oracle's Windows javapath launcher can leave a second JVM running after shutdown.
function javaExecutable() {
  const java = process.env.JAVA_HOME && join(process.env.JAVA_HOME, 'bin', 'java.exe')
  if (java && existsSync(java)) return java
  const info = spawnSync('java', ['-XshowSettings:properties', '-version'], {encoding: 'utf8', windowsHide: true})
  const home = info.stderr?.match(/^\s*java\.home = (.+)$/m)?.[1].trim()
  if (!home) throw new Error('未找到 Java，请检查 java -version。')
  return join(home, 'bin', 'java.exe')
}

function checkPort(number) {
  return new Promise((resolve, reject) => {
    const socket = createServer()
    socket.once('error', () => reject(new Error(`端口 ${number} 不可用，请先关闭旧服务。`)))
    socket.listen(number, host, () => socket.close(resolve))
  })
}

function launch(file, args, cwd, env = process.env) {
  const proc = spawn(file, args, { cwd, env, stdio: 'inherit', windowsHide: true, signal: controller.signal })
  proc.on('error', error => {
    if (error.name !== 'AbortError') {
      console.error(error.message)
      process.exitCode = 1
      controller.abort()
    }
  })
  return proc
}

async function start() {
  if (!existsSync(jar)) throw new Error('请先运行 scripts/build.ps1 构建项目。')
  if (!existsSync(server) || !existsSync(join(dir, weights))) throw new Error('缺少本地模型或运行程序，请查看 docs/local-ai.md。')
  if (port === 18980) throw new Error('应用端口不能与模型端口相同。')
  await checkPort(port)
  await checkPort(18980)
  const java = javaExecutable()
  mkdirSync(join(root, 'logs'), {recursive: true})
  rmSync(stopFile, {force: true})
  watchFile(stopFile, {interval: 500}, stat => {
    if (stat.isFile()) controller.abort()
  })
  console.log('正在加载本地千问模型…')
  const engine = launch(server, ['-m', weights, '--host', host, '--port', '18980', '--alias', model,
    '-ngl', '99', '-c', '8192', '-np', '1', '--no-context-shift', '--temp', '0', '--no-webui'], dir)
  const deadline = Date.now() + 60000
  while (!controller.signal.aborted) {
    if (engine.exitCode !== null || Date.now() > deadline) throw new Error('模型启动失败，请检查上方日志。')
    const health = await fetch(endpoint + '/health', {signal: AbortSignal.timeout(1500)}).catch(() => null)
    if (health?.ok && (await health.json()).status === 'ok') break
    await delay(500)
  }
  if (controller.signal.aborted) return
  console.log(`本地模型已就绪：${model}。项目启动后请打开 http://${host}:${port}，按 Ctrl+C 停止。`)
  const app = launch(java, ['-jar', jar, `--server.port=${port}`], root, {
    ...process.env, AGENT_LOCAL_QWEN_ENDPOINT: endpoint + '/v1/chat/completions',
    REASON_AI_ENDPOINT: endpoint + '/v1/chat/completions', REASON_AI_MODEL: model, REASON_AI_KEY: ''
  })
  engine.on('exit', () => {
    if (!controller.signal.aborted) console.error('模型服务已退出，手工录入仍可用。请重启本地 AI 版。')
  })
  await new Promise(resolve => app.once('close', resolve))
  if (app.exitCode) process.exitCode = app.exitCode
}
process.on('SIGINT', () => controller.abort())
try { await start() } catch (error) {
  console.error(error.message)
  process.exitCode = 1
} finally {
  unwatchFile(stopFile)
  controller.abort()
}
