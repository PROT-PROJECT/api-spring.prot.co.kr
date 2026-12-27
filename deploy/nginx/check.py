#!/usr/bin/env python3
"""nginx 지도(prot-routes.conf)가 PHP 라우트 전체와 맞는지 메서드별로 검사한다.
 1) 지도가 spring 으로 보내는 (메서드, 경로)에는 Spring 핸들러가 있어야 한다 (없으면 404)
 2) Spring 핸들러가 있는 (메서드, 경로)는 지도가 spring 으로 보내야 한다 (php-only.txt 에 적은 것은 예외)
 3) 쓰기를 spring 으로 보내는 경로에는 contract/write-cases*.json 검증 케이스가 있어야 한다 (--strict-cases 면 실패, 아니면 경고)
사용: php artisan route:list --json --path=api > routes.json; python3 deploy/nginx/check.py routes.json [--strict-cases]"""
import json, re, sys, pathlib, glob

sys.path.insert(0, str(pathlib.Path(__file__).parent))
import gen

root = gen.ROOT
conf = (root / "deploy/nginx/prot-routes.conf").read_text()
rules = [(re.compile(f"({m.group(1)}):({m.group(2)})/?"), m.group(3))
         for m in re.finditer(r'"~\^\(([^)]*)\):\((.*)\)/\?\$" (spring_w|spring_x|spring);', conf)]


def backend(method, sample):
    key = f"{method}:{sample}"
    for rx, tag in rules:
        if rx.fullmatch(key):
            return tag
    return "php"


handlers = gen.handlers()
excluded = gen.php_only()
norm = gen.norm

bad_missing, bad_unrouted, php_routes = [], [], set()
for r in json.load(open(sys.argv[1])):
    path = "/" + r["uri"]
    sample = re.sub(r"\{[^}]+\}", "1", path)
    for m in r["method"].split("|"):
        if m == "HEAD":
            continue
        php_routes.add((m, norm(path)))
        tag = backend(m, sample)
        has = (m, norm(path)) in handlers
        if tag != "php" and not has:
            bad_missing.append(f"{m} {path}")
        if has and tag == "php" and (m, norm(path)) not in excluded:
            bad_unrouted.append(f"{m} {path}")
        if tag == "spring_w" and m == "GET" or tag == "spring" and m != "GET" or tag == "spring_x" and m not in ("GET", "PATCH"):
            bad_missing.append(f"메서드 구분이 틀림: {m} {path}")

for h in sorted(handlers - php_routes):
    print("PHP 에 없는 Spring 경로:", *h)
for e in sorted(excluded - handlers):
    print("php-only.txt 에 적었지만 Spring 핸들러가 없음:", *e)

# 쓰기 검증 케이스
cases = set()
for f in glob.glob(str(root / "contract/write-cases*.json")):
    for c in json.load(open(f)):
        cases.add((c["method"].upper(), re.sub(r"\d+", "{}", c["path"].split("?")[0])))
no_case = []
for meth, path in gen.routes():
    if meth == "GET":
        continue
    if not any(cm == meth and cp == path for cm, cp in cases):
        no_case.append(f"{meth} {path}")

print(f"Spring 핸들러 {len(handlers)}개 (php-only {len(excluded)}개), PHP 라우트 {len(php_routes)}개")
for p in bad_missing:
    print("지도는 spring 인데 Spring 핸들러가 없음:", p)
for p in bad_unrouted:
    print("Spring 핸들러가 있는데 지도가 php 로 보냄:", p)
for p in no_case:
    print("쓰기 검증 케이스 없음:", p)
strict = "--strict-cases" in sys.argv
sys.exit(1 if bad_missing or bad_unrouted or (strict and no_case) else 0)
