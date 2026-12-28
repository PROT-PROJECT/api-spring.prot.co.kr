#!/usr/bin/env python3
"""목록·대시보드·통계 읽기 경로의 응답 시간을 PHP 와 Spring 에서 각각 재서 비교한다 (중앙값, p95).

사용: DB_PORT=3309 DB_NAME=prot python3 contract/latency.py [PHP 주소] [Spring 주소] [횟수=20]
느림 표시: Spring 중앙값이 PHP 의 2배 이상이거나 PHP 보다 200ms 이상 큰 것.
토큰은 compare.py 와 같이 PHP artisan 으로 발급한다 (DB_NAME 으로 큰 데이터 스키마도 가리킬 수 있다).
"""
import json
import os
import statistics
import subprocess
import sys
import time
import urllib.error
import urllib.request

PHP = (sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8196").rstrip("/")
SPRING = (sys.argv[2] if len(sys.argv) > 2 else "http://127.0.0.1:8082").rstrip("/")
N = int(sys.argv[3]) if len(sys.argv) > 3 else 20
HERE = os.path.dirname(os.path.abspath(__file__))
PHP_DIR = os.environ.get("PHP_API_DIR", "/private/tmp/claude-501/s/394679481305/scratchpad/php-new")

ROUTES = {
    "user": """/api/users/me /api/growth /api/mypage /api/lessons /api/workouts/today /api/centers /api/trainers
        /api/pt-bookings /api/notifications /api/notifications/summary /api/check-ins /api/points/histories
        /api/conversations /api/notices /api/memberships/current /api/routines""",
    "trainer": """/api/trainer/home /api/trainer/users /api/trainer/lessons /api/trainer/lesson-records
        /api/trainer/settlement /api/trainer/reviews /api/trainer/satisfaction /api/trainer/pt-bookings?is_responded=0
        /api/trainer/payments /api/trainer/conversations""",
    "owner": """/api/owner/dashboard /api/owner/dashboard/trainer-timetable /api/owner/dashboard/lesson-journals
        /api/owner/center-users /api/owner/center-users/summary /api/owner/center-trainers
        /api/owner/center-trainers/summary /api/owner/center-trainers/satisfaction /api/owner/center/app-stats
        /api/owner/consultations /api/owner/payments /api/owner/payments/summary /api/owner/points
        /api/owner/points/summary /api/owner/inquiries /api/owner/notices""",
    "admin": """/api/admin/users /api/admin/center-app-stats?period=30 /api/admin/center-app-stats/summary?period=30 /api/admin/lessons
        /api/admin/check-ins /api/admin/payments /api/admin/pt-bookings /api/admin/memberships
        /api/admin/access-logs /api/admin/center-users /api/admin/trainers""",
}

TOKEN_SCRIPT = r"""
$login = fn ($g, $m) => auth($g)->login($m::first());
echo json_encode(["user" => $login("api", App\Models\User::class), "trainer" => $login("trainer", App\Models\Trainer::class),
  "owner" => $login("owner", App\Models\Owner::class), "admin" => $login("admin", App\Models\Admin::class)]);
"""


def tokens():
    env = {**os.environ, "DB_CONNECTION": "mysql", "DB_HOST": "127.0.0.1", "DB_PORT": os.environ.get("DB_PORT", "3309"),
           "DB_DATABASE": os.environ.get("DB_NAME", "prot"), "DB_USERNAME": "root", "DB_PASSWORD": "root"}
    php = os.environ.get("PHP_BIN", "/opt/homebrew/opt/php@8.5/bin/php")
    raw = subprocess.run([php, "artisan", "tinker", "--execute", TOKEN_SCRIPT], cwd=PHP_DIR, env=env, capture_output=True, text=True).stdout
    if "{" not in raw:
        sys.exit("토큰 발급 실패:\n" + raw[:400])
    return json.loads(raw[raw.index("{"):])


def hit(base, path, token):
    req = urllib.request.Request(base + path, headers={"Accept": "application/json", "Authorization": "Bearer " + token})
    t = time.perf_counter()
    try:
        with urllib.request.urlopen(req) as r:
            body = r.read()
            code = r.status
    except urllib.error.HTTPError as e:
        body, code = e.read(), e.code
    return (time.perf_counter() - t) * 1000, code, len(body)


def stats(ms):
    s = sorted(ms)
    return statistics.median(s), s[min(len(s) - 1, int(len(s) * 0.95))]


def main():
    tk = tokens()
    rows = []
    for role, paths in ROUTES.items():
        for path in paths.split():
            if os.environ.get("ONLY") and os.environ["ONLY"] not in path:
                continue
            res = {}
            for name, base in (("php", PHP), ("spring", SPRING)):
                for _ in range(2):  # 데우기
                    hit(base, path, tk[role])
                runs = [hit(base, path, tk[role]) for _ in range(N)]
                res[name] = (*stats([r[0] for r in runs]), runs[-1][1], runs[-1][2])
            rows.append((role, path, res))
    print(f"{'role':8}{'path':46}{'상태':>9}{'PHP med':>9}{'p95':>8}{'Spr med':>9}{'p95':>8}{'비':>6}  느림")
    for role, path, r in rows:
        (pm, pp, pc, pb), (sm, sp, sc, sb) = r["php"], r["spring"]
        slow = sm >= 2 * pm or sm - pm >= 200
        flag = ("느림" if slow else "") + ("" if pc == sc else f" 상태다름{pc}/{sc}")
        print(f"{role:8}{path:46}{pc:>4}/{sc:<4}{pm:9.0f}{pp:8.0f}{sm:9.0f}{sp:8.0f}{sm / max(pm, 1):6.1f}  {flag}")


if __name__ == "__main__":
    main()
