#!/usr/bin/env python3
"""소유권(IDOR) 비교: 같은 역할 토큰으로 다른 센터, 회원, 트레이너, 대표의 행을 건드려 PHP 와 Spring 의 응답을 비교한다.
토큰은 compare.py 와 같다 (회원 User::first, 트레이너 Trainer::first, 대표 Owner::first). 관리자 경로는 소유권이 없어 뺀다.
  읽기(read): PHP 라우트 중 GET 을 역할별로, {id} 자리에 기준 DB 의 다른 센터, 다른 소유자 행의 실제 id 를 넣고(여럿), X-Center-Id 를 다른 센터로, 목록 필터(center_id, user_id ...)를 다른 값으로 바꿔 보낸다.
  쓰기(write): write-cases*.json 의 유효한 본문을 그대로 두고 경로의 id 를 한 자리씩 다른 소유자의 id 로 바꿔(중첩 id 어긋남 포함) PHP, Spring 에 보낸다. 성공해 DB 가 바뀌면 기준 DB 와 케이스의 before 를 다시 넣는다.
사용: PHP_URL=.. SPRING_URL=.. DB_CONTAINER=.. PHP_API_DIR=.. DB_PORT=.. python3 contract/idor_matrix.py read|write [이름/경로 조각]
결과: [노출 방향 PHP 막음/Spring 통과], [Spring 이 더 엄격], [둘 다 통과인데 본문이 다름], [둘 다 통과한 남의 행], [막힘 문구/코드 차이] 를 나눠 보인다. 전체는 /tmp/b-idor-<모드>.json"""
import json, os, re, subprocess, sys, time, urllib.error
import write_compare as w
import write_compare_fast as fast

HERE = w.HERE
MODE = sys.argv[1] if len(sys.argv) > 1 else "read"
ONLY = sys.argv[2] if len(sys.argv) > 2 else ""
K = int(os.environ.get("IDOR_K", "4"))
PHP, SPRING = w.PHP, w.SPRING
MYSQL_N = w.MYSQL[:-1] + ["-N"] + w.MYSQL[-1:]
ROLE_MW = [("user", "UserMiddleware"), ("trainer", "TrainerMiddleware"), ("owner", "OwnerMiddleware")]
GROUP_COLS = ["center_id", "user_id", "trainer_id", "owner_id", "center_user_id", "center_trainer_id"]
IDENT = {"user": ("user_id", 1), "trainer": ("trainer_id", 1), "owner": ("owner_id", 1)}  # 토큰 계정 (모두 first = id 1)


def q(sql):
    out = w.sh(MYSQL_N, sql)
    return [line.split("\t") for line in out.splitlines() if line]


TABLES = {r[0] for r in q("select table_name from information_schema.tables where table_schema='prot'")}
COLS = {}
for t, c in q("select table_name, column_name from information_schema.columns where table_schema='prot'"):
    COLS.setdefault(t, set()).add(c)


def snake(s):
    return re.sub(r"(?<!^)([A-Z])", r"_\1", s).lower()


def table_of(param):
    t = snake(param)
    for c in (t + "s", t + "es", t[:-1] + "ies" if t.endswith("y") else "", t):
        if c in TABLES:
            return c
    return None


_cache = {}


def rows_of(table):
    """(id, 소유 열 이름, 소유 값) 목록. 소유 열은 GROUP_COLS 중 처음 있는 것 (센터 행은 owner_id)"""
    if table in _cache:
        return _cache[table]
    col = "owner_id" if table == "centers" else next((c for c in GROUP_COLS if c in COLS[table]), None)
    where = " where deleted_at is null" if "deleted_at" in COLS[table] else ""
    res = q(f"select id, {col or 'id'} from {table}{where} order by id limit 20000")
    _cache[table] = (col, [(int(i), g) for i, g in res])
    return _cache[table]


def pick(table, k, exclude_id=None):
    """소유 값이 서로 다른 행 id 를 k 개 (원래 행과 같은 소유 값은 뺀다). 소유 열이 없으면 고르게 펼친 id"""
    col, rows = rows_of(table)
    if not rows:
        return []
    own = next((g for i, g in rows if i == exclude_id), None) if exclude_id is not None else None
    seen, out = set(), []
    for i, g in rows:
        if i == exclude_id or (col and g == own) or g in seen:
            continue
        seen.add(g)
        out.append(i)
    if col is None or len(out) < k:
        extra = [i for i, _ in rows if i != exclude_id and i not in out]
        out += extra[:: max(1, len(extra) // max(1, k))][: k - len(out)]
    step = max(1, len(out) // k)
    return out[::step][:k]


def owner_of(table, id_):
    col, rows = rows_of(table)
    return col, next((g for i, g in rows if i == id_), None)


# 센터 id (소유자가 다른 것 위주) 와 목록 필터 값
FOREIGN_CENTERS = pick("centers", 3, 1)
FILTER_VALUES = {"center_id": FOREIGN_CENTERS[:2], "user_id": pick("users", 2, 1), "trainer_id": pick("trainers", 2, 1), "owner_id": pick("owners", 2, 1),
                 "center_user_id": pick("center_users", 2), "center_trainer_id": pick("center_trainers", 2)}

raw = subprocess.run([os.environ.get("PHP_BIN", "/opt/homebrew/opt/php@8.5/bin/php"), "artisan", "route:list", "--json"], cwd=os.environ.get("PHP_API_DIR"),
                     env={**os.environ, "DB_CONNECTION": "mysql", "DB_HOST": "127.0.0.1", "DB_PORT": os.environ.get("DB_PORT", "3307"), "DB_DATABASE": "prot", "DB_USERNAME": "root", "DB_PASSWORD": "root"}, capture_output=True, text=True).stdout
ROUTES = []
for r in json.loads(raw[raw.index("["):]):
    if not r["uri"].startswith("api/") or "api" not in r["middleware"]:
        continue
    mw = " ".join(r["middleware"])
    role = next((n for n, m in ROLE_MW if m in mw), None)
    if role is None:
        continue
    params = re.findall(r"\{(\w+)\??\}", r["uri"])
    rx = re.compile("^/" + re.sub(r"\\\{\w+\\\}", r"(\\d+)", re.escape(r["uri"])) + "$")
    for m in r["method"].split("|"):
        if m not in ("HEAD", "OPTIONS"):
            ROUTES.append({"method": m, "uri": r["uri"], "role": role, "params": params, "rx": rx})
SKIP = re.compile(r"logout|withdraw|/me$|broadcasting|password|contact-verification")

BASE_SQL = fast.baseline()
FP_SQL = "set session information_schema_stats_expiry=0; select table_name, update_time from information_schema.tables where table_schema='prot' and update_time is not null order by 1"


def fingerprint():
    return w.sh(MYSQL_N, FP_SQL)


def is_throttled(status, body):
    return status == 429 or (isinstance(body, dict) and "요청이 너무 많습니다" in str(body.get("message", "")))


def two_xx(s):
    return 200 <= s < 300


from collections import Counter
STATS = Counter()
findings = {"leak": [], "stricter": [], "body": [], "both_foreign": [], "code": [], "throttled": 0}
total = 0


CLEAN = [False]


def reset(before=None):
    CLEAN[0] = before is None
    w.restore(BASE_SQL)
    if before:
        w.sh(w.MYSQL, w.dated(before))


def send(case, before):
    """case 를 PHP, Spring 에 보낸다. 2xx 로 DB 가 바뀌면 기준 DB 로 되돌린다. [(status, body)] x 2"""
    out = []
    for base in (PHP, SPRING):
        now = __import__("datetime").datetime.now()
        status, body = w.call(base, case)
        time.sleep(0.05)
        out.append((status, w.norm_json(body, now, base), body))
        CLEAN[0] = CLEAN[0] and not two_xx(status)
        if two_xx(status):   # update_time 은 초 단위라 바뀐 것을 놓칠 수 있어 성공하면 늘 되돌린다
            reset(before)
    return out


def compare(label, case, role, ids_info, results):
    global total
    total += 1
    (sa, ba, rawa), (sb, bb, _) = results
    if is_throttled(sa, rawa) or is_throttled(sb, bb):
        findings["throttled"] += 1
        return
    STATS[(role, sa // 100 * 100, sb // 100 * 100)] += 1
    entry = {"case": label, "role": role, "method": case["method"], "path": case["path"], "headers": case.get("headers", {}), "php": sa, "spring": sb}
    if two_xx(sa) and ids_info:
        for table, id_ in ids_info:
            col, own = owner_of(table, id_)
            ident = IDENT[role]
            if col == ident[0] and own is not None and str(own) != str(ident[1]):
                findings["both_foreign"].append({**entry, "table": table, "id": id_, "owner": own}) if two_xx(sb) else None
    if sa >= 400 and two_xx(sb):
        findings["leak"].append({**entry, "spring_body": str(bb)[:300]})
    elif two_xx(sa) and sb >= 400:
        findings["stricter"].append({**entry, "spring_body": str(bb)[:200]})
    elif two_xx(sa) and two_xx(sb):
        d = w.diff(ba, bb)
        if d:
            findings["body"].append({**entry, "diff": d[:5]})
    elif sa != sb or (isinstance(ba, dict) and isinstance(bb, dict) and ba.get("message") != bb.get("message") and sa >= 400):
        findings["code"].append({**entry, "php_msg": str(ba)[:120] if sa != sb or True else "", "spring_msg": str(bb)[:120]})


def with_ids(route, path_ids, *, query=""):
    path = "/" + route["uri"]
    for p, i in zip(route["params"], path_ids):
        path = re.sub(r"\{" + p + r"\??\}", str(i), path, count=1)
    return path + query


def run_read():
    todo = [r for r in ROUTES if r["method"] == "GET" and not SKIP.search(r["uri"]) and ONLY in r["uri"]]
    for n, r in enumerate(todo):
        tables = [table_of(p) for p in r["params"]]
        if any(t is None for t in tables):
            print("테이블 모름", r["uri"], file=sys.stderr)
            continue
        cases = []
        if r["params"]:
            samples = [pick(t, K) for t in tables]
            for k in range(K):
                ids = [s[k % len(s)] if s else 999999999 for s in samples]
                cases.append((with_ids(r, ids), {}, list(zip(tables, ids))))
            ids0 = [s[0] if s else 999999999 for s in samples]
            for c in FOREIGN_CENTERS[:2]:
                cases.append((with_ids(r, ids0), {"X-Center-Id": str(c)}, list(zip(tables, ids0))))
        else:
            cases.append((with_ids(r, []), {}, []))
            for c in FOREIGN_CENTERS[:3]:
                cases.append((with_ids(r, []), {"X-Center-Id": str(c)}, []))
            for col, vals in FILTER_VALUES.items():
                for v in vals:
                    cases.append((with_ids(r, [], query=f"?{col}={v}"), {}, []))
        reset()
        for path, headers, info in cases:
            case = {"method": "GET", "path": path, "as": r["role"], "headers": headers}
            compare(r["uri"], case, r["role"], info, send(case, None))
        print(f"[{n + 1}/{len(todo)}] {r['uri']}", flush=True)


def run_write():
    cases = []
    for f in [HERE / "write-cases.json", *sorted(HERE.glob("write-cases-*.json"))]:
        cases += json.loads(f.read_text())
    cases = [c for c in cases if c.get("as") in IDENT and c["method"] in ("POST", "PATCH", "PUT", "DELETE") and ONLY in c["name"] + c["path"]]
    seen = set()
    header_done = set()
    for n, c in enumerate(cases):
        path, _, query = c["path"].partition("?")
        route = next((r for r in ROUTES if r["method"] == c["method"] and r["role"] == c["as"] and r["rx"].match(path)), None)
        if route is None or not route["params"] or SKIP.search(route["uri"]):
            continue
        # 같은 라우트의 케이스는 하나만 (본문이 유효한 첫 케이스). IDOR_ALL=1 이면 모두
        key = (route["method"], route["uri"], route["role"])
        if key in seen and not os.environ.get("IDOR_ALL"):
            continue
        seen.add(key)
        tables = [table_of(p) for p in route["params"]]
        orig = [int(x) for x in route["rx"].match(path).groups()]
        if any(t is None for t in tables):
            continue
        variants = []
        for pos, (t, oid) in enumerate(zip(tables, orig)):
            for fid in pick(t, 3, oid):
                ids = list(orig)
                ids[pos] = fid
                variants.append((with_ids(route, ids, query=("?" + query) if query else ""), {}, list(zip(tables, ids))))
        if key not in header_done:   # X-Center-Id 변형은 라우트마다 한 번만 (같은 라우트의 다른 본문 케이스는 id 변형만)
            header_done.add(key)
            for fc in FOREIGN_CENTERS[:2]:
                variants.append((c["path"], {"X-Center-Id": str(fc)}, list(zip(tables, orig))))
        w.CASE_NOW = __import__("datetime").datetime.now().replace(microsecond=0)
        if c.get("before") or not CLEAN[0]:
            reset(c.get("before"))
        for path2, headers, info in variants[:8]:
            case = {**c, "path": path2, "headers": {**c.get("headers", {}), **headers}}
            compare(c["name"], case, c["as"], info, send(case, c.get("before")))
        print(f"[{n + 1}/{len(cases)}] {c['name']}", flush=True)


{"read": run_read, "write": run_write}[MODE]()
reset()
print("상태 묶음 (역할, PHP, Spring): 개수", dict(sorted(STATS.items())))
print(f"\n요청 조합 {total}개, 한도 때문에 뺀 것 {findings['throttled']}개")
for key, title in [("leak", "노출 방향: PHP 는 막고 Spring 은 통과"), ("stricter", "Spring 이 더 엄격 (PHP 통과, Spring 막음)"), ("body", "둘 다 통과, 본문이 다름"),
                   ("both_foreign", "둘 다 통과한 남의 행 (확인 필요)"), ("code", "둘 다 막힘, 상태나 문구가 다름")]:
    print(f"\n[{title}] {len(findings[key])}건")
    for x in findings[key][:60]:
        print("  ", json.dumps({k: v for k, v in x.items() if k not in ("case",)}, ensure_ascii=False)[:380])
json.dump(findings, open(f"/tmp/b-idor-{MODE}.json", "w"), ensure_ascii=False)
