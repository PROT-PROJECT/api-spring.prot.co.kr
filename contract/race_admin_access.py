#!/usr/bin/env python3
"""원문 열람 추가 승인(Spring 전용 새 기능, PHP 에 없음)의 동시성 시험. 자기 시험 자료를 만들고 끝나면 지운다.
시나리오: ① 같은 대상에 동시 신청 8건 → 성공 1, 나머지 거절, 대기 신청 1개
          ② 한 신청에 동시 승인 4 + 거절 4 → 성공 1, 최종 상태 하나
          ③ 승인된 대상의 원문을 계속 열면서 담당을 바꾼다 → 담당 변경 응답 뒤에 시작한 열람은 모두 거절, 성공한 열람 수 = 열람 기록 수
          ④ 같은 방식으로 문의 답변(종결)과 열람
사용: DB_PORT=3309 SPRING_URL=http://127.0.0.1:8082 DB_CONTAINER=prot-c-mysql python3 contract/race_admin_access.py   (ROUNDS 기본 3)"""
import concurrent.futures
import datetime
import json
import os
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

SPRING = os.environ.get("SPRING_URL", "http://127.0.0.1:8082")
CONTAINER = os.environ["DB_CONTAINER"]
ROUNDS = int(os.environ.get("ROUNDS", "3"))
PHP = "/opt/homebrew/opt/php@8.5/bin/php"
TAG = "race-aar"
PW = "RacePw-12345"


def sql(q):
    r = subprocess.run(["docker", "exec", CONTAINER, "mysql", "-uroot", "-proot", "prot", "-N", "-B", "-e", q], capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit("SQL 실패: " + r.stderr[-300:])
    return r.stdout.strip()


def http(method, path, token=None, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(SPRING + path, data=data, method=method, headers={"Content-Type": "application/json", "Accept": "application/json", "X-Real-IP": "10.6.6.%d" % (threading.get_ident() % 250 + 1)})
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, {}


def now():
    return datetime.datetime.now()


def fmt(t):
    return t.strftime("%Y-%m-%d %H:%M:%S")


def setup():
    hashed = subprocess.run([PHP, "-r", "echo password_hash('%s', PASSWORD_BCRYPT);" % PW], capture_output=True, text=True).stdout
    t = fmt(now())
    ids = {}
    for key, role in (("applicant", "GENERAL"), ("approver", "GENERAL"), ("approver2", "GENERAL"), ("super", "SUPER")):
        email = "%s-%s-%d@t.kr" % (TAG, key, time.time_ns())
        sql("insert into admins (email, name, password, role, created_at, updated_at) values ('%s', '%s', '%s', '%s', '%s', '%s')" % (email, TAG, hashed, role, t, t))
        ids[key] = int(sql("select id from admins where email='%s'" % email))
        ids[key + "_email"] = email
    sql("insert into owners (contact, email, name, password, created_at, updated_at) values ('01000009999', '%s-o@t.kr', '%s', 'x', '%s', '%s')" % (TAG, TAG, t, t))
    owner = int(sql("select id from owners where name='%s' limit 1" % TAG))
    sql("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소','1','R%04d','%s',%d,'%s','%s')" % (time.time_ns() % 10000, TAG, owner, t, t))
    center = int(sql("select id from centers where name='%s' limit 1" % TAG))
    sql("insert into center_users (center_id, contact, joined_on, name, created_at, updated_at) values (%d,'01000009998','%s','%s','%s','%s')" % (center, t[:10], TAG, t, t))
    cu = int(sql("select id from center_users where name='%s' limit 1" % TAG))
    ids.update(owner=owner, center=center, cu=cu)
    tokens = {}
    for key in ("applicant", "approver", "approver2", "super"):
        status, body = http("POST", "/api/admin/login", body={"email": ids[key + "_email"], "password": PW})
        if status != 200:
            sys.exit("관리자 로그인 실패 %s %s" % (status, body))
        tokens[key] = body["data"]["token"]
    return ids, tokens


def cleanup():
    sql("delete from admin_access_logs where admin_id in (select id from admins where name='%s')" % TAG)
    sql("delete from admin_access_requests where admin_id in (select id from admins where name='%s')" % TAG)
    sql("delete from messages where conversation_id in (select id from conversations where center_id in (select id from centers where name='%s'))" % TAG)
    sql("delete from conversation_reports where reason='%s'" % TAG)
    sql("delete from conversations where center_id in (select id from centers where name='%s')" % TAG)
    sql("delete from inquiries where title='%s'" % TAG)
    sql("delete from center_users where name='%s'" % TAG)
    sql("delete from centers where name='%s'" % TAG)
    sql("delete from owners where name='%s'" % TAG)
    sql("delete from admins where name='%s'" % TAG)


def new_case(ids, kind, assignee):
    t = fmt(now())
    if kind == "conversation":
        sql("insert into conversations (center_id, type, assigned_admin_id, created_at, updated_at) values (%d,'OWNER_USER',%d,'%s','%s')" % (ids["center"], assignee, t, t))
        cid = int(sql("select max(id) from conversations where center_id=%d" % ids["center"]))
        sql("insert into conversation_reports (conversation_id, reason, created_at, updated_at) values (%d,'%s','%s','%s')" % (cid, TAG, t, t))
    else:
        sql("insert into inquiries (center_id, center_user_id, type, title, description, assigned_admin_id, created_at, updated_at) values (%d,%d,'ETC','%s','본문',%d,'%s','%s')" % (ids["center"], ids["cu"], TAG, assignee, t, t))
        cid = int(sql("select max(id) from inquiries where title='%s'" % TAG))
    return cid


def request_body(kind, cid):
    body = {"target_type": kind.upper(), "target_id": cid, "purpose": "REPORT_ACTION", "reason": "사유", "requested_until": fmt(now() + datetime.timedelta(hours=2)), "items": ["CONTACT"]}
    if kind == "conversation":
        body.update(items=["ORIGINAL"], message_from="2020-01-01 00:00:00", message_until="2099-12-31 23:59:59")
    return body


def run_parallel(fns):
    with concurrent.futures.ThreadPoolExecutor(max_workers=len(fns)) as ex:
        return [f.result() for f in [ex.submit(fn) for fn in fns]]


def scenario_duplicate(ids, tokens):
    cid = new_case(ids, "conversation", ids["applicant"])
    res = run_parallel([lambda: http("POST", "/api/admin/access-requests", tokens["applicant"], request_body("conversation", cid))[0] for _ in range(8)])
    pending = sql("select count(*) from admin_access_requests where target_type='CONVERSATION' and target_id=%d and status='PENDING'" % cid)
    ok = res.count(200) == 1 and res.count(403) == 7 and pending == "1"
    return ok, "신청 8건: 200×%d 403×%d 기타%s, 대기 %s개" % (res.count(200), res.count(403), [r for r in res if r not in (200, 403)], pending)


def scenario_decide(ids, tokens):
    cid = new_case(ids, "inquiry", ids["applicant"])
    status, body = http("POST", "/api/admin/access-requests", tokens["applicant"], request_body("inquiry", cid))
    if status != 200:
        sys.exit("신청 실패 %s %s" % (status, body))
    rid = body["data"]["id"]
    fns = [lambda: http("PATCH", "/api/admin/access-requests/%d" % rid, tokens["approver"], {"is_approved": True, "decision_reason": "ok"})[0] for _ in range(4)]
    fns += [lambda: http("PATCH", "/api/admin/access-requests/%d" % rid, tokens["approver2"], {"is_approved": False, "decision_reason": "no"})[0] for _ in range(4)]
    res = run_parallel(fns)
    final = sql("select status, (expires_at is not null) from admin_access_requests where id=%d" % rid).split("\t")
    consistent = (final[0] == "APPROVED" and final[1] == "1") or (final[0] == "REJECTED" and final[1] == "0")
    return res.count(200) == 1 and res.count(403) == 7 and consistent, "승인 4+거절 4: 200×%d 403×%d 최종 %s" % (res.count(200), res.count(403), final)


def scenario_revoke(ids, tokens, kind):
    cid = new_case(ids, kind, ids["applicant"])
    status, body = http("POST", "/api/admin/access-requests", tokens["applicant"], request_body(kind, cid))
    if status != 200:
        sys.exit("신청 실패 %s %s" % (status, body))
    rid = body["data"]["id"]
    http("PATCH", "/api/admin/access-requests/%d" % rid, tokens["approver"], {"is_approved": True, "decision_reason": "ok"})
    path = "/api/admin/%s/%d/original" % ("conversations" if kind == "conversation" else "inquiries", cid)
    stop = threading.Event()
    records = []   # (시작, 끝, 상태)
    lock = threading.Lock()

    def reader():
        while not stop.is_set():
            s = time.monotonic()
            code = http("POST", path, tokens["applicant"], {"purpose": "REPORT_ACTION", "reason": "점검"})[0]
            e = time.monotonic()
            with lock:
                records.append((s, e, code))
            time.sleep(0.02)

    threads = [threading.Thread(target=reader) for _ in range(6)]
    for th in threads:
        th.start()
    time.sleep(0.6)
    if kind == "conversation":
        rep = sql("select max(id) from conversation_reports where conversation_id=%d" % cid)
        code = http("PATCH", "/api/admin/conversations/%d/reports/handle" % cid, tokens["applicant"], {"result_message": "확인", "result_reason": "확인", "last_report_id": int(rep)})[0]
    else:
        code = http("PATCH", "/api/admin/inquiries/%d" % cid, tokens["applicant"], {"type": "ETC", "title": TAG, "description": "본문", "answer": "답"})[0]
    done = time.monotonic()
    time.sleep(0.6)
    stop.set()
    for th in threads:
        th.join()
    after = [c for s, e, c in records if s > done]
    opened_after = [c for c in after if c == 200]
    successes = len([1 for _, _, c in records if c == 200])
    logged = int(sql("select count(*) from admin_access_logs where target_type='%s' and target_id=%d" % (kind.upper(), cid)))
    ok = code == 200 and not opened_after and successes == logged and successes > 0
    return ok, "%s 종결 중 열람: 종결 응답 %s, 열람 성공 %d = 기록 %d, 종결 뒤 시작한 %d건 중 열림 %d" % (kind, code, successes, logged, len(after), len(opened_after))


def scenario_reassign(ids, tokens):
    cid = new_case(ids, "conversation", ids["applicant"])
    status, body = http("POST", "/api/admin/access-requests", tokens["applicant"], request_body("conversation", cid))
    if status != 200:
        sys.exit("신청 실패 %s %s" % (status, body))
    rid = body["data"]["id"]
    http("PATCH", "/api/admin/access-requests/%d" % rid, tokens["approver"], {"is_approved": True, "decision_reason": "ok"})
    path = "/api/admin/conversations/%d/original" % cid
    stop = threading.Event()
    records = []
    lock = threading.Lock()

    def reader():
        while not stop.is_set():
            s = time.monotonic()
            code = http("POST", path, tokens["applicant"], {"purpose": "REPORT_ACTION", "reason": "점검"})[0]
            with lock:
                records.append((s, time.monotonic(), code))
            time.sleep(0.02)

    threads = [threading.Thread(target=reader) for _ in range(6)]
    for th in threads:
        th.start()
    time.sleep(0.6)
    code = http("PATCH", "/api/admin/conversations/%d/assignee" % cid, tokens["super"], {"admin_id": ids["approver"]})[0]
    done = time.monotonic()
    time.sleep(0.6)
    stop.set()
    for th in threads:
        th.join()
    opened_after = [c for s, e, c in records if s > done and c == 200]
    successes = len([1 for _, _, c in records if c == 200])
    logged = int(sql("select count(*) from admin_access_logs where target_type='CONVERSATION' and target_id=%d" % cid))
    return code == 200 and not opened_after and successes == logged and successes > 0, "재배정 중 열람: 응답 %s, 성공 %d = 기록 %d, 이후 시작 열림 %d" % (code, successes, logged, len(opened_after))


def main():
    cleanup()
    ids, tokens = setup()
    failed = 0
    try:
        for r in range(ROUNDS):
            if r:
                time.sleep(int(os.environ.get("ROUND_PAUSE", "0")))   # 로컬 서버의 분당 요청 한도를 피한다
            for name, fn in (("동시 신청", lambda: scenario_duplicate(ids, tokens)), ("동시 승인·거절", lambda: scenario_decide(ids, tokens)),
                             ("대화 종결 경합", lambda: scenario_revoke(ids, tokens, "conversation")), ("문의 답변 경합", lambda: scenario_revoke(ids, tokens, "inquiry")),
                             ("담당 재배정 경합", lambda: scenario_reassign(ids, tokens))):
                ok, msg = fn()
                print(("OK   " if ok else "FAIL ") + name + " [" + str(r + 1) + "] " + msg)
                failed += 0 if ok else 1
                sql("delete from admin_access_requests where admin_id in (select id from admins where name='%s')" % TAG)
    finally:
        cleanup()
    print("실패 %d" % failed)
    sys.exit(1 if failed else 0)


main()
