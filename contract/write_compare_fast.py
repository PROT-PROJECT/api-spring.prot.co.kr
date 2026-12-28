#!/usr/bin/env python3
"""write_compare.py 와 같은 비교인데, 기준 DB 되돌리기를 표 비우기(truncate) + 데이터만 다시 넣기로 해 케이스당 3초로 줄인다 (전체 복원은 30초).
사용: python3 contract/write_compare_fast.py [케이스 이름 일부]   환경 변수는 write_compare.py 와 같다 (PHP_URL, SPRING_URL, DB_CONTAINER)"""
import sys, pathlib
HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import write_compare as w

SKIP = ("migrations",)


def baseline():
    path = HERE / ".baseline-fast.sql"
    if not path.exists():
        w.restore(w.baseline())
        tables = w.sh(["docker", "exec", w.DB_CONTAINER, "mysql", "-uroot", "-proot", "-N", "-e", "select table_name from information_schema.tables where table_schema='prot' and table_type='BASE TABLE'", "prot"]).split()
        data = w.sh(w.DUMP + ["--no-create-info", "--skip-triggers"] + [f"--ignore-table=prot.{t}" for t in SKIP])
        path.write_text("set foreign_key_checks=0; set unique_checks=0; set autocommit=0;\n" + "".join(f"truncate table `{t}`;\n" for t in tables if t not in SKIP) + data + "\ncommit;\n")
    return path.read_text()


if __name__ == "__main__":
    import json
    files = [HERE / "write-cases.json", *sorted(HERE.glob("write-cases-*.json"))]
    import os
    if os.environ.get("CASE_FILES"):  # 예: CASE_FILES="write-cases-b" 이면 그 이름으로 시작하는 파일만 (B 영역만 돌릴 때)
        files = [f for f in files if f.name.startswith(os.environ["CASE_FILES"])]
    cases = [c for f in files for c in json.loads(f.read_text())]
    only = sys.argv[1] if len(sys.argv) > 1 else ""
    base_sql = baseline()
    bad = ran = 0
    import os
    start = int(os.environ.get("START", 0))   # 앞의 몇 건을 건너뛴다 (중간에 멈춘 전체 실행을 이어서 돌릴 때)
    for i, case in enumerate(cases):
        if i < start or only not in case["name"]:
            continue
        if w.needs_env(case):
            print("SKIP " + case["name"] + " (FAKE_SMTP_OUT, PHP_CACHE_DIR 필요)")
            continue
        ran += 1
        try:
            problems = w.run(case, base_sql)
        except SystemExit as e:   # 준비 SQL 이 지금 데이터와 안 맞는 경우(날짜를 박아 둔 케이스 등)는 멈추지 않고 표시만 한다
            problems = ["준비 SQL 오류: " + str(e)[:150].replace("\n", " ")]
        print(("OK   " if not problems else "FAIL ") + case["name"], flush=True)
        for p in problems[:8]:
            print("      " + p[:300])
        bad += bool(problems)
    w.restore(base_sql)
    print(f"{ran - bad}/{ran} 같음")
    sys.exit(1 if bad else 0)
