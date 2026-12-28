#!/usr/bin/env python3
"""Spring 소스의 SQL 문자열에 나오는 테이블, 열이 DB 스키마에 모두 있는지 정적으로 확인한다.
PHP 저장소에 새 마이그레이션(열 이름 변경, 삭제)이 들어오면 Spring 이 운영에서 깨지기 전에 여기서 알린다.

사용 (DB 접속은 mysql 명령으로. 환경 변수):
  DB_CONTAINER=prot-c-mysql python3 contract/schema_check.py          # docker 컨테이너 안의 mysql
  DB_HOST=127.0.0.1 DB_PORT=3306 DB_USER=root DB_PASS=root DB_NAME=prot python3 contract/schema_check.py   # CI
없는 열이 있으면 파일:줄과 함께 출력하고 종료 코드 1. 오탐은 contract/schema_check_allow.txt 에 "테이블.열" 또는 "파일:줄" 한 줄씩 적는다.

확인하는 것: 문자열(+ 로 이은 것까지)에서 select, insert, update, delete 로 시작하는 SQL 의
 - from, join, insert into, update, delete from 의 테이블 이름
 - 별칭.열 (별칭이 이 문장 안의 테이블이면), insert 의 열 목록, update 의 set 열, 테이블이 하나뿐인 문장의 select 목록과 비교식 열
못 보는 것: 조각으로 나뉘어 이어 붙이는 동적 SQL(테이블 이름이 변수인 곳), 문자열 밖에서 만든 열 이름"""
import os, pathlib, re, subprocess, sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
ALLOW = pathlib.Path(__file__).with_name("schema_check_allow.txt")


def load_schema():
    sql = ("select table_name, column_name from information_schema.columns where table_schema = database()")
    if os.environ.get("DB_CONTAINER"):
        cmd = ["docker", "exec", os.environ["DB_CONTAINER"], "mysql", "-uroot", "-proot", os.environ.get("DB_NAME", "prot"), "-N", "-B", "-e", sql]
    else:
        cmd = ["mysql", f"-h{os.environ.get('DB_HOST', '127.0.0.1')}", f"-P{os.environ.get('DB_PORT', '3306')}", f"-u{os.environ.get('DB_USER', 'root')}",
               f"-p{os.environ.get('DB_PASS', 'root')}", os.environ.get("DB_NAME", "prot"), "-N", "-B", "-e", sql]
    r = subprocess.run(cmd, capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit("스키마를 읽지 못했습니다: " + r.stderr.strip().splitlines()[-1][:200])
    cols = {}
    for line in r.stdout.splitlines():
        t, c = line.split("\t")
        cols.setdefault(t.lower(), set()).add(c.lower())
    return cols


STR = re.compile(r'"""(.*?)"""|"((?:[^"\\\n]|\\.)*)"', re.S)


def literals(text):
    """(줄, 문자열) 목록. 문자열 사이가 + 와 공백뿐이면 한 문장으로 잇는다. 이은 곳은 ?? 로 표시해 동적 부분을 안다"""
    out, last_end, cur = [], -1, None
    for m in STR.finditer(text):
        body = m.group(1) if m.group(1) is not None else m.group(2)
        line = text.count("\n", 0, m.start()) + 1
        gap = text[last_end:m.start()] if last_end >= 0 else None
        if cur is not None and gap is not None and re.fullmatch(r"\s*\+\s*", gap):
            cur[1] += body
        else:
            if cur is not None:
                out.append(tuple(cur))
            cur = [line, body]
        last_end = m.end()
    if cur is not None:
        out.append(tuple(cur))
    return out


SQL_START = re.compile(r"^\s*(select|insert|update|delete|with)\b", re.I)
IDENT = r"`?([A-Za-z_][A-Za-z0-9_]*)`?"
KEYWORDS = set("""select from where and or not null is in like between exists case when then else end as on join left right inner outer cross
order by group having limit offset union all distinct set values into update insert delete duplicate key using asc desc true false interval
now count sum max min coalesce ifnull if concat date year month day hour minute second timestampdiff datediff date_add date_sub date_format
cast signed unsigned char decimal json for with recursive over partition row_number exists any some regexp rlike div mod abs round floor ceil
current_timestamp lock share mode ignore natural straight_join lateral substring_index replace trim lower upper length greatest least""".split())


def statement_refs(sql):
    """한 SQL 문장에서 (테이블 목록, 별칭->테이블, 열 참조 (테이블 또는 None, 열) 목록)"""
    s = re.sub(r"'(?:[^'\\]|\\.)*'", "''", sql)           # 문자열 값은 지운다
    s = re.sub(r"(?<![A-Za-z0-9_])(:\w+|\?)", " ? ", s)      # 이름 붙은 매개변수
    s = re.sub(r"%[sdf]|\{\{?\w*\}?\}", " ? ", s)             # 자리표시
    dm = re.search(r"on\s+duplicate\s+key\s+update(.*)$", s, re.I | re.S)
    s = re.sub(r"on\s+duplicate\s+key\s+update", " on_dup_set ", s, flags=re.I)   # 테이블 뒤의 update 로 오해하지 않게
    tables, alias = [], {}
    for m in re.finditer(r"\b(?:from|join|update|into)\s+" + IDENT + r"(?:\s+(?:as\s+)?" + IDENT + r")?", s, re.I):
        t = m.group(1)
        if t.lower() in KEYWORDS or t == "?":
            continue
        tables.append(t.lower())
        alias[t.lower()] = t.lower()
        a = m.group(2)
        if a and a.lower() not in KEYWORDS:
            alias[a.lower()] = t.lower()
    for m in re.finditer(r",\s*" + IDENT + r"(?:\s+(?:as\s+)?" + IDENT + r")?\s*(?=,|\bwhere\b|\bjoin\b|\bleft\b|\bon\b|$)", s, re.I):
        pass  # 쉼표로 잇는 from 목록은 쓰지 않는다
    refs = []
    for m in re.finditer(r"\b" + IDENT + r"\.`?([A-Za-z_][A-Za-z0-9_]*)`?", s):
        a, c = m.group(1).lower(), m.group(2).lower()
        if a in alias:
            refs.append((alias[a], c))
    im = re.search(r"insert\s+(?:ignore\s+)?into\s+" + IDENT + r"\s*\(([^)]*)\)", s, re.I)
    if im:
        for c in im.group(2).split(","):
            c = c.strip().strip("`")
            if re.fullmatch(r"[A-Za-z_]\w*", c):
                refs.append((im.group(1).lower(), c.lower()))
    um = re.search(r"\bupdate\s+" + IDENT + r"(?:\s+(?:as\s+)?" + IDENT + r")?\s+set\b(.*?)(?:\bwhere\b|$)", s, re.I | re.S)
    if um:
        t = um.group(1).lower()
        for c in re.finditer(r"(?:^|,)\s*(?:\w+\.)?`?([A-Za-z_]\w*)`?\s*=", um.group(3)):
            refs.append((t, c.group(1).lower()))
    if dm and im:
        for c in re.finditer(r"(?:^|,)\s*`?([A-Za-z_]\w*)`?\s*=", dm.group(1)):
            refs.append((im.group(1).lower(), c.group(1).lower()))
    uniq = sorted(set(tables))
    if len(uniq) == 1 and not re.search(r"\(\s*select\b", s, re.I):
        t = uniq[0]
        sm = re.match(r"\s*select\s+(?:distinct\s+)?(.*?)\s+from\b", s, re.I | re.S)
        if sm:
            for part in re.split(r",(?![^(]*\))", sm.group(1)):
                pm = re.fullmatch(r"\s*`?([A-Za-z_]\w*)`?(?:\s+as\s+\w+)?\s*", part, re.I)
                if pm and pm.group(1).lower() not in KEYWORDS:
                    refs.append((t, pm.group(1).lower()))
        for c in re.finditer(r"(?<![\w.])`?([A-Za-z_]\w*)`?\s*(?:=|<>|!=|<=|>=|<|>|\bis\b|\blike\b|\bin\b|\bbetween\b)", s, re.I):
            name = c.group(1).lower()
            if name not in KEYWORDS and not re.match(r"\s*\(", s[c.end() - 1:c.end() + 1]):
                refs.append((t, name))
    return uniq, refs


def main():
    cols = load_schema()
    allow = set()
    if ALLOW.exists():
        allow = {l.split("#")[0].strip() for l in ALLOW.read_text().splitlines() if l.split("#")[0].strip()}
    bad, checked = {}, 0
    for f in sorted((ROOT / "src/main/java").rglob("*.java")):
        rel = f.relative_to(ROOT).as_posix()
        for line, body in literals(f.read_text()):
            if not SQL_START.match(body):
                continue
            tables, refs = statement_refs(body)
            checked += 1
            for t in tables:
                if t not in cols and f"{t}" not in allow and f"{rel}:{line}" not in allow:
                    bad.setdefault((rel, line, f"{t} (테이블)"), 1)
            for t, c in refs:
                if t in cols and c not in cols[t] and f"{t}.{c}" not in allow and f"{rel}:{line}" not in allow:
                    bad.setdefault((rel, line, f"{t}.{c}"), 1)
    for (rel, line, what) in sorted(bad):
        print(f"{rel}:{line}: 스키마에 없음 {what}")
    print(f"SQL {checked}개 확인, 스키마에 없는 곳 {len(bad)}개 (테이블 {len(cols)}개)")
    sys.exit(1 if bad else 0)


if __name__ == "__main__":
    main()
