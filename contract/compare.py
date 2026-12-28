#!/usr/bin/env python3
"""PHP(Laravel)와 Spring 의 응답이 같은지 경로별로 비교한다 (옮긴 API 를 운영에 전환하기 전의 확인).

사용: python3 contract/compare.py [PHP 주소] [Spring 주소]
기본값: http://localhost:8199  http://localhost:8080
같은 DB 를 보고 있어야 한다. JSON 은 파싱해서 비교하므로 유니코드 이스케이프 차이는 무시한다.
"""
import json
import math
import os
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

PHP = (sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8199").rstrip("/")
SPRING = (sys.argv[2] if len(sys.argv) > 2 else "http://localhost:8080").rstrip("/")

CASES = json.load(open(os.environ.get("CASES_FILE") or __file__.replace("compare.py", "cases.json")))  # CASES_FILE: 다른 케이스 파일(웹 모양 쿼리 등)
# MASK=1 이면 값이 다른 곳은 값을 찍지 않고 키 경로와 타입만 찍는다 (운영 DB 덤프처럼 개인정보가 든 데이터로 돌릴 때. 상태 코드, 배열 길이, 있고 없는 키 이름만 남는다)
MASK = bool(os.environ.get("MASK"))
# ONLY=경로조각 이면 그 조각이 든 경로만 비교한다 (새 경로를 옮길 때 빠르게 확인)
if os.environ.get("ONLY"):
    CASES = [c for c in CASES if os.environ["ONLY"] in (c["path"] if isinstance(c, dict) else c)]


# 로그인 요청은 {"path": ..., "as": "user", "headers": {...}} 로 쓴다. 토큰은 PHP 서버가 발급한 것을 쓴다 (같은 JWT_SECRET 을 보는지도 확인된다)
PHP_DIR = os.environ.get("PHP_API_DIR", os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "api.prot.co.kr"))
TOKEN_SCRIPT = r"""
$login = fn ($guard, $model) => auth($guard)->login($model::first());
$user = $login("api", App\Models\User::class);
$loggedOut = Tymon\JWTAuth\Facades\JWTAuth::fromUser(App\Models\User::first());
Tymon\JWTAuth\Facades\JWTAuth::setToken($loggedOut)->invalidate();
Tymon\JWTAuth\Facades\JWTAuth::unsetToken();
echo json_encode([
    "user" => $user,
    "trainer" => $login("trainer", App\Models\Trainer::class),
    "owner" => $login("owner", App\Models\Owner::class),
    "admin" => $login("admin", App\Models\Admin::class),
    "logged_out" => $loggedOut,
    "expired" => (function () {
        // 발급기는 만료된 토큰을 만들지 않으므로 직접 서명한다
        $b64 = fn ($d) => rtrim(strtr(base64_encode($d), "+/", "-_"), "=");
        $head = $b64(json_encode(["typ" => "JWT", "alg" => "HS256"]));
        $prv = sha1(App\Models\User::class);
        $body = $b64(json_encode(["iss" => "x", "iat" => time() - 100, "exp" => time() - 10, "nbf" => time() - 100, "jti" => "expiredtoken0001", "sub" => "1", "prv" => $prv]));
        return "$head.$body." . $b64(hash_hmac("sha256", "$head.$body", config("jwt.secret"), true));
    })(),
]);
"""


def make_tokens():
    env = {**os.environ, "DB_CONNECTION": "mysql", "DB_HOST": "127.0.0.1", "DB_PORT": os.environ.get("DB_PORT", "3307"), "DB_DATABASE": "prot", "DB_USERNAME": "root", "DB_PASSWORD": "root"}
    php = os.environ.get("PHP_BIN", "/opt/homebrew/opt/php@8.5/bin/php")
    raw = subprocess.run([php, "artisan", "tinker", "--execute", TOKEN_SCRIPT], cwd=PHP_DIR, env=env, capture_output=True, text=True).stdout
    if "{" not in raw:
        sys.exit("토큰을 만들지 못했습니다 (PHP 서버 저장소/DB 확인):\n" + raw[:500])
    tokens = json.loads(raw[raw.index("{"):])
    tokens["tampered"] = tokens["user"][:-3] + ("AAA" if not tokens["user"].endswith("AAA") else "BBB")
    tokens["garbage"] = "abc.def.ghi"
    return tokens


TOKENS = make_tokens() if any(isinstance(c, dict) for c in CASES) else {}


def fetch(base, case):
    path = case["path"] if isinstance(case, dict) else case
    headers = {"Accept": "application/json", **(case.get("headers", {}) if isinstance(case, dict) else {})}
    if isinstance(case, dict) and case.get("as"):
        headers["Authorization"] = "Bearer " + TOKENS[case["as"]]
    req = urllib.request.Request(base + urllib.parse.quote(path, safe="/?&=%:+,"), headers=headers)
    try:
        with urllib.request.urlopen(req) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, raw.decode("utf-8", "replace")[:200]


# 로컬 PHP 는 APP_DEBUG 라 오류 응답에 디버그 정보가 붙는다. 운영(debug off)에는 없으므로 비교에서 뺀다
DEBUG_KEYS = {"exception", "file", "line", "trace"}


def normalize(value, base):
    if isinstance(value, str):
        return value.replace(base, "<BASE>")
    if isinstance(value, list):
        return [normalize(v, base) for v in value]
    if isinstance(value, dict):
        return {k: normalize(v, base) for k, v in value.items()}
    return value


def value_diff(path, a, b):
    if MASK:
        return f"{path}: 값이 다름 (PHP {type(a).__name__} / Spring {type(b).__name__})"
    return f"{path}: PHP {a!r} / Spring {b!r}"


def diff(a, b, path=""):
    if isinstance(a, dict) and isinstance(b, dict):
        out = []
        for k in sorted(set(a) | set(b)):
            if k not in a:
                out.append(f"{path}.{k}: PHP 에 없음")
            elif k not in b:
                out.append(f"{path}.{k}: Spring 에 없음")
            else:
                out += diff(a[k], b[k], f"{path}.{k}")
        return out
    if isinstance(a, list) and isinstance(b, list):
        if len(a) != len(b):
            return [f"{path}: 길이 PHP {len(a)} / Spring {len(b)}"]
        return [d for i, (x, y) in enumerate(zip(a, b)) for d in diff(x, y, f"{path}[{i}]")]
    if isinstance(a, (int, float)) and isinstance(b, (int, float)) and not isinstance(a, bool) and not isinstance(b, bool):
        return [] if math.isclose(a, b, abs_tol=1e-9) else [value_diff(path, a, b)]
    return [] if a == b else [value_diff(path, a, b)]


failed = 0
for case in CASES:
    path = case["path"] + "  [" + case.get("as", "") + " " + json.dumps(case.get("headers", {}), ensure_ascii=False) + "]" if isinstance(case, dict) else case
    sa, ja = fetch(PHP, case)
    sb, jb = fetch(SPRING, case)
    if sa >= 400 and isinstance(ja, dict):
        ja = {k: v for k, v in ja.items() if k not in DEBUG_KEYS}
    problems = [] if sa == sb else [f"상태 코드 PHP {sa} / Spring {sb}"]
    problems += diff(normalize(ja, PHP), normalize(jb, SPRING))
    print(("OK   " if not problems else "FAIL ") + path)
    for p in problems[:8]:
        print("       " + p)
    failed += bool(problems)

print(f"\n{len(CASES) - failed}/{len(CASES)} 같음")
sys.exit(1 if failed else 0)
