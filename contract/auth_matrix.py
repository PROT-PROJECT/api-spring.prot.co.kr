#!/usr/bin/env python3
"""인증 게이트 비교: PHP 라우트 전체를 (토큰 없음, 잘못된 토큰들, 다른 역할, 맞는 역할) 로 PHP 와 Spring 에 보내 상태 코드를 비교한다.
401 / 403 / 그 외(통과) 세 종류로 묶어 비교한다. 맞는 역할 요청은 id 를 999999999 로 보내 DB 가 바뀌지 않게 하지만 본문 없는 쓰기는 성공할 수 있으므로 끝나면 기준 DB 를 되돌린다.
사용: PHP_URL=.. SPRING_URL=.. PHP_API_DIR=.. DB_PORT=.. python3 contract/auth_matrix.py [경로 조각]   (PHP 라우트 목록은 artisan route:list --json)
결과: 다른 줄만 출력하고 '사용자 정보 노출 방향'(PHP 는 막는데 Spring 은 통과)을 먼저 보인다."""
import json, os, pathlib, re, subprocess, sys, urllib.error, urllib.request

HERE = pathlib.Path(__file__).resolve().parent
PHP, SPRING = os.environ.get("PHP_URL", "http://localhost:8199"), os.environ.get("SPRING_URL", "http://localhost:8080")
PHP_DIR = os.environ.get("PHP_API_DIR", str(HERE.parent.parent / "api.prot.co.kr"))
_src = (HERE / "compare.py").read_text()
_g = {"__name__": "x", "__file__": str(HERE / "compare.py")}
exec(_src[:_src.index("TOKENS = make_tokens()")], _g)
TOKENS = _g["make_tokens"]()
ROLES = ["user", "trainer", "owner", "admin"]
# 관리자 역할(SUPER 말고 GENERAL, SETTLEMENT)로 막히는 경로를 보려고 관리자를 더 만든다 (끝나면 DB 를 되돌려야 한다)
_mk = r"""foreach (["GENERAL", "SETTLEMENT"] as $role) {
  $a = App\Models\Admin::query()->firstOrCreate(["email" => "m$role@x.kr"], ["password" => "x", "name" => "m$role", "role" => $role]);
  $t[$role] = Tymon\JWTAuth\Facades\JWTAuth::fromUser($a);
}
echo json_encode($t);"""
_o = subprocess.run([os.environ.get("PHP_BIN", "/opt/homebrew/opt/php@8.5/bin/php"), "artisan", "tinker", "--execute", "$t = [];" + _mk], cwd=PHP_DIR, env={**os.environ, "DB_CONNECTION": "mysql", "DB_HOST": "127.0.0.1", "DB_PORT": os.environ.get("DB_PORT", "3307"), "DB_DATABASE": "prot", "DB_USERNAME": "root", "DB_PASSWORD": "root"}, capture_output=True, text=True).stdout
_t = json.loads(_o[_o.index("{"):])
TOKENS["admin_general"], TOKENS["admin_settlement"] = _t["GENERAL"], _t["SETTLEMENT"]
BAD = ["logged_out", "expired", "tampered", "garbage"]
# 로그아웃, 탈퇴는 토큰이나 계정을 없애 뒤 요청을 망친다
SKIP = re.compile(r"logout|/withdraw|^api/(owner/)?(me|account)$|^api/trainer/me$")
only = sys.argv[1] if len(sys.argv) > 1 else ""

env = {**os.environ, "DB_CONNECTION": "mysql", "DB_HOST": "127.0.0.1", "DB_PORT": os.environ.get("DB_PORT", "3307"), "DB_DATABASE": "prot", "DB_USERNAME": "root", "DB_PASSWORD": "root"}
raw = subprocess.run([os.environ.get("PHP_BIN", "/opt/homebrew/opt/php@8.5/bin/php"), "artisan", "route:list", "--json"], cwd=PHP_DIR, env=env, capture_output=True, text=True).stdout
routes = []
for r in json.loads(raw[raw.index("["):]):
    if not r["uri"].startswith("api/") or "api" not in r["middleware"]:
        continue
    for m in r["method"].split("|"):
        if m not in ("HEAD", "OPTIONS"):
            routes.append((m, "/" + re.sub(r"\{[^}]+\??\}", "999999999", r["uri"]), r["uri"], r["middleware"]))
routes = [x for x in routes if only in x[1]]


def call(base, method, path, token):
    h = {"Accept": "application/json", "Content-Type": "application/json"}
    if token:
        h["Authorization"] = "Bearer " + token
    req = urllib.request.Request(base + path, data=b"{}" if method in ("POST", "PUT", "PATCH", "DELETE") else None, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status
    except urllib.error.HTTPError as e:
        body = e.read().decode("utf-8", "ignore")
        try:
            body = json.loads(body).get("message", "")  # PHP 는 한글을 \\u 로 내보낸다
        except ValueError:
            pass
        if "요청이 너무 많습니다" in body:
            return 429
        return e.code
    except Exception:
        return 0


def kind(code):
    return {401: "401", 403: "403", 429: "429"}.get(code, "통과")


def expected(mw):
    s = " ".join(mw)
    for role, name in [("user", "UserMiddleware"), ("trainer", "TrainerMiddleware"), ("owner", "OwnerMiddleware"), ("admin", "AdminMiddleware")]:
        if name in s:
            return role
    return "공개"


rows, leak, other, throttled = [], [], [], []
# 쓰기 중 DB 를 바꾸는 맞는 역할 요청은 마지막에 (읽기 먼저)
order = sorted(routes, key=lambda x: x[0] != "GET")
for method, path, uri, mw in order:
    if SKIP.search(uri):
        continue
    exp = expected(mw)
    tries = [("없음", None)] + [(b, TOKENS[b]) for b in BAD] + [(r, TOKENS[r]) for r in ROLES] + ([("admin_general", TOKENS["admin_general"]), ("admin_settlement", TOKENS["admin_settlement"])] if exp == "admin" else [])
    line = {}
    for label, tok in tries:
        a, b = call(PHP, method, path, tok), call(SPRING, method, path, tok)
        line[label] = (a, b)
        if 429 in (a, b):
            throttled.append((method, path, exp, label, tok))
            continue
        if kind(a) != kind(b):
            (leak if (kind(a) in ("401", "403") and kind(b) == "통과") else other).append((method, path, exp, label, a, b))
    rows.append((method, path, exp, line))

import time
for i, (method, path, exp, label, tok) in enumerate(throttled):
    if i % 8 == 0:
        time.sleep(65)  # PHP, Spring 모두 IP 당 1분 20번 (throttle) 이라 나눠 다시 보낸다
    a, b = call(PHP, method, path, tok), call(SPRING, method, path, tok)
    if kind(a) != kind(b):
        (leak if (kind(a) in ("401", "403") and kind(b) == "통과") else other).append((method, path, exp, label + "(throttle 다시)", a, b))
print(f"라우트 {len(rows)}개 (요청 {len(rows) * (1 + len(BAD) + len(ROLES))}번 x 2) 기대 역할별:")
from collections import Counter
print(dict(Counter(r[2] for r in rows)))
print(f"\n[노출 방향: PHP 는 막고 Spring 은 통과] {len(leak)}건")
for x in leak:
    print("  ", *x)
print(f"\n[그 밖의 다른 점] {len(other)}건")
for x in other:
    print("  ", *x)
json.dump([{"method": m, "path": p, "expect": e, "codes": {k: list(v) for k, v in l.items()}} for m, p, e, l in rows], open("/tmp/b-auth-matrix.json", "w"), ensure_ascii=False)
