#!/usr/bin/env python3
"""웹 화면이 보내는 GET 쿼리 모양으로 케이스를 만든다 (cases.json 의 GET 경로마다).
 - useQueryForm 의 빈 조건은 빈 문자열로 간다 (word=&status=...), axios 는 null, undefined 를 빼고 배열은 a[]=x 로 보낸다
 - 만든 파일을 CASES_FILE 로 compare.py 에 준다:  python3 contract/web_query_cases.py > /tmp/web-cases.json; CASES_FILE=/tmp/web-cases.json python3 contract/compare.py PHP Spring"""
import json, pathlib, sys
HERE = pathlib.Path(__file__).resolve().parent
cases = json.loads((HERE / "cases.json").read_text())
EMPTY = "word=&search_word=&status=&type=&part=&tab=&order_by=&career_range=&start_hour=&end_hour=&started_at=&ended_at=&ownership=&is_mine=&period=&sort=&date="
VARIANTS = {
    "빈 조건": EMPTY,
    "빈 조건 + 쪽": EMPTY + "&page=1&per_page=5",
    "배열 a[]": "specialties[]=DIET&specialties[]=REHAB&page=1",
    "배열 a[0]": "specialties[0]=DIET&specialties[1]=REHAB",
    "참거짓 글자": "is_mine=true&is_banner=true&is_responded=false&is_device_location=1",
}
seen, out = set(), []
for c in cases:
    d = c if isinstance(c, dict) else {"path": c}
    base = d["path"].split("?")[0]
    key = (base, d.get("as"), json.dumps(d.get("headers", {}), sort_keys=True))
    if key in seen:
        continue
    seen.add(key)
    for name, q in VARIANTS.items():
        out.append({**d, "path": base + "?" + q})
json.dump(out, sys.stdout, ensure_ascii=False)
