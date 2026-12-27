import { spawn, spawnSync } from 'node:child_process'
import { closeSync, existsSync, mkdtempSync, openSync } from 'node:fs'
import { createServer } from 'node:net'
import { basename, join } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('../../', import.meta.url))
const jar = join(root, 'backend', 'target', 'agentlens.jar')
const modelDir = join(root, '.tools', 'reason-ai')
const engine = join(modelDir, 'runtime', 'llama-server.exe')
const model = 'qwen2.5-1.5b-instruct'
const weights = model + '-q4_k_m.gguf'
const host = '127.0.0.1'
const password = 'Demo2026!'
const children = new Set()
let interrupted = false

function freePort() {
  return new Promise((resolve, reject) => {
    const server = createServer()
    server.once('error', reject)
    server.listen(0, host, () => {
      const { port } = server.address()
      server.close(() => resolve(port))
    })
  })
}

function launch(file, args, cwd, log, env = process.env) {
  if (interrupted) throw new Error('演示已中断')
  const fd = openSync(log, 'a')
  let proc
  try {
    proc = spawn(file, args, { cwd, env, stdio: ['ignore', fd, fd], windowsHide: true })
  } finally { closeSync(fd) }
  children.add(proc)
  proc.finished = new Promise(resolve => proc.once('close', () => {
    children.delete(proc)
    resolve()
  }))
  proc.once('error', error => { proc.failure = error })
  return proc
}

async function ready(proc, url, status) {
  for (let i = 0; i < 120; i++) {
    if (proc.failure) throw proc.failure
    if (!children.has(proc) || interrupted) break
    try {
      const response = await fetch(url, { signal: AbortSignal.timeout(1500) })
      if (response.ok && (await response.json()).status === status) return
    } catch { /* The process is still starting. */ }
    await delay(500)
  }
  throw new Error('本机服务未就绪，请检查运行目录中的日志 ' + url)
}

async function stop(proc) {
  if (children.has(proc)) proc.kill()
  await proc.finished
}
const stopAll = () => Promise.all([...children].map(stop))
for (const event of ['SIGINT', 'SIGTERM']) process.once(event, () => {
  interrupted = true
  void stopAll()
})

async function main(mode) {
  if (!['--verify', '--live', '--regression'].includes(mode)) throw new Error('请选择 --verify、--live 或 --regression')
  if (!existsSync(jar)) throw new Error('请先运行 scripts/build.ps1 构建应用。')
  if (!existsSync(engine) || !existsSync(join(modelDir, weights))) throw new Error('缺少本机千问模型或运行程序，请查看 docs/local-ai.md。')
  const info = spawnSync('java', ['-XshowSettings:properties', '-version'], { encoding: 'utf8', windowsHide: true })
  const home = info.stderr?.match(/^\s*java\.home = (.+)$/m)?.[1].trim()
  if (!home) throw new Error('未找到 Java，请检查 java -version。')
  const dir = mkdtempSync(join(root, '.tools', 'competition-'))
  console.log('本次独立运行目录', dir)
  const modelPort = await freePort()
  const endpoint = 'http://' + host + ':' + modelPort
  const llm = launch(engine, ['-m', weights, '--host', host, '--port', String(modelPort), '--alias', model,
    '-ngl', '99', '-c', '8192', '--temp', '0', '--no-webui'], modelDir, join(dir, 'model.log'))
  await ready(llm, endpoint + '/health', 'ok')
  const port = await freePort()
  const baseURL = 'http://' + host + ':' + port
  // A new directory for each run. Only the two restarts within this run reuse its file.
  const db = 'jdbc:h2:file:./.tools/' + basename(dir) + '/db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0'
  let app
  async function start() {
    if (app) await stop(app)
    app = launch(join(home, 'bin', 'java.exe'), [
      '-jar', jar, '--server.port=' + port, '--server.address=' + host, '--spring.datasource.url=' + db,
      '--agentlens.reason.endpoint=' + endpoint + '/v1/chat/completions', '--agentlens.reason.model=' + model,
      '--agentlens.reason.key=', '--agentlens.demo=true', '--agentlens.worker-enabled=true',
      '--agentlens.mock-delay-ms=' + (mode === '--regression' ? 600 : 160), '--agentlens.password=' + password,
    ], root, join(dir, 'app.log'))
    await ready(app, baseURL + '/api/v1/health', 'UP')
    await delay(800)
    console.log('AgentLens', baseURL, 'PID', app.pid)
    return app.pid
  }
  const pid = await start()
  if (mode === '--live') {
    console.log('请在浏览器隐私窗口打开上方网址，账号 admin / developer / reviewer，密码 ' + password)
    console.log('每次启动使用新演示库。回到此窗口按回车关闭服务。')
    const enter = new Promise(resolve => process.stdin.once('data', () => resolve('stop')))
    const result = await Promise.race([app.finished, llm.finished, enter])
    process.stdin.pause()
    if (!interrupted && result !== 'stop') throw new Error('演示服务已意外退出，请查看本次运行日志。')
  } else if (mode === '--regression') {
    const log = join(dir, 'playwright.log')
    console.log('正在运行完整浏览器回归，进度见', log)
    const suite = launch(process.execPath, [
      'node_modules/@playwright/test/cli.js', 'test', '--timeout=115000', '--reporter=list,json',
      '--output=' + join(dir, 'results'),
    ], join(root, 'frontend'), log, {
      ...process.env, PLAYWRIGHT_BASE_URL: baseURL, TEST_REASON_AI_MODEL: model,
      PLAYWRIGHT_EVIDENCE_DIR: join(dir, 'samples'), PLAYWRIGHT_JSON_OUTPUT_NAME: join(dir, 'playwright.json'),
    })
    await suite.finished
    if (suite.exitCode !== 0) throw new Error('浏览器回归未通过，请检查 ' + log)
    console.log('浏览器回归通过', log)
  } else {
    const { verify } = await import('./scenario.mjs')
    await verify({ baseURL, dir, model, password, pid, restart: start })
    console.log('CS-001 验收通过', join(dir, 'CS-001.html'))
  }
}

try {
  await main(process.argv[2])
} catch (error) {
  if (!interrupted) console.error(error)
  process.exitCode = 1
} finally {
  await stopAll()
}
