import assert from 'node:assert/strict'
import { readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { pathToFileURL } from 'node:url'

export async function report(browser, dir, pages, evidence) {
  const template = readFileSync(new URL('replay.html', import.meta.url), 'utf8')
  const steps = pages.map(({ files, ...step }) => ({
    ...step, images: files.map(file => 'data:image/png;base64,' + readFileSync(file).toString('base64')),
  }))
  const { verified, reopened, question } = evidence
  const data = { question, steps, events: reopened.events.slice().reverse(), review: verified.retests[0],
    original: verified.record.actual_answer, draft: verified.record.reason_review, fix: verified.tracking.fix_note }
  const file = join(dir, 'CS-001.html')
  writeFileSync(file, template.replace('/*REPLAY_DATA*/', () => JSON.stringify(data).replaceAll('<', '\\u003c')))

  const page = await browser.newPage({ viewport: { width: 1366, height: 768 }, offline: true })
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  await page.goto(pathToFileURL(file).href)
  const image = page.locator('#shots img')
  for (let i = 0; i < steps.length; i++) {
    assert.equal(await page.locator('h2#title').textContent(), steps[i].title)
    assert.equal(await image.count(), steps[i].images.length)
    await image.evaluateAll(items => Promise.all(items.map(item => item.decode())))
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
    assert.ok(await page.locator('#shots').evaluate(el => {
      const frame = el.getBoundingClientRect()
      const items = [...el.querySelectorAll('img')].map(img => img.getBoundingClientRect())
      return items.every((box, n) => box.top >= frame.top && box.bottom <= frame.bottom
        && box.height > 50 && (!n || box.top >= items[n - 1].bottom))
    }), '图片未完整排入展示区 ' + steps[i].title)
    if (i === 0) await page.screenshot({ path: join(dir, 'preview.png') })
    if (i < steps.length - 1) await page.keyboard.press('ArrowRight')
  }
  await page.locator('#history').click()
  assert.equal(await page.locator('dialog li').count(), data.events.length)
  await page.keyboard.press('Escape')
  await page.locator('nav button').first().click()
  await image.first().click()
  assert.ok(await page.locator('#zoom').isVisible())
  await page.keyboard.press('Escape')
  await page.setViewportSize({ width: 390, height: 844 })
  for (let i = 0; i < steps.length; i++) {
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
    if (i === 0) await page.screenshot({ path: join(dir, 'mobile.png'), fullPage: true })
    await page.locator('#next').click()
  }
  assert.equal(await page.locator('#title').textContent(), steps[0].title)
  assert.deepEqual(errors, [])
  await page.close()
}
