#!/usr/bin/env python3
"""PHP 서버의 라우트 목록(METHOD 경로)을 php-routes.txt 로 만든다. gen.py 가 쓴다. 로컬에서 PHP 저장소 경로를 주고 돌린다 (DB 가 필요 없다).
사용: python3 deploy/nginx/gen-php-routes.py <PHP 저장소> > deploy/nginx/php-routes.txt"""
import json, re, subprocess, sys
php = "/opt/homebrew/opt/php@8.5/bin/php"
raw = subprocess.run([php, "artisan", "route:list", "--json"], cwd=sys.argv[1], capture_output=True, text=True).stdout
out = set()
for r in json.loads(raw[raw.index("["):]):
    if not r["uri"].startswith("api/"):
        continue
    path = re.sub(r"\{[^}]+\}", "{}", "/" + r["uri"])
    for m in re.split(r"[|]", r["method"]):
        if m != "HEAD":
            out.add((m, path))
print("# 자동 생성 (gen-php-routes.py). PHP 라우트 목록. 직접 고치지 않는다.")
for m, p in sorted(out):
    print(m, p)
