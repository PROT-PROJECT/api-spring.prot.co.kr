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
# 웹 화면의 PATCH 는 POST + _method=patch 로 오므로, PHP 의 POST, PATCH 라우트가 모두 Spring 에 있는 경로의 POST 는 PATCH 핸들러만 있어도 spring 이다.
# 하나라도 PHP 에 남은 경로의 POST 는 Spring 에 핸들러가 있어도 php 로 간다 (gen.post_for_spoofed_patch)
spoof_on, spoof_off = gen.post_for_spoofed_patch(set(gen.routes()))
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
        spoof = m == "POST" and norm(path) in spoof_on
        if tag != "php" and not has and not spoof:
            bad_missing.append(f"{m} {path}")
        if has and tag == "php" and (m, norm(path)) not in excluded and not (m == "POST" and norm(path) in spoof_off):
            bad_unrouted.append(f"{m} {path}")
        if m == "POST" and tag == "php" and norm(path) in spoof_on and ("POST", norm(path)) not in excluded:
            bad_unrouted.append(f"PATCH 를 POST 로 보내면 PHP 로 감: {m} {path}")
        if tag == "spring_w" and m == "GET" or tag == "spring" and m != "GET":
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
    if (meth, path) not in php_routes:
        continue   # PHP 에 없는 Spring 전용 라우트는 PHP 와 비교할 수 없어 JUnit 으로 시험한다 (예: SocialLoginTest)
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
