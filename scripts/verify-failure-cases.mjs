import { spawn, execFile } from 'node:child_process'
import { once } from 'node:events'
import { mkdir, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import path from 'node:path'
import { promisify } from 'node:util'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const runDir = path.join(root, '.tools', 'failure-cases-acceptance-' + Date.now())
const evidenceDir = path.join(root, 'docs', 'test-evidence')
await mkdir(runDir, { recursive: true })
await mkdir(evidenceDir, { recursive: true })
const port = 18081, base = `http://127.0.0.1:${port}`
const dbUrl = `jdbc:h2:file:${path.join(runDir, 'database').replaceAll('\\', '/')};MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0`
const headers = { Authorization: 'Basic ' + Buffer.from('admin:Demo2026!').toString('base64'), 'Content-Type': 'application/json' }
// Resolve the JVM executable: Oracle's Windows PATH shim otherwise leaves a child alive.
const javaSettings = await promisify(execFile)('java', ['-XshowSettings:properties', '-version'], { windowsHide: true })
const javaHome = javaSettings.stderr.match(/java\.home = (.+)/)?.[1]?.trim()
if (!javaHome) throw new Error('Cannot resolve java.home')
const java = path.join(javaHome, 'bin', process.platform === 'win32' ? 'java.exe' : 'java')
let server
const log = []
const pause = ms => new Promise(resolve => setTimeout(resolve, ms))
async function start() {
  server = spawn(java, ['-jar', path.join(root, 'backend', 'target', 'agentlens.jar'), `--server.port=${port}`, `--spring.datasource.url=${dbUrl}`, '--agentlens.worker-enabled=false'], { cwd: root, windowsHide: true })
  server.stdout.on('data', data => log.push(data.toString()))
  server.stderr.on('data', data => log.push(data.toString()))
  for (let i = 0; i < 120; i++) {
    if (server.exitCode !== null) throw new Error('Server exited: ' + log.join(''))
    try { if ((await fetch(base + '/api/v1/health')).ok) return } catch {}
    await pause(500)
  }
  throw new Error('Server startup timeout')
}
async function stop() {
  if (server && server.exitCode === null && server.signalCode === null) {
    const closed = once(server, 'exit'); server.kill(); await closed
  }
}
async function run(command, args, cwd, env = process.env) {
  const child = spawn(command, args, { cwd, env, windowsHide: true })
  let output = ''
  child.stdout.on('data', d => { output += d; process.stdout.write(d) })
  child.stderr.on('data', d => { output += d; process.stderr.write(d) })
  const [code] = await once(child, 'exit')
  if (code !== 0) throw new Error(`${command} failed (${code})`)
  return output
}
try {
  await start()
  await run(process.execPath, [path.join(root, 'frontend/node_modules/@playwright/test/cli.js'), 'test', 'tests/failure-cases.spec.ts'], path.join(root, 'frontend'), { ...process.env, PLAYWRIGHT_BASE_URL: base })
  const summaries = await (await fetch(base + '/api/v1/failure-cases?project_id=project-demo', { headers })).json()
  if (summaries.length !== 1) throw new Error('Expected one successful browser-created record')
  const id = summaries[0].id
  const before = await (await fetch(base + '/api/v1/failure-cases/' + id, { headers })).json()
  if (before.failure_reason !== null || before.source_type !== 'MANUAL' || !before.actual_answer) throw new Error('Unexpected saved fields')
  await stop()
  const sql = await run(java, ['-cp', path.join(root, '.tools/m2/com/h2database/h2/2.3.232/h2-2.3.232.jar'), 'org.h2.tools.Shell', '-url', dbUrl, '-user', 'sa', '-password', '', '-list', '-sql', `SELECT id, kind, project_id, body FROM documents WHERE id='${id}'`], root)
  if (!sql.includes(id) || !sql.includes('failure_case') || !sql.includes(JSON.stringify(before))) throw new Error('Missing file database row')
  await start()
  const response = await fetch(base + '/api/v1/failure-cases/' + id, { headers })
  if (!response.ok) throw new Error('Read after restart failed')
  const after = await response.json()
  if (JSON.stringify(before) !== JSON.stringify(after)) throw new Error('Record changed after restart')
  await writeFile(path.join(evidenceDir, 'failure-cases-verification.json'), JSON.stringify({ date: new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(new Date()), browserTests: 3, database: dbUrl, caseId: id, sql, beforeRestart: before, afterRestart: after, restartPersistence: true }, null, 2))
  console.log('PASS: browser create/list/detail/edit, direct file database query, process restart persistence.')
} finally {
  await stop()
  await writeFile(path.join(runDir, 'server.log'), log.join(''))
}
