#!/usr/bin/env python3
"""SQL 주입 시험: Spring 이 처리하는 모든 GET 라우트에, 소스에서 찾은 모든 요청 변수 이름(order_by, per_page, word, status ...)을 하나씩 SQL 주입 문자열로 보내
(1) 5xx, (2) 느려짐(sleep 주입), (3) 본문에 SQL 오류 흔적이 나오는 것을 찾는다. 읽기 요청만 보내 DB 는 바뀌지 않는다.
사용: SPRING_URL=.. PHP_URL=.. PHP_API_DIR=.. DB_PORT=.. python3 contract/sqli_probe.py [경로 조각]
이상이 있으면 PHP 에도 같은 요청을 보내 같은 상태인지 함께 보인다."""
import json, os, re, subprocess, sys, time, urllib.error, urllib.parse, urllib.request, concurrent.futures as cf
import write_compare as w

HERE = w.HERE
ONLY = sys.argv[1] if len(sys.argv) > 1 else ""
SRC = HERE.parent / "src" / "main" / "java"
names = set()
for f in SRC.rglob("*.java"):
    t = f.read_text()
    names.update(re.findall(r'(?:rules|r)\.(?:get|filled|required|string|in|inAlso|integerBetween|integerWithin|date|dateYmd|bool|isTrue|numericBetween|uuid|requiredWith|greaterThan|afterOrEqual)\(\s*"([a-z_][a-z0-9_.]*)"', t))
    names.update(re.findall(r'params\.get\(\s*"([a-z_][a-z0-9_]*)"', t))
    names.update(re.findall(r'@RequestParam\((?:value\s*=\s*)?"([a-z_][a-z0-9_]*)"', t))
names |= {"order_by", "order_direction", "sort", "direction", "per_page", "page", "word", "search", "q", "ids", "status", "tab", "type", "role", "part", "center_id", "user_id", "trainer_id", "owner_id"}
names = sorted(n for n in names if "." not in n)
PAYLOADS = ["' or 1=1 --", "1; drop table users; --", "\\", "\\' or sleep(3) #", "＇ or ＇1＇=＇1", "id desc, (select sleep(3))", "`", "`id`", "1) or sleep(3) or (1",
            "%27%20or%201%3D1", "99999999999999999999", "-1", "0x1", "a' union select 1,2,3 -- ", "'; select sleep(3); --"]
MARK = re.compile(r"SQL|syntax|jdbc|MySQL|mysql|Exception|BadSql|Hibernate|springframework|java\.", re.I)

raw = subprocess.run([os.environ.get("PHP_BIN", "/opt/homebrew/opt/php@8.5/bin/php"), "artisan", "route:list", "--json"], cwd=os.environ.get("PHP_API_DIR"),
                     env={**os.environ, "DB_CONNECTION": "mysql", "DB_HOST": "127.0.0.1", "DB_PORT": os.environ.get("DB_PORT", "3307"), "DB_DATABASE": "prot", "DB_USERNAME": "root", "DB_PASSWORD": "root"}, capture_output=True, text=True).stdout
ROUTES = []
for r in json.loads(raw[raw.index("["):]):
    if not r["uri"].startswith("api/") or "GET" not in r["method"].split("|") or "api" not in r["middleware"] or ONLY not in r["uri"]:
        continue
    mw = " ".join(r["middleware"])
    role = next((n for n, m in [("user", "UserMiddleware"), ("trainer", "TrainerMiddleware"), ("owner", "OwnerMiddleware"), ("admin", "AdminMiddleware")] if m in mw), None)
    if re.search(r"logout|broadcasting|/me$", r["uri"]):
        continue
    ROUTES.append((re.sub(r"\{\w+\??\}", "1", "/" + r["uri"]), role))


def get(base, path, role, query):
    h = {"Accept": "application/json"}
    if role:
        h["Authorization"] = "Bearer " + w.TOKENS[role]
    t = time.time()
    try:
        with urllib.request.urlopen(urllib.request.Request(base + path + "?" + query, headers=h), timeout=30) as resp:
            return resp.status, resp.read().decode("utf-8", "replace"), time.time() - t
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace"), time.time() - t
    except Exception as e:
        return 0, str(e), time.time() - t


def probe(args):
    path, role, name, payload, array = args
    q = urllib.parse.quote(name + ("[]" if array else ""), safe="[]") + "=" + urllib.parse.quote(payload, safe="")
    s, body, el = get(w.SPRING, path, role, q)
    bad = s >= 500 or s == 0 or el > 2.5 or (s < 400 and MARK.search(body)) or (s >= 400 and re.search(r"SQL|jdbc|MySQL|BadSql|springframework", body))
    return (path, role, name, payload, array, s, round(el, 1), q) if bad else None


jobs = [(p, r, n, pl, arr) for p, r in ROUTES for n in names for pl in PAYLOADS for arr in (False,) ]
jobs += [(p, r, n, PAYLOADS[0], True) for p, r in ROUTES for n in names]
print(f"라우트 {len(ROUTES)}개, 변수 이름 {len(names)}개, 요청 {len(jobs)}개", flush=True)
found = []
with cf.ThreadPoolExecutor(8) as ex:
    for i, res in enumerate(ex.map(probe, jobs, chunksize=50)):
        if res:
            found.append(res)
        if i % 20000 == 0:
            print(i, len(found), flush=True)
print(f"\n이상 {len(found)}건")
seen = set()
for path, role, name, payload, arr, s, el, q in found:
    key = (path, name, s)
    if key in seen:
        continue
    seen.add(key)
    ps, pb, pel = get(w.PHP, path, role, q)
    print(f"  {path} [{role}] {name}{'[]' if arr else ''}={payload!r}: Spring {s} ({el}s) / PHP {ps} ({round(pel, 1)}s)")
json.dump(found, open("/tmp/b-sqli.json", "w"), ensure_ascii=False)
