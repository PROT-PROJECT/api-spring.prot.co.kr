#!/usr/bin/env python3
"""nginx 지도(prot-routes.conf)가 맞는지 PHP 의 GET 경로 전체로 검사한다.
 1) 지도가 spring 으로 보내는 GET 경로는 Spring 에 실제 핸들러가 있어야 한다 (없으면 404)
 2) Spring 핸들러가 있는 경로는 지도가 spring 으로 보내야 한다 (안 보내면 옮긴 보람이 없다)
사용: php artisan route:list --json --path=api > routes.json; python3 deploy/nginx/check.py routes.json"""
import json, re, sys, pathlib

root = pathlib.Path(__file__).resolve().parents[2]
conf = (root / "deploy/nginx/prot-routes.conf").read_text()
spring_re = re.compile("|".join(re.findall(r'"~\^\(GET\|HEAD\):\((.*)\)/\?\$" spring;', conf)))

handlers = set()
for f in (root / "src/main/java").rglob("*.java"):
    text = f.read_text()
    for m in re.finditer(r'@GetMapping\(\s*(?:value\s*=\s*)?"([^"]+)"', text):
        handlers.add(re.sub(r"\{[^}]+\}", "{}", m.group(1)))

def norm(path):
    return re.sub(r"\{[^}]+\}", "{}", path)

bad_missing, bad_unrouted = [], []
php_get = set()
for r in json.load(open(sys.argv[1])):
    if "GET" not in r["method"].split("|"):
        continue
    path = "/" + r["uri"]
    php_get.add(norm(path))
    sample = re.sub(r"\{[^}]+\}", "1", path)
    routed = bool(spring_re.fullmatch(sample))
    has = norm(path) in handlers
    if routed and not has:
        bad_missing.append(path)
    if has and not routed:
        bad_unrouted.append(path)
for h in sorted(handlers - php_get):
    print("PHP 에 없는 Spring 경로:", h)
print(f"Spring 핸들러 {len(handlers)}개, PHP GET 경로 {len(php_get)}개")
for p in bad_missing:
    print("지도는 spring 인데 Spring 핸들러가 없음:", p)
for p in bad_unrouted:
    print("Spring 핸들러가 있는데 지도가 php 로 보냄:", p)
sys.exit(1 if bad_missing or bad_unrouted else 0)
