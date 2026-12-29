#!/usr/bin/env python3
"""Spring 컨트롤러의 매핑(@Get/@Post/@Patch/@Put/@DeleteMapping, @RequestMapping)에서 메서드별 경로 지도를 만든다.
 - GET 은 spring (HEAD 포함), 쓰기(POST/PATCH/PUT/DELETE)는 spring_w. 나머지는 모두 php.
 - PHP 에 남길 라우트는 deploy/nginx/php-only.txt 에 "METHOD 경로" 한 줄씩 적는다 (예: "POST /api/trainer/pt-products").
사용: python3 deploy/nginx/gen.py > deploy/nginx/prot-routes.conf"""
import re, pathlib, sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
WRITE = ("POST", "PATCH", "PUT", "DELETE")


def handlers():
    """Spring 핸들러 전체: {(METHOD, 경로 패턴)}. 경로 변수는 {} 로 줄인다"""
    out = set()
    ann = re.compile(r'@(?:[\w.]*\.)?(Get|Post|Put|Patch|Delete)Mapping\(\s*(?:(?:value|path)\s*=\s*)?(\{[^}]*\}|"[^"]+")')
    req = re.compile(r'@(?:[\w.]*\.)?RequestMapping\(\s*value\s*=\s*"([^"]+)"\s*,\s*method\s*=\s*\{?([^})]*)\}?\)')
    for f in (ROOT / "src/main/java").rglob("*.java"):
        text = f.read_text()
        for m in ann.finditer(text):
            for path in re.findall(r'"([^"]+)"', m.group(2)):
                out.add((m.group(1).upper(), norm(path)))
        for m in req.finditer(text):
            for meth in re.findall(r"RequestMethod\.(\w+)", m.group(2)):
                out.add((meth, norm(m.group(1))))
    # 놓친 매핑이 없는지 확인 (매핑 주석 수와 찾은 수가 다르면 정규식을 고친다)
    total = sum(len(re.findall(r"@(?:[\w.]*\.)?(?:Get|Post|Put|Patch|Delete|Request)Mapping\b", f.read_text()))
                for f in (ROOT / "src/main/java").rglob("*.java"))
    if total != sum(1 for _ in ann_all(ann, req)):
        print(f"경고: 매핑 주석 {total}개 중 일부를 읽지 못했다", file=sys.stderr)
    # /internal/* (스케줄러 등)은 nginx 밖에서 부르는 경로라 지도에 넣지 않는다
    return {h for h in out if h[1].startswith("/api/")}


def ann_all(ann, req):
    for f in (ROOT / "src/main/java").rglob("*.java"):
        text = f.read_text()
        yield from ann.finditer(text)
        yield from req.finditer(text)


def norm(p):
    return re.sub(r"\{[^}]+\}", "{}", p)


def php_only():
    f = ROOT / "deploy/nginx/php-only.txt"
    out = set()
    if f.exists():
        for line in f.read_text().splitlines():
            line = line.split("#")[0].strip()
            if line:
                meth, path = line.split(None, 1)
                out.add((meth.upper(), norm(path.strip())))
    return out


def fallback_501():
    """Spring 이 특정 경우에만 501 로 답하는 라우트 (fallback-501.txt). nginx 가 501 이면 PHP 로 다시 보낸다"""
    f = ROOT / "deploy/nginx/fallback-501.txt"
    out = set()
    if f.exists():
        for line in f.read_text().splitlines():
            line = line.split("#")[0].strip()
            if line:
                meth, path = line.split(None, 1)
                out.add((meth.upper(), norm(path.strip())))
    return out


def routes():
    """지도가 Spring 으로 보내는 (METHOD, 경로 패턴). GET 은 HEAD 도 같이"""
    return sorted(h for h in handlers() if h not in php_only())


def php_routes():
    """PHP 라우트 전체 {(METHOD, 경로 패턴)} (php-routes.txt, gen-php-routes.py 로 만든다)"""
    f = ROOT / "deploy/nginx/php-routes.txt"
    out = set()
    if f.exists():
        for line in f.read_text().splitlines():
            if line.strip() and not line.startswith("#"):
                m, p = line.split(None, 1)
                out.add((m, p.strip()))
    return out


def post_for_spoofed_patch(sp):
    """웹 화면은 PATCH 를 POST + _method=patch 본문 필드로 보낸다. nginx 는 본문을 못 봐서 POST 와 PATCH 를 구분하지 못한다.
    같은 경로에서 PHP 가 가진 POST, PATCH 라우트를 모두 Spring 이 처리할 때만 POST 를 Spring 으로 보낸다 (하나라도 PHP 에 남으면 POST 는 PHP).
    PHP 에 PATCH 라우트가 없는 Spring 전용 PATCH(예: /api/admin/access-requests/{id})도 웹은 POST + _method=patch 로 보내므로, Spring 이 PATCH 를 처리하면 그 POST 도 Spring 으로 보낸다.
    (웹은 PATCH 만 이렇게 보낸다. PUT, DELETE 는 그대로 보낸다: prot.co.kr lib/util/axiosInstance.js)
    반환: (Spring 으로 보낼 POST 경로 집합, PHP 에 남길 POST 경로 집합)"""
    php = php_routes()
    if not php:
        return set(), set()
    served = set(sp)
    spring_only = {p for m, p in served if m == "PATCH" and (m, p) not in php}
    on, off = set(), set()
    for path in {p for m, p in php if m in ("POST", "PATCH")} | spring_only:
        want = {m for m in ("POST", "PATCH") if (m, path) in php} | ({"PATCH"} if path in spring_only else set())
        if all((m, path) in served for m in want):
            on.add(path)
        else:
            off.add(path)
    return on, off


def regex(p):
    # {} 는 한 구간, 정규식 특수문자는 모두 이스케이프
    return re.escape(p).replace(r"\{\}", "[^/]+").replace("{}", "[^/]+")


def main():
    by = {"spring_x": set(), "spring": set(), "spring_w": set()}   # spring_x 를 먼저 둔다 (map 은 먼저 맞는 줄을 쓴다)
    x = fallback_501()
    rts = set(routes())
    on, off = post_for_spoofed_patch(rts)
    rts = {r for r in rts if not (r[0] == "POST" and r[1] in off)}
    rts |= {("POST", p) for p in on}
    for meth, path in sorted(rts):
        if meth == "POST" and path in on and (("PATCH", path) in x):
            x.add(("POST", path))
        by["spring_x" if (meth, path) in x else "spring" if meth == "GET" else "spring_w"].add((meth, path))
    print("# 자동 생성 (deploy/nginx/gen.py). 직접 고치지 않는다.")
    print("# 되돌리기: prot-switch.conf (바로) 또는 php-only.txt 후 gen.py 다시 (영구).")
    print("# spring = GET/HEAD (Spring 이 죽으면 PHP 로 되돌림), spring_w = 쓰기 (되돌리지 않음, 이중 실행 방지), spring_x = 특정 경우에만 501 을 내는 라우트 (501 이면 PHP 로 되돌림, fallback-501.txt)")
    print('map "$request_method:$uri" $prot_backend_auto {')
    print("    default php;")
    # nginx 는 설정 값 하나가 4096 자를 넘으면 읽지 못한다. 줄을 나눈다 (map 은 먼저 맞는 줄을 쓴다)
    for tag, items in by.items():
        if tag == "spring":
            groups = {"GET|HEAD": sorted({p for _, p in items})}
        elif tag == "spring_x":
            groups = {}
            for meth, p in sorted(items):
                groups.setdefault("GET|HEAD" if meth == "GET" else meth, []).append(p)
        else:
            groups = {}
            for meth, p in sorted(items):
                groups.setdefault(meth, []).append(p)
        for meths, paths in groups.items():
            chunks, cur = [], []
            for p in paths:
                if sum(len(x) + 1 for x in cur) + len(regex(p)) > 2500:
                    chunks.append(cur)
                    cur = []
                cur.append(regex(p))
            if cur:
                chunks.append(cur)
            for c in chunks:
                print(f'    "~^({meths}):({"|".join(c)})/?$" {tag};')
    print("}")


if __name__ == "__main__":
    main()
