#!/usr/bin/env python3
"""Spring 이 처리하는 경로(auth/*Routes.java 의 PATTERNS)로 nginx map 파일을 만든다.
Spring 은 GET 만 처리한다. GET, HEAD 이면서 경로가 PATTERNS 에 맞으면 spring, 나머지는 모두 php.
사용: python3 deploy/nginx/gen.py > deploy/nginx/prot-routes.conf"""
import re, pathlib, sys

root = pathlib.Path(__file__).resolve().parents[2] / "src/main/java/kr/co/prot/api"
patterns = ["/api/centers", "/api/centers/*"]  # SecurityConfig 의 permitAll
for name in ("UserRoutes", "TrainerRoutes", "OwnerRoutes", "AdminRoutes"):
    text = (root / "auth" / f"{name}.java").read_text()
    patterns += re.findall(r'"(/api/[^"]*)"', text)
patterns = sorted(set(patterns))

def regex(p):
    return re.escape(p).replace(r"\*", "[^/]+")

# nginx 는 설정 값 하나가 4096 자를 넘으면 읽지 못한다. 정규식을 여러 줄로 나눈다 (map 은 먼저 맞는 줄을 쓴다)
chunks, cur = [], []
for p in patterns:
    if sum(len(x) + 1 for x in cur) + len(regex(p)) > 2500:
        chunks.append(cur)
        cur = []
    cur.append(regex(p))
chunks.append(cur)
print("# 자동 생성 (deploy/nginx/gen.py). 직접 고치지 않는다.")
print("# 경로를 PHP 로 되돌리려면 gen.py 의 DISABLED 환경 변수 또는 prot-disabled.conf 에 적는다.")
print('map "$request_method:$uri" $prot_backend_auto {')
print("    default php;")
for c in chunks:
    print(f'    "~^(GET|HEAD):({"|".join(c)})/?$" spring;')
print("}")
