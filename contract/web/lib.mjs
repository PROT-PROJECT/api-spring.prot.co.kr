import { chromium } from 'playwright';
export const WEB = 'http://localhost:3400', API = 'http://127.0.0.1:8400';
export async function login(page, role) {
  if (role === 'user' || role === 'trainer') {
    await page.goto(WEB + (role === 'user' ? '/sign-in' : '/trainer/sign-in'), { waitUntil: 'networkidle' });
    await page.waitForTimeout(2500);
    await page.locator('input[type=tel]').first().pressSequentially(role === 'user' ? '01010000022' : '01010000005', { delay: 30 });
    await page.locator('input').nth(1).waitFor({ timeout: 15000 });
    await page.locator('input').nth(1).pressSequentially('123456', { delay: 50 });
    await page.waitForTimeout(3500);
  } else {
    await page.goto(WEB + '/owner/login', { waitUntil: 'networkidle' });
    await page.waitForTimeout(1500);
    await page.locator('input[name=gymCode]').fill('KS482');
    await page.locator('input[name=password]').fill('owner@naver.com');
    await page.getByRole('button', { name: '로그인' }).first().click();
    await page.waitForTimeout(4000);
  }
}
export async function open(role) {
  const b = await chromium.launch({ channel: 'chrome', headless: true });
  const ctx = await b.newContext({ viewport: role === 'owner' ? { width: 1400, height: 900 } : { width: 390, height: 844 } });
  const page = await ctx.newPage();
  const log = { api: [], console: [], pageerrors: [], dialogs: [] };
  page.on('response', async (r) => { const u = r.url(); if (u.startsWith(API)) { let body = ''; if (r.status() >= 400) { try { body = (await r.text()).slice(0, 160); } catch {} } log.api.push({ m: r.request().method(), u: u.slice(API.length).split('?')[0], s: r.status(), be: (r.headers()['x-backend'] || '').split(' ')[0], body }); } });
  page.on('console', (m) => { if (m.type() === 'error') log.console.push(m.text().slice(0, 200)); });
  page.on('pageerror', (e) => log.pageerrors.push(String(e).slice(0, 200)));
  page.on('dialog', async (d) => { log.dialogs.push(d.message().slice(0, 100)); await d.accept(); });
  return { b, ctx, page, log };
}
