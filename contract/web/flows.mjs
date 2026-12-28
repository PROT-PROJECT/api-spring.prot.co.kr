import { open, login, WEB } from './lib.mjs';
import fs from 'fs';
const out = process.argv[2];
const res = {};
const tap = async (page, text, opts = {}) => { await page.getByRole('button', { name: text, ...opts }).first().click({ timeout: 8000 }); };
const type = async (loc, text) => { await loc.click(); await loc.pressSequentially(text, { delay: 20 }); };
async function run(role, flows) {
  const { b, page, log } = await open(role);
  await login(page, role);
  for (const [name, fn] of flows) {
    log.api.length = 0; log.console.length = 0; log.pageerrors.length = 0; log.dialogs.length = 0;
    let err = '';
    try { await fn(page); } catch (e) { err = String(e.message).split('\n')[0].slice(0, 120); }
    await page.waitForTimeout(1500);
    res[role + '|' + name] = { final: page.url().replace(WEB, '').split('?')[0], err, writes: log.api.filter(a => a.m !== 'GET').map(a => `${a.m} ${a.u} ${a.s}`), errors: log.api.filter(a => a.s >= 400).map(a => `${a.m} ${a.u} ${a.s} ${a.body}`), dialogs: [...log.dialogs], console: log.console.length, pageerrors: [...log.pageerrors] };
  }
  await b.close();
}
const go = (p) => async (page) => { await page.goto(WEB + p, { waitUntil: 'networkidle' }); await page.waitForTimeout(1200); };
await run('owner', [
  ['공지 작성 게시', async (page) => { await go('/owner/notices/new')(page); await type(page.locator('input[name=title]'), 'B통합 공지'); const ed = page.locator('[contenteditable=true]').first(); await ed.click(); await page.keyboard.type('본문입니다'); await tap(page, '게시하기'); }],
  ['공지 작성 임시저장', async (page) => { await go('/owner/notices/new')(page); await type(page.locator('input[name=title]'), 'B임시 공지'); const ed = page.locator('[contenteditable=true]').first(); await ed.click(); await page.keyboard.type('임시'); await tap(page, '임시저장'); }],
  ['공지 수정', async (page) => { await go('/owner/notices/1/edit')(page); const t = page.locator('input[name=title]'); await t.click(); await page.keyboard.press('End'); await page.keyboard.type('수정'); await page.screenshot({ path: 'oe.png' }); await tap(page, /게시하기|수정하기|저장/); }],
  ['회원 추가 열기·입력', async (page) => { await go('/owner/users')(page); await tap(page, '회원 추가'); await page.waitForTimeout(800); const f = page.locator('input[name=name]').last(); await type(f, '통합시험'); await type(page.locator('input[type=tel]').last(), '01077776666'); await page.screenshot({ path: 'ou.png' }); }],
]);
await run('trainer', [
  ['일지 작성 전송', async (page) => { await go('/trainer/lessons/317/journal/new')(page); await type(page.locator('textarea').first(), '오늘 수업 내용입니다'); await tap(page, '수업일지 보내기'); await page.waitForTimeout(1500); }],
  ['일지 임시저장', async (page) => { await go('/trainer/lessons/292/journal/new')(page); await type(page.locator('textarea').first(), '임시 내용'); await tap(page, '임시저장'); }],
]);
await run('user', [
  ['알림 설정 토글', async (page) => { await go('/mypage/notification-settings')(page); const sw = page.locator('[role=switch],input[type=checkbox],button[aria-pressed]').first(); await sw.click({ timeout: 8000 }); }],
  ['PT 예약 요청', async (page) => { await go('/trainers/1/booking')(page); await page.locator('button', { hasText: '1회 PT권' }).first().click(); await page.getByText('다음으로').last().click(); await page.waitForTimeout(2500);
      await page.locator('button', { hasText: '금' }).first().click(); await page.waitForTimeout(2500); await page.screenshot({ path: 'pt2.png' });
      const t = page.locator('button', { hasText: /\d{1,2}:\d{2}/ }).first(); res.ptSlots = await page.locator('button', { hasText: /\d{1,2}:\d{2}/ }).count();
      if (await t.count()) { await t.click(); await page.waitForTimeout(400); await page.getByText('기초 체력').click(); await page.waitForTimeout(400); await page.getByText('예약하기', { exact: true }).last().click(); await page.waitForTimeout(1500); await page.getByText('예약 신청', { exact: true }).last().click(); await page.waitForTimeout(3000); await page.screenshot({ path: 'pt3.png' }); } }],
  ['문의 작성', async (page) => { await go('/mypage/inquiry')(page); await type(page.locator('textarea').first(), '통합 시험 문의입니다'); await page.screenshot({ path: 'ui.png' }); const btns = await page.getByRole('button').allInnerTexts(); res.inquiryButtons = btns.filter(Boolean); await tap(page, '접수하기'); }],
]);
fs.writeFileSync(out, JSON.stringify(res, null, 1));
