/**
 * WIKI4AI-190: a direct link /images/{projectSlug}/{uuid}.{ext} must reach the backend.
 *
 * Markdown, the upload response and MCP upload_image all hand out that relative path,
 * while the backend serves images under /api/v1/images/**. Before the fix nginx had
 * no rule for /images/, so the static-asset regex (…|png|jpg|…)$ caught the request
 * and answered 404 text/html. These tests read frontend/nginx.conf as text and check
 * the three things that make the route work: the block exists, it is preferential
 * (`^~`, otherwise the regex still wins), and it rewrites onto /api/v1/images/
 * before proxying to the backend, without loosening auth (WIKI4AI-64).
 */
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

import { describe, expect, it } from 'vitest'

const here = dirname(fileURLToPath(import.meta.url))
const conf = readFileSync(resolve(here, '../../nginx.conf'), 'utf8')
  .split('\n')
  .map((line) => line.replace(/#.*$/, ''))
  .join('\n')

function locationBody(header: RegExp): string {
  const m = header.exec(conf)
  expect(m, `nginx.conf: blok ${header} chýba`).not.toBeNull()
  const start = conf.indexOf('{', m!.index) + 1
  let depth = 1
  let i = start
  while (i < conf.length && depth > 0) {
    if (conf[i] === '{') depth++
    if (conf[i] === '}') depth--
    i++
  }
  return conf.slice(start, i - 1)
}

describe('nginx: /images/ route (WIKI4AI-190)', () => {
  it('has a preferential prefix block, so the static regex cannot answer 404', () => {
    expect(conf).toMatch(/location\s+\^~\s+\/images\/\s*\{/)
  })

  it('rewrites onto /api/v1/images/ and proxies to the backend upstream', () => {
    const body = locationBody(/location\s+\^~\s+\/images\/\s*\{/)
    expect(body).toMatch(/rewrite\s+\^\/images\/\(\.\*\)\$\s+\/api\/v1\/images\/\$1\s+break;/)
    expect(body).toMatch(/proxy_pass\s+\$backend_upstream;/)
  })

  it('does not serve images itself: no root/try_files that would bypass auth', () => {
    const body = locationBody(/location\s+\^~\s+\/images\/\s*\{/)
    expect(body).not.toMatch(/\broot\b|\btry_files\b|\balias\b/)
  })

  it('comes before the static-asset regex block (readability, not precedence)', () => {
    const images = conf.search(/location\s+\^~\s+\/images\//)
    const regex = conf.search(/location\s+~\*\s+\\\.\(js\|css\|png/)
    expect(images).toBeGreaterThan(-1)
    expect(regex).toBeGreaterThan(images)
  })
})
