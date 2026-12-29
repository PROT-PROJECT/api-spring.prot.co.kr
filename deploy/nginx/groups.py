#!/usr/bin/env python3
"""전환용 스위치(prot-switch-cutover.conf)의 그룹 줄(R1~R4, W1~W5)이 PHP 라우트와 Spring 핸들러를 어떻게 나누는지 센다.
 - 모든 라우트(PHP 라우트 + Spring 핸들러)는 정확히 한 줄에 걸려야 한다. 끝에 /를 붙인 요청과, PATCH 를 POST + _method=patch 로 보낸 요청도 같은 줄에 걸려야 한다(prot-routes.conf 는 `/?$` 로 받는다). 두 줄에 걸리면 한쪽만 지워도 PHP 로 가 그룹이 안 열리고,
   한 줄에도 안 걸리면 전환 첫날부터 Spring 으로 간다.
 - prot-switch.conf 와 prot-switch-cutover.conf 의 끝 map($prot_backend)은 같아야 한다 (전환 때 파일을 통째로 바꾸므로).
 - 표는 그룹마다 PHP 라우트 수, 그중 Spring 이 처리하는 수, PHP 에 없는 Spring 전용 경로 수를 보여 준다. 라우트 수는 (메서드, 경로) 쌍이고 HEAD 는 세지 않는다.
   Spring 전용 경로는 PHP 에 없어서 그 그룹의 줄이 있는 동안(PHP 로 감) 404 가 난다. 그 그룹을 켜야 열린다.
사용: python3 deploy/nginx/groups.py        (표 + 문제, 문제가 있으면 종료 코드 1)
CI: fresh.py 가 problems() 를 부른다."""
import pathlib, re, sys

sys.path.insert(0, str(pathlib.Path(__file__).parent))
import gen

NGINX = gen.ROOT / "deploy/nginx"


def lines():
    """[(라벨, 설명, 정규식)] — 전환 스위치의 그룹 줄 (키가 "~" 로 시작하고 값이 1 이며 끝에 '# 라벨 설명' 이 붙은 줄)"""
    out = []
    for raw in (NGINX / "prot-switch-cutover.conf").read_text().splitlines():
        m = re.match(r'\s*"~(.*)" 1;\s*# (\S+) (.*)$', raw)
        if m:
            out.append((m.group(2), m.group(3), re.compile(m.group(1))))
    return out


def auto_rules():
    conf = (NGINX / "prot-routes.conf").read_text()
    return [(re.compile(f"({m.group(1)}):({m.group(2)})/?"), m.group(3))
            for m in re.finditer(r'"~\^\(([^)]*)\):\((.*)\)/\?\$" (spring_w|spring_x|spring);', conf)]


def to_spring(m, p, rules=None):
    """prot-routes.conf 가 이 요청(메서드, 경로 견본)을 Spring 으로 보내는가"""
    return any(rx.fullmatch(f"{m}:{p}") for rx, _ in (rules if rules is not None else auto_rules()))


def routes():
    """{(메서드, 경로 견본): 'php' | 'spring' | 'spring-only'}. 경로 견본은 {} 를 1 로 바꾼 것"""
    php, spring = gen.php_routes(), gen.handlers()
    rules = auto_rules()
    out = {}
    for m, p in php | spring:
        if m == "HEAD":
            continue
        sample = p.replace("{}", "1")
        out[(m, sample)] = ("spring-only" if (m, p) not in php else "spring" if to_spring(m, sample, rules) else "php")
    return out


def groups_of(method, path, ls):
    keys = [f"{method}:{path}"] + ([f"HEAD:{path}"] if method == "GET" else [])
    return sorted({l[0] for l in ls for k in keys if l[2].search(k)})


def switch_tail(name):
    """파일 끝의 prot_backend map 블록 (전환 때 서로 바뀌므로 같아야 한다)"""
    text = (NGINX / name).read_text()
    i = text.find('map "$prot_disabled:$prot_backend_auto" $prot_backend')
    return text[i:].strip() if i >= 0 else None


def problems(rows=None):
    ls = lines()
    out = []
    if len({l[0] for l in ls}) != len(ls):
        out.append("그룹 줄의 라벨이 겹칩니다")
    for (m, p), kind in sorted((rows or routes()).items()):
        g = groups_of(m, p, ls)
        if len(g) != 1:
            out.append(f"{m} {p} ({kind}): " + (f"{'+'.join(g)} 줄에 모두 걸립니다 (한 줄에만 걸려야 합니다)" if g else "어느 그룹 줄에도 걸리지 않습니다 (첫날부터 Spring 으로 갑니다)"))
        elif (g2 := groups_of(m, p + "/", ls)) != g:   # prot-routes.conf 는 끝 슬래시도 Spring 으로 보낸다 (`/?$`). 같은 그룹이어야 한다
            out.append(f"{m} {p} ({kind}): 끝에 / 를 붙이면 {'+'.join(g2) or '어느 줄에도 안 걸림'} 으로 갑니다 ({g[0]} 과 같아야 합니다)")
    # 웹은 PATCH 를 POST + _method=patch 로 보낸다 (gen.py post_for_spoofed_patch). 그 POST 도 PATCH 와 같은 그룹 줄에 걸려야 한다
    for (m, p), kind in sorted((rows or routes()).items()):
        if m == "PATCH" and kind == "spring-only" and not to_spring("POST", p):
            out.append(f"PATCH {p} (spring-only): 웹이 POST + _method=patch 로 보내는데 지도에서 그 POST 는 PHP 로 갑니다 (PHP 에 그 경로가 없어 404)")
        if m == "PATCH" and groups_of("POST", p, ls) != groups_of("PATCH", p, ls):
            out.append(f"PATCH {p} ({kind}): POST + _method=patch 로 보내면 {'+'.join(groups_of('POST', p, ls)) or '어느 줄에도 안 걸림'} 으로 갑니다 (PATCH 는 {'+'.join(groups_of('PATCH', p, ls))})")
    a, b = switch_tail("prot-switch.conf"), switch_tail("prot-switch-cutover.conf")
    if a is None or a != b:
        out.append("prot-switch.conf 와 prot-switch-cutover.conf 의 끝 map($prot_backend)이 다릅니다")
    return out


def main():
    ls, rows = lines(), routes()
    print(f"{'그룹':4} {'PHP 라우트':>9} {'Spring 처리':>11} {'Spring 전용':>11}  줄")
    total = [0, 0, 0]
    for label, text, _ in ls:
        mine = [(k, v) for k, v in rows.items() if groups_of(*k, ls) == [label]]
        n = [sum(1 for _, v in mine if v != "spring-only"), sum(1 for _, v in mine if v == "spring"), sum(1 for _, v in mine if v == "spring-only")]
        total = [a + b for a, b in zip(total, n)]
        print(f"{label:4} {n[0]:>9} {n[1]:>11} {n[2]:>11}  {text}")
    print(f"{'합계':4} {total[0]:>9} {total[1]:>11} {total[2]:>11}")
    only = sorted((k, groups_of(*k, ls)) for k, v in rows.items() if v == "spring-only")
    if only:
        print("\nPHP 에 없는 Spring 전용 경로 (이 그룹이 켜져야 열린다):")
        for (m, p), g in only:
            print(f"  {'+'.join(g) or '-':5} {m} {p}")
    bad = problems(rows)
    for line in bad:
        print("문제:", line)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
