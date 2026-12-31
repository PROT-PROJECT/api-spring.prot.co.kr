#!/usr/bin/env python3
"""정기 명령 비교: 같은 시작 DB 에서 PHP artisan 명령을 한 번, Spring 메서드를 한 번 돌려 DB 변화를 비교한다.
Spring 은 PROT_SCHEDULER_TRIGGER=true 로 띄워야 한다 (spring-env.sh 앞에 붙인다). 케이스: contract/scheduler-cases-b.json  {name, php(artisan 명령), spring(트리거 이름), before(SQL, 선택)}
사용: python3 contract/scheduler_compare.py [케이스 이름 일부]  (PHP_DIR, DB_PORT, SPRING_URL, DB_CONTAINER 환경 변수)"""
import json, os, subprocess, sys, time, urllib.request, datetime, pathlib

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import write_compare as w

PHP_DIR = os.environ["PHP_API_DIR"]
DB_PORT = os.environ["DB_PORT"]
PHP_BIN = "/opt/homebrew/opt/php@8.5/bin/php"
ENV = {**os.environ, "DB_CONNECTION": "mysql", "DB_HOST": "127.0.0.1", "DB_PORT": DB_PORT, "DB_DATABASE": "prot", "DB_USERNAME": "root", "DB_PASSWORD": "root", "QUEUE_CONNECTION": "sync"}


# 정기 명령이 읽거나 바꾸는 작은 표만 되돌리고 비교한다 (전체 복원은 30초가 걸린다)
TABLES = ["lessons", "lesson_journals", "notifications", "notification_settings", "routines", "point_histories", "user_coupons", "coupons", "pt_bookings", "hq_notices",
          "location_usages", "contact_verifications", "client_errors", "center_app_usages", "app_install_clicks", "app_installs", "jwt_blacklists", "failed_jobs",
          "users", "center_users", "trainers", "trainer_users", "center_trainers", "center_subscriptions", "centers", "owners", "payments", "push_tokens", "check_ins", "notices", "pt_tickets", "memberships", "membership_pauses", "consent_records", "pt_health_records", "pt_health_access_logs"]
TABLES.append("holidays")  # 공휴일 정기 작업
PREFIX = "set autocommit=0; set unique_checks=0; set foreign_key_checks=0; "
# 탈퇴 계정 개인정보 삭제(accounts:erase-withdrawn)가 읽거나 바꾸는 표
TABLES += ["media", "user_social_accounts", "trainer_social_accounts", "inquiries", "reviews", "workouts", "workout_sets", "pt_booking_orders", "consultations", "blocks", "trainer_blocks", "trainer_profiles", "trainer_certificates",
           "messages", "conversations", "conversation_reports", "withdraw_stats"]
TABLES += ["check_in_retentions", "xp_histories"]  # 출석 분리 보관과 보관 기간 삭제
TABLES += ["lesson_requests"]  # 탈퇴 때 지우는 예약 변경·취소·회차 복구 사유


def baseline():
    path = HERE / ".baseline-scheduler2.sql"
    if not path.exists():
        w.restore(w.baseline())
        path.write_text(w.sh(w.DUMP + TABLES))
    return PREFIX + path.read_text() + "\ncommit;"


def snapshot(now):
    out = w.sh(w.DUMP + ["--skip-extended-insert", "--compact", "--no-create-info"] + TABLES)
    return sorted(w.re.sub(r"'\$2[aby]\$\d\d\$[./A-Za-z0-9]{53}'", "'<HASH>'", w.normalize_times(l, now)) for l in map(w.mask_encrypted, out.splitlines()) if l.startswith("INSERT INTO"))


def pinned(sql, t0):
    """before 의 now() 와 curdate() 를 케이스 시작 시각 하나로 고정한다 (PHP 쪽과 Spring 쪽이 같은 DB 값으로 시작하게)"""
    return sql.replace("now()", f"'{t0:%Y-%m-%d %H:%M:%S}'").replace("curdate()", f"date('{t0:%Y-%m-%d %H:%M:%S}')")


def run_php(command, may_fail=False):
    """명령이 실패했으면 True. 실패해도 되는 케이스(fails)가 아니면 비교를 멈춘다"""
    if command.startswith("tinker:"):   # artisan 명령이 아닌 PHP 코드 한 줄 (예: JwtBlacklistStorage::prune)
        r = subprocess.run([PHP_BIN, "artisan", "tinker", "--execute", command[7:]], cwd=PHP_DIR, env=ENV, capture_output=True, text=True)
        if r.returncode != 0:
            sys.exit(f"tinker 실패: {command[:60]}\n{r.stdout[-300:]}{r.stderr[-300:]}")
        return False
    r = subprocess.run([PHP_BIN, "artisan", *command.split()], cwd=PHP_DIR, env=ENV, capture_output=True, text=True)
    if r.returncode != 0 and not may_fail:
        sys.exit(f"artisan 실패: {command}\n{r.stdout[-300:]}{r.stderr[-300:]}")
    return r.returncode != 0


def run_spring(name, may_fail=False):
    """명령이 실패했으면 True (트리거가 500 을 돌려준다)"""
    req = urllib.request.Request(w.SPRING + "/internal/scheduler/" + name, method="POST")
    try:
        with urllib.request.urlopen(req) as r:
            r.read()
    except urllib.error.HTTPError:
        if not may_fail:
            raise
        return True
    return False


def run(case, base_sql):
    results = []
    fails = []
    t0 = datetime.datetime.now().replace(microsecond=0)
    for who in ("php", "spring"):
        w.restore(base_sql)
        w.media_restore()
        for rel in case.get("files", []) if w.MEDIA_ROOT else []:  # 사진 폴더에 놓을 파일 (media 행과 같은 {id}/{이름} 경로)
            (w.MEDIA_ROOT / rel).parent.mkdir(parents=True, exist_ok=True)
            (w.MEDIA_ROOT / rel).write_bytes(b"x")
        for rel in case.get("readonly", []) if w.MEDIA_ROOT else []:  # 이 폴더는 읽기 전용으로 둔다 (파일을 지우지 못하는 경우)
            os.chmod(w.MEDIA_ROOT / rel, 0o555)
        if case.get("before"):
            w.sh(w.MYSQL, w.dated(pinned(case["before"], t0)))
        if case.get("setup_url"):  # 외부 API 가짜 서버의 장면을 고른다 (실행마다 맞닿은 횟수를 0 으로)
            urllib.request.urlopen(urllib.request.Request(case["setup_url"], method="POST")).read()
        now = datetime.datetime.now()
        fails.append(run_php(case["php"], case.get("fails", False)) if who == "php" else run_spring(case["spring"], case.get("fails", False)))
        time.sleep(0.5)
        results.append(snapshot(now) + sorted("FILE " + f for f in w.media_all()))
        for rel in case.get("readonly", []) if w.MEDIA_ROOT else []:
            os.chmod(w.MEDIA_ROOT / rel, 0o755)
    da, db = results
    problems = ["DB PHP 에만: " + l[:230] for l in sorted(set(da) - set(db))] + ["DB Spring 에만: " + l[:230] for l in sorted(set(db) - set(da))]
    problems += [f"{who} 실패 여부 {failed} (기대 {bool(case.get('fails'))})" for who, failed in zip(("PHP", "Spring"), fails) if failed != bool(case.get("fails"))]
    return problems, len(da)


if __name__ == "__main__":
    cases = [c for f in sorted(HERE.glob("scheduler-cases-*.json")) for c in json.loads(f.read_text())]
    only = sys.argv[1] if len(sys.argv) > 1 else ""
    base_sql = baseline()
    bad = ran = 0
    for case in cases:
        if only not in case["name"]:
            continue
        ran += 1
        problems, _ = run(case, base_sql)
        print(("OK   " if not problems else "FAIL ") + case["name"])
        for p in problems[:8]:
            print("      " + p)
        bad += bool(problems)
    w.restore(base_sql)
    print(f"{ran - bad}/{ran} 같음")
    sys.exit(1 if bad else 0)
