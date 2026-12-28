import { open, login, WEB } from './lib.mjs';
import fs from 'fs';
const out = process.argv[2];
const res = {};
const type = async (loc, text) => { await loc.click(); await loc.pressSequentially(text, { delay: 20 }); };
const go = (p) => async (page) => { await page.goto(WEB + p, { waitUntil: 'networkidle' }); await page.waitForTimeout(1200); };
async function run(role, flows) {
  const { b, page, log } = await open(role);
  await login(page, role);
  for (const [name, fn] of flows) {
    log.api.length = 0; log.console.length = 0; log.pageerrors.length = 0; log.dialogs.length = 0;
    let err = '', info = '';
    try { info = (await fn(page)) || ''; } catch (e) { err = String(e.message).split('\n')[0].slice(0, 140); }
    await page.waitForTimeout(1500);
    try { await page.screenshot({ path: 'fl2_' + name.replace(/\W+/g, '_') + '.png' }); } catch {}
    res[role + '|' + name] = { final: page.url().replace(WEB, '').split('?')[0], err, info, writes: log.api.filter(a => a.m !== 'GET').map(a => `${a.m} ${a.u} ${a.s}`), errors: log.api.filter(a => a.s >= 400).map(a => `${a.m} ${a.u} ${a.s} ${a.body}`), dialogs: [...log.dialogs], pageerrors: [...log.pageerrors] };
  }
  await b.close();
}
await run('user', [
  ['체크인 QR', async (page) => { await go('/check-in?check_in_code=' + process.env.CHECKIN_CODE)(page); await page.waitForTimeout(2500); }],
  ['문의 접수', async (page) => { await go('/mypage/inquiry')(page); await page.getByText('시설/장비', { exact: true }).click(); await type(page.locator('input[type=text]').first(), '통합 문의 제목'); await type(page.locator('textarea').first(), '통합 시험 문의 내용입니다'); await page.getByRole('button', { name: '접수하기' }).click({ timeout: 8000 }); }],
  ['PT 예약 취소', async (page) => { await go('/pt/requests/9001/cancel')(page); await page.getByRole('button', { name: '예약 취소' }).click(); await page.waitForTimeout(1200); const t = page.getByRole('button', { name: /^(예약 취소|취소하기|확인|네)/ }); if (await t.count() > 1) await t.last().click(); }],
]);
await run('trainer', [
  ['예약 반려', async (page) => { await go('/trainer/schedule/requests')(page); await page.getByText('요청 보기').first().click(); await page.waitForTimeout(1500); const btns = await page.getByRole('button').allInnerTexts(); await page.getByRole('button', { name: '거절', exact: true }).click({ timeout: 8000 }); await page.waitForTimeout(1200); await page.screenshot({ path: 'rj1.png' }); const more = await page.getByRole('button').allInnerTexts(); return JSON.stringify([btns.filter(Boolean), more.filter(Boolean)]); }],
  ['일지 임시저장', async (page) => { await go('/trainer/lessons/292/journal/new')(page); await type(page.locator('textarea').first(), '임시 저장 내용'); await page.getByRole('button', { name: '임시저장', exact: true }).click(); await page.waitForTimeout(1500); }],
]);
await run('owner', [
  ['회원 추가', async (page) => { await go('/owner/users')(page); await page.getByRole('button', { name: '회원 추가' }).first().click(); await page.waitForTimeout(800); await type(page.locator('input[name=name]').first(), '통합시험'); await type(page.locator('input[type=tel]').first(), '01077776666'); await page.screenshot({ path: 'ou2.png' }); await page.getByRole('button', { name: '회원 추가' }).last().click({ timeout: 8000 }); }],
]);
fs.writeFileSync(out, JSON.stringify(res, null, 1));
