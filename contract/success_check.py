#!/usr/bin/env python3
"""성공 경로 점검: PHP 쓰기 라우트마다, 케이스 중 PHP 가 2xx 로 끝내는 것이 하나라도 있는지 본다 (없으면 그 라우트의 성공 경로는 비교된 적이 없다).
케이스 파일에 역할 토큰이나 본문이 잘못 적혔거나(예: as=trainer 인데 회원 라우트), 케이스가 기대하는 시드(트레이너 코드, 알림 번호)가 이 DB 에 없으면 모든 케이스가 4xx 로 끝나 두 서버가 같게 틀려 비교는 '같음' 으로 통과한다. 그런 곳을 찾는다.
사용: php artisan route:list --json --path=api > routes.json; PHP_URL=.. DB_CONTAINER=.. DB_PORT=.. python3 contract/success_check.py routes.json [경로 조각]
Spring 핸들러가 있는 라우트만 본다. PHP 에만 요청을 보낸다 (케이스마다 기준 DB 되돌리기가 있어 느리다, 라우트당 성공을 찾으면 멈춘다). pre/post 단계가 있는 케이스는 본 요청 앞뒤 요청 없이 본 요청만 보낸다.
출력: 성공 없음(본 케이스가 모두 2xx 가 아님), 케이스 없음, 미확인(케이스가 12건보다 많아 앞 12건만 보고 성공이 없음), 준비 SQL 오류(그 케이스의 before 가 틀림, 건너뜀).
성공이 외부 서비스(토스, 국세청, 문자)에 달린 라우트는 success_check_allow.txt 에 METHOD 경로 # 이유 로 적는다."""
import sys, json, re, glob, pathlib, datetime
HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import write_compare as w
import write_compare_fast as f
sys.path.insert(0, str(HERE.parent / "deploy" / "nginx"))
import gen   # Spring 핸들러 목록 (PHP 가 전부 처리하는 라우트는 비교 대상이 아니라 건너뛴다)

only = sys.argv[2] if len(sys.argv) > 2 else ""
allow = set()
for line in (HERE / "success_check_allow.txt").read_text().splitlines():
    line = line.split("#")[0].strip()
    if line:
        allow.add(line)
routes = [r for r in json.load(open(sys.argv[1])) if set(r["method"].split("|")) & {"POST", "PUT", "PATCH", "DELETE"} and r["uri"].startswith("api/")]
for r in routes:
    r["rx"] = re.compile("^/" + re.sub(r"\{[^}/]+\??\}", "[^/]+", r["uri"]) + "$")
    r["params"] = r["uri"].count("{")
    r["methods"] = set(r["method"].split("|")) - {"HEAD"}
    r["cs"] = []
for fn in [HERE / "write-cases.json", *sorted(HERE.glob("write-cases-*.json"))]:
    for c in json.loads(fn.read_text()):
        cand = [r for r in routes if c["method"] in r["methods"] and r["rx"].match(c["path"].split("?")[0])]
        if cand:
            min(cand, key=lambda r: r["params"])["cs"].append(c)
KEY = re.compile(r"성공|등록|정상|생성|변경|삭제|수정|처리|보내기|저장|읽음|승인|취소|환불|지우기")
BAD = re.compile(r"검증|없는|실패|불일치|거절|권한|남의|다른|이미|중복|잘못|오류|형식|누락|초과|미달|인증 안|토큰")
rank = lambda c: 0 if KEY.search(c["name"]) and not BAD.search(c["name"]) else 1 if not BAD.search(c["name"]) else 2

handlers = gen.handlers()
base_sql = f.baseline()
LIMIT = 12   # 라우트마다 앞에서 이만큼의 케이스만 본다 (케이스마다 DB 되돌리기가 있어 느리다)
none, ok = [], 0
try:
    for r in sorted(routes, key=lambda r: r["uri"]):
        label = r["method"].replace("|HEAD", "") + " /" + r["uri"]
        if only not in label:
            continue
        first = r["method"].replace("|HEAD", "").split("|")[0]
        if not any((m, gen.norm("/" + r["uri"])) in handlers for m in r["methods"]):
            continue
        if any(a in (first + " /" + r["uri"], label) for a in allow):
            continue
        if not r["cs"]:
            none.append((label, "케이스 없음"))
            print("케이스 없음", label, flush=True)
            continue
        sts = []
        for c in sorted(r["cs"], key=rank)[:LIMIT]:
            w.CASE_NOW = datetime.datetime.now().replace(microsecond=0)
            w.restore(base_sql)
            try:
                if c.get("before"):
                    w.sh(w.MYSQL, w.dated(c["before"]))
            except SystemExit as e:   # w.sh 는 실패하면 종료한다. 이 케이스만 건너뛰고 다음 케이스를 본다
                sts.append("준비 SQL 오류: " + c["name"])
                print("준비 SQL 오류", label, "|", c["name"], "|", str(e).splitlines()[-1][:120], flush=True)
                continue
            try:
                st, _ = w.call(w.PHP, c)
            except Exception as e:
                st = type(e).__name__
            sts.append(st)
            if isinstance(st, int) and 200 <= st < 300:
                break
        if any(isinstance(s, int) and 200 <= s < 300 for s in sts):
            ok += 1
        elif len(r["cs"]) > LIMIT:
            none.append((label, "미확인"))
            print(f"미확인 {label} (앞 {LIMIT}건만 봄, 전체 {len(r['cs'])}건) {sts}", flush=True)
        else:
            none.append((label, sts))
            print("성공 없음", label, sts, flush=True)
finally:
    w.restore(base_sql)   # 중간에 멈춰도 DB 를 처음 상태로
print(f"성공 경로 있음 {ok}개, 없음·미확인 {len(none)}개")
sys.exit(1 if none else 0)
