#!/usr/bin/env python3
"""PHP(Laravel)와 Spring 의 응답이 같은지 경로별로 비교한다 (옮긴 API 를 운영에 전환하기 전의 확인).

사용: python3 contract/compare.py [PHP 주소] [Spring 주소]
기본값: http://localhost:8199  http://localhost:8080
같은 DB 를 보고 있어야 한다. JSON 은 파싱해서 비교하므로 유니코드 이스케이프 차이는 무시한다.
"""
import json
import math
import sys
import urllib.error
import urllib.request

PHP = (sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8199").rstrip("/")
SPRING = (sys.argv[2] if len(sys.argv) > 2 else "http://localhost:8080").rstrip("/")

CASES = json.load(open(__file__.replace("compare.py", "cases.json")))


def fetch(base, path):
    req = urllib.request.Request(base + path, headers={"Accept": "application/json"})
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
        return [] if math.isclose(a, b, abs_tol=1e-9) else [f"{path}: PHP {a!r} / Spring {b!r}"]
    return [] if a == b else [f"{path}: PHP {a!r} / Spring {b!r}"]


failed = 0
for path in CASES:
    sa, ja = fetch(PHP, path)
    sb, jb = fetch(SPRING, path)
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
