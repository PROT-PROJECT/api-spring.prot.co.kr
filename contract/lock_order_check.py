#!/usr/bin/env python3
"""트랜잭션 안에서 잠금 읽기(for update, lock in share mode, for share) 보다 먼저 일반 SELECT 가 있는 곳을 찾는다.
REPEATABLE READ 에서는 트랜잭션의 첫 일반 SELECT 가 스냅샷을 잡으므로, 그 뒤 일반 SELECT 는 잠금을 얻은 뒤에도 오래된 값을 준다.
확인해서 괜찮은 곳은 트랜잭션 시작 줄 바로 위 주석에 `lock-order-ok: 이유` 를 적는다 (이 도구가 건너뛴다).
같은 파일 안의 메서드 호출은 그 자리에 펼쳐서 본다. 사용: python3 contract/lock_order_check.py [--all]  (종료 코드: 의심 1건 이상이면 1)"""
import re, sys, pathlib

SRC = pathlib.Path(__file__).resolve().parent.parent / "src/main/java"
LOCK = re.compile(r"\bfor\s+update\b|\block\s+in\s+share\s+mode\b|\bfor\s+share\b", re.I)
SELECT = re.compile(r"^\s*(\(\s*)?(select|with)\b", re.I)


def strip_comments(s):
    out, i, n = [], 0, len(s)
    while i < n:
        if s.startswith("//", i):
            while i < n and s[i] != "\n": i += 1
        elif s.startswith("/*", i):
            j = s.find("*/", i + 2); j = n if j < 0 else j + 2
            out.append("\n" * s.count("\n", i, j)); i = j
        elif s[i] == "'" and i + 2 < n and (s[i + 2] == "'" or (s[i + 1] == "\\" and s.find("'", i + 2) in (i + 3, i + 4))):
            j = s.find("'", i + 2) + 1   # 글자 리터럴 ('"' 같은 것)은 통째로 넘긴다
            out.append(s[i:j]); i = j
        elif s[i] == '"':
            j = i + 1
            while j < n and s[j] != '"':
                j += 2 if s[j] == "\\" else 1
            out.append(s[i:j + 1]); i = j + 1
        else:
            out.append(s[i]); i += 1
    return "".join(out)


def match(s, i, o, c):
    d = 0
    while i < len(s):
        ch = s[i]
        if ch == "'" and i + 2 < len(s) and (s[i + 2] == "'" or (s[i + 1] == "\\" and s.find("'", i + 2) in (i + 3, i + 4))):
            i = s.find("'", i + 2)
        elif ch == '"':
            i += 1
            while s[i] != '"': i += 2 if s[i] == "\\" else 1
        elif ch == o: d += 1
        elif ch == c:
            d -= 1
            if d == 0: return i
        i += 1
    return len(s) - 1


def events(body, base, methods, seen, text, depth=0):
    """본문에서 (위치, 종류, 내용) 순서 목록. 종류: sql / lock / call"""
    ev = []
    for m in re.finditer(r'\.sql\(|\b([a-z]\w*)\(', body):
        if m.group(0) == ".sql(":
            end = match(body, m.end() - 1, "(", ")")
            lits = "".join(re.findall(r'"((?:[^"\\]|\\.)*)"', body[m.end():end]))
            ev.append((base + m.start(), "sql", lits))
        elif m.group(1) in methods and depth < 3 and (m.group(1), base + m.start()) not in seen and body[max(0, m.start() - 1):m.start()] != ".":
            ev.append((base + m.start(), "call", m.group(1)))
    out = []
    for pos, k, v in sorted(ev, key=lambda e: e[0]):
        if k == "call":
            mb = methods[v]
            if len(mb[1]) < 6000:
                out += [(pos, kk, vv, v) for _, kk, vv, *_ in events(mb[1], mb[0], methods, seen | {(v, pos)}, text, depth + 1)]
        else:
            out.append((pos, k, v, None))
    return out


def line(text, pos): return text.count("\n", 0, pos) + 1


def main():
    show_all = "--all" in sys.argv
    bad = 0
    for f in sorted(SRC.rglob("*.java")):
        raw = f.read_text()
        text = strip_comments(raw)
        if "for update" not in text.lower() and "share" not in text.lower(): continue
        methods = {}
        for m in re.finditer(r'\n    (?:@\w+[^\n]*\n    )*(?:public |private |protected |static |final )*[\w<>\[\], ?.]+ (\w+)\([^;{]*\)\s*(?:throws [\w, ]+)?\{', text):
            end = match(text, m.end() - 1, "{", "}")
            methods[m.group(1)] = (m.end(), text[m.end():end])
        regions = []
        for m in re.finditer(r'\b\w*[tT]x\.execute(?:WithoutResult)?\(', text):
            end = match(text, m.end() - 1, "(", ")")
            regions.append((m.start(), text[m.end():end], m.end()))
        for m in re.finditer(r'@Transactional[^\n]*\n(?:[^\n{]*\n)*?[^\n{]*\{', text):
            end = match(text, m.end() - 1, "{", "}")
            regions.append((m.start(), text[m.end():end], m.end()))
        for start, body, base in regions:
            ln = line(text, start)
            if any("lock-order-ok" in x for x in raw.split("\n")[max(0, ln - 4):ln]):
                continue  # 사람이 확인해 표시한 곳 (트랜잭션 시작 줄 바로 위 주석)
            ev = events(body, base, methods, frozenset(), text)
            sqls = [(p, v, via) for p, k, v, via in ev if k == "sql"]
            first_lock = next((i for i, (p, v, via) in enumerate(sqls) if LOCK.search(v)), None)
            if first_lock is None: continue
            last_lock = max(i for i, (p, v, via) in enumerate(sqls) if LOCK.search(v))
            # 마지막 잠금 읽기보다 앞에 있는 일반 SELECT (스냅샷이 그 잠금을 기다리기 전에 잡힌다)
            before = [(p, v, via) for p, v, via in sqls[:last_lock] if SELECT.match(v) and not LOCK.search(v)]
            if before or show_all:
                tag = "의심" if before else "정상"
                if before: bad += 1
                print(f"{tag} {f.relative_to(SRC.parent.parent.parent)}:{line(text, start)}")
                for p, v, via in before[:6]:
                    print(f"     잠금 전 일반 SELECT {line(text, p)}{' (' + via + ' 안)' if via else ''}: {v[:90]}")
    print(f"의심 {bad}건")
    return 1 if bad else 0


sys.exit(main())
