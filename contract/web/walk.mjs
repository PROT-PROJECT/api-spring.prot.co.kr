import { chromium } from 'playwright';
import fs from 'fs';
const label = process.argv[2], out = process.argv[3];
const WEB = 'http://localhost:3400', API = 'http://127.0.0.1:8400';
const ONLY = process.env.ROLES ? process.env.ROLES.split(',') : ['user','trainer','owner'];
const PAGES = {
  user: ['/home','/check-in','/check-in/reward','/routine','/routine/workout','/workout','/workout/record','/pt','/pt/consult','/pt/requests','/pt/requests/5','/pt/requests/5/cancel','/pt/requests/5/reschedule','/pt/journal/10','/pt/satisfaction/842','/trainers','/trainers/1','/trainers/1/booking','/trainers/1/booking/schedule','/trainers/1/reviews','/trainers/1/schedule','/trainers/mine','/news','/news/1','/notifications','/messages','/messages/1','/mypage','/mypage/account','/mypage/center','/mypage/chat-settings','/mypage/coupons','/mypage/growth','/mypage/growth/titles','/mypage/inquiry','/mypage/inquiry/history','/mypage/membership','/mypage/notification-settings','/mypage/points','/mypage/points/exchange'],
  trainer: ['/trainer/home','/trainer/schedule','/trainer/schedule/all','/trainer/schedule/requests','/trainer/lessons/317','/trainer/lessons/317/journal','/trainer/lessons/317/journal/new','/trainer/lessons/records','/trainer/lessons/records/done','/trainer/lessons/records/write','/trainer/lessons/records/write/317/exercises','/trainer/lessons/records/write/317/exercises/library','/trainer/lessons/records/write/317/exercises/sets','/trainer/messages','/trainer/messages/1','/trainer/mypage','/trainer/mypage/gyms','/trainer/mypage/gyms/add','/trainer/mypage/notification-settings','/trainer/mypage/products','/trainer/mypage/profile','/trainer/mypage/profile/edit','/trainer/mypage/reviews','/trainer/mypage/satisfaction','/trainer/mypage/settlement','/trainer/news','/trainer/news/1','/trainer/notifications'],
  owner: ['/owner/dashboard','/owner/users','/owner/trainers','/owner/payments','/owner/points','/owner/consultations','/owner/notices','/owner/notices/new','/owner/notices/1/edit','/owner/settings','/owner/settings/billing','/owner/settings/exercises','/owner/settings/products'],
};
const b = await chromium.launch({ channel: 'chrome', headless: true });
const result = {};
async function login(role, page) {
  if (role === 'user' || role === 'trainer') {
    const base = role === 'user' ? '/sign-in' : '/trainer/sign-in';
    await page.goto(WEB + base, { waitUntil: 'networkidle' });
    await page.waitForTimeout(2500);
    await page.locator('input[type=tel]').first().pressSequentially(role === 'user' ? '01010000022' : '01010000005', { delay: 30 });
    // 번호를 다 넣으면 인증번호 요청이 자동으로 간다 (autoAdvance)
    await page.locator('input').nth(1).waitFor({ timeout: 15000 });
    await page.locator('input').nth(1).pressSequentially('123456', { delay: 50 });
    await page.waitForTimeout(1500);
    // 6자리를 넣으면 인증 확인과 로그인이 자동으로 이어진다 (autoAdvance)
    await page.waitForTimeout(3000);
  } else {
    await page.goto(WEB + '/owner/login', { waitUntil: 'networkidle' });
    await page.locator('input[name=gymCode]').fill('KS482');
    await page.locator('input[name=password]').fill('owner@naver.com');
    await page.getByRole('button', { name: '로그인' }).first().click();
  }
  await page.waitForTimeout(4000);
}
for (const role of ONLY) {
  const ctx = await b.newContext({ viewport: role === 'owner' ? { width: 1400, height: 900 } : { width: 390, height: 844 } });
  const page = await ctx.newPage();
  let cur = { api: [], console: [], pageerrors: [], failed: [], dialogs: [] };
  page.on('response', async (r) => { const u = r.url(); if (u.startsWith(API)) { const h = r.headers(); let body = ''; if (r.status() >= 400) { try { body = (await r.text()).slice(0, 160); } catch {} } cur.api.push({ m: r.request().method(), u: u.slice(API.length).split('?')[0], s: r.status(), be: (h['x-backend'] || '').split(' ')[0], body }); } });
  page.on('console', (m) => { if (m.type() === 'error') cur.console.push(m.text().slice(0, 200)); });
  page.on('pageerror', (e) => cur.pageerrors.push(String(e).slice(0, 200)));
  page.on('requestfailed', (r) => cur.failed.push(r.method() + ' ' + r.url().slice(0, 100) + ' ' + (r.failure()?.errorText || '')));
  page.on('dialog', async (d) => { cur.dialogs.push(d.message().slice(0, 100)); await d.accept(); });
  const snap = async (key, path) => {
    const info = { path, final: page.url().replace(WEB, ''), textLen: 0, ...cur };
    try { info.textLen = (await page.evaluate(() => document.body.innerText.length)); } catch {}
    result[role + '|' + key] = info;
    cur = { api: [], console: [], pageerrors: [], failed: [], dialogs: [] };
  };
  try { await login(role, page); await snap('login', 'login'); } catch (e) { cur.pageerrors.push('로그인 실패 ' + e.message.slice(0, 150)); await snap('login', 'login'); }
  console.error(role, 'after login at', page.url());
  for (const p of PAGES[role]) {
    try { await page.goto(WEB + p, { waitUntil: 'networkidle', timeout: 45000 }); } catch (e) { cur.pageerrors.push('이동 ' + e.message.slice(0, 80)); }
    await page.waitForTimeout(700);
    await snap(p, p);
  }
  await ctx.close();
}
await b.close();
fs.writeFileSync(out, JSON.stringify(result, null, 1));
console.error('done', Object.keys(result).length);
