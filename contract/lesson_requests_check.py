#!/usr/bin/env python3
"""트레이너 승인 시간 변경, 바로 취소, 대표 승인 회차 복구, 대체 수업, 같이 바꾼 알림·메모·휴회 동작을 떠 있는 Spring 과 MySQL 에 대고 확인한다.
시드한 DB 의 수업·예약을 고치므로 버려도 되는 컨테이너에만 돌린다.
사용: DB_CONTAINER=<컨테이너> DB_PORT=<포트> PHP_API_DIR=<PHP 저장소> BASE=http://127.0.0.1:<포트> python3 contract/lesson_requests_check.py
PHP 저장소의 마이그레이션과 시더(migrate --seed)를 적용한 DB 이고 Spring 과 JWT_SECRET 이 같아야 한다."""
import datetime, json, os, subprocess, sys, urllib.error, urllib.request

DB = os.environ["DB_CONTAINER"]   # 공용 DB 를 실수로 고치지 않게 기본값을 두지 않는다
BASE = os.environ["BASE"]
TOKEN_SCRIPT = r"""
echo json_encode([
    "user" => auth("api")->login(App\Models\User::find(1)),
    "trainer" => auth("trainer")->login(App\Models\Trainer::find(1)),
    "trainer2" => auth("trainer")->login(App\Models\Trainer::find(2)),
    "owner" => auth("owner")->login(App\Models\Owner::find(1)),
    "owner2" => auth("owner")->login(App\Models\Owner::find(2)),
    "admin" => auth("admin")->login(App\Models\Admin::find(1)),
]);
"""


def sql(query):
    r = subprocess.run(["docker", "exec", "-i", DB, "mysql", "-uroot", "-proot", "-N", "--default-character-set=utf8mb4", "prot"], input=query, capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit("SQL 실패: " + r.stderr[-500:])
    return [line.split("\t") for line in r.stdout.strip().split("\n") if line]


def one(query):
    return sql(query)[0][0]


def tokens():
    env = {**os.environ, "DB_CONNECTION": "mysql", "DB_HOST": "127.0.0.1", "DB_PORT": os.environ["DB_PORT"], "DB_DATABASE": "prot", "DB_USERNAME": "root", "DB_PASSWORD": "root"}
    raw = subprocess.run([os.environ.get("PHP_BIN", "/opt/homebrew/opt/php@8.5/bin/php"), "artisan", "tinker", "--execute", TOKEN_SCRIPT],
                         cwd=os.environ["PHP_API_DIR"], env=env, capture_output=True, text=True).stdout
    return json.loads(raw[raw.index("{"):])


TOKENS = tokens()
FAILS = []


def call(who, method, path, body=None):
    headers = {"Accept": "application/json", "Content-Type": "application/json", "Authorization": "Bearer " + TOKENS[who]}
    if who != "user":
        headers["X-Center-Id"] = "3" if who == "owner2" else "1"
    req = urllib.request.Request(BASE + path, method=method, headers=headers, data=None if body is None else json.dumps(body).encode())
    try:
        with urllib.request.urlopen(req) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, {"message": raw.decode("utf-8", "replace")[:200]}


def check(name, ok, detail=""):
    print(("ok   " if ok else "FAIL ") + name + ("" if ok else f"  → {detail}"))
    if not ok:
        FAILS.append(name)


def expect(name, result, status, contains=None):
    code, body = result
    check(name, code == status and (contains is None or contains in body.get("message", "")), f"{code} {body.get('message')}")
    return body


NOW = datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=9))).replace(tzinfo=None, microsecond=0)


def at(days, hour):
    return (NOW + datetime.timedelta(days=days)).replace(hour=hour, minute=0, second=0)


def fmt(t):
    return t.strftime("%Y-%m-%d %H:%M:%S")


# ---- 준비: 트레이너 1, 2 와 회원(명부 1)의 일정을 비우고 새 이용권에 확정 예약을 만든다
sql("update pt_bookings set status='CANCELED' where (trainer_id in (1,2,3) or center_user_id=1) and status='PENDING';"
    "update lessons set status='CANCELED' where (trainer_id in (1,2,3) or center_user_id=1) and status in ('SCHEDULED','IN_PROGRESS');"
    "delete from membership_pauses where center_user_id=1;"
    "delete from availabilities where trainer_id in (1,2) and center_id=1;")
for trainer in (1, 2):
    for day in ("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"):
        sql(f"insert into availabilities (trainer_id,center_id,day,start_time,end_time,repeat_type,slot_minutes,started_on,ended_on,created_at,updated_at) values ({trainer},1,'{day}','06:00','22:00','WEEKLY',60,'{NOW.date() - datetime.timedelta(days=7)}','{NOW.date() + datetime.timedelta(days=60)}',now(),now())")
sql("delete from holidays where date >= curdate()") if sql("show tables like 'holidays'") else None
ticket = one(f"insert into pt_tickets (center_id,center_user_id,trainer_id,name,type,lesson_count,lesson_minutes,price,started_on,expired_on,is_restorable,created_at,updated_at) values (1,1,1,'확인용','NORMAL',20,60,1000000,'{NOW.date() - datetime.timedelta(days=30)}','{NOW.date() + datetime.timedelta(days=60)}',1,now(),now()); select last_insert_id()")


def booking(start, round_no):
    b = one(f"insert into pt_bookings (center_id,center_user_id,trainer_id,pt_ticket_id,product_name,lesson_minutes,scheduled_started_at,scheduled_ended_at,status,responded_at,created_at,updated_at) values (1,1,1,{ticket},'확인용',60,'{fmt(start)}','{fmt(start + datetime.timedelta(hours=1))}','ACCEPTED','{fmt(NOW)}','{fmt(NOW)}','{fmt(NOW)}'); select last_insert_id()")
    lesson = one(f"insert into lessons (center_id,center_user_id,trainer_id,pt_ticket_id,pt_booking_id,round,scheduled_started_at,scheduled_ended_at,status,created_at,updated_at) values (1,1,1,{ticket},{b},{round_no},'{fmt(start)}','{fmt(start + datetime.timedelta(hours=1))}','SCHEDULED','{fmt(NOW)}','{fmt(NOW)}'); select last_insert_id()")
    return b, lesson


def lesson_row(lesson, columns):
    return sql(f"select {columns} from lessons where id={lesson}")[0]


def request_id(lesson):
    return one(f"select id from lesson_requests where lesson_id={lesson} order by id desc limit 1")


b1, l1 = booking(at(3, 10), 1)
b2, l2 = booking(at(4, 10), 2)
b3, l3 = booking((NOW + datetime.timedelta(hours=3)).replace(second=0), 3)
b4, l4 = booking(at(5, 10), 4)

# ---- 제때 취소는 승인 없이 바로
expect("확정 예약은 바로 바꿀 수 없다", call("user", "PATCH", f"/api/pt-bookings/{b1}/reschedule", {"date": str(at(6, 10).date()), "start_time": "10:00"}), 403, "트레이너")
body = expect("예약 상세", call("user", "GET", f"/api/pt-bookings/{b1}"), 200)
check("change_approval_required 1, 요청 없음", body["data"].get("change_approval_required") == 1 and body["data"].get("change_request") is None, body["data"].get("change_request"))
expect("대기 신청으로 보고 누른 취소는 막는다", call("user", "PATCH", f"/api/pt-bookings/{b1}/cancel", {"only_pending": True}), 403, "이미 승인")
expect("예전 화면의 취소 요청", call("user", "POST", f"/api/pt-bookings/{b1}/change-requests", {"type": "CANCEL"}), 403, "바로")
expect("제때 취소", call("user", "PATCH", f"/api/pt-bookings/{b1}/cancel"), 200)
check("제때 취소: 수업 취소, 차감 없음", lesson_row(l1, "status,is_late_canceled") == ["CANCELED", "0"], lesson_row(l1, "status,is_late_canceled"))
check("신청도 취소", one(f"select status from pt_bookings where id={b1}") == "CANCELED")
check("뒤 회차가 당겨진다", [lesson_row(l, "round")[0] for l in (l2, l3, l4)] == ["1", "2", "3"], [lesson_row(l, "round") for l in (l2, l3, l4)])

# ---- 규정이 없는 예전 예약의 24시간 안 취소는 1회 차감
expect("늦은 취소", call("user", "PATCH", f"/api/pt-bookings/{b3}/cancel"), 200)
check("늦은 취소: 1회 차감, 회차 그대로", lesson_row(l3, "status,is_late_canceled,round") == ["CANCELED", "1", "2"], lesson_row(l3, "status,is_late_canceled,round"))

# ---- 변경 요청 → 트레이너 승인. 그 사이 시간이 차면 승인 실패, 비면 승인
new_day = str(at(6, 14).date())
ask = {"type": "RESCHEDULE", "date": new_day, "start_time": "14:00"}
expect("변경 요청", call("user", "POST", f"/api/pt-bookings/{b2}/change-requests", ask), 200)
expect("같은 수업에 두 번 요청", call("user", "POST", f"/api/pt-bookings/{b2}/change-requests", ask), 403, "이미")
expect("본문 없는 요청", call("user", "POST", f"/api/pt-bookings/{b2}/change-requests"), 422)
check("요청만으로는 수업이 그대로", lesson_row(l2, "scheduled_started_at")[0] != f"{new_day} 14:00:00")
body = call("user", "GET", "/api/pt-bookings")[1]
check("목록에 대기 중 요청", any(str(b["id"]) == b2 and (b.get("change_request") or {}).get("status") == "PENDING" for b in body["data"]), str(body)[:200])
expect("승인 대기 중인 수업은 트레이너를 못 바꾼다", call("owner", "PATCH", f"/api/owner/lessons/{l2}/trainer", {"trainer_id": 2}), 403, "요청")
r2 = request_id(l2)
body = expect("대표 요청 목록", call("owner", "GET", "/api/owner/lesson-requests"), 200)
check("대표 목록에는 시간 변경이 없다", not any(str(r["id"]) == r2 for r in body["data"]), body["data"])
body = expect("트레이너 요청 목록", call("trainer", "GET", "/api/trainer/change-requests"), 200)
check("트레이너 목록에 요청", any(str(r["id"]) == r2 and r["status"] == "PENDING" and r["approval_deadline_at"] for r in body["data"]), body["data"])
expect("다른 트레이너는 승인할 수 없다", call("trainer2", "POST", f"/api/trainer/change-requests/{r2}/approve"), 404)
taken = one(f"insert into lessons (center_id,center_user_id,trainer_id,pt_ticket_id,round,scheduled_started_at,scheduled_ended_at,status,created_at,updated_at) values (1,2,1,{ticket},9,'{new_day} 14:00:00','{new_day} 15:00:00','SCHEDULED',now(),now()); select last_insert_id()")
expect("그 사이 찬 시간은 승인할 수 없다", call("trainer", "POST", f"/api/trainer/change-requests/{r2}/approve"), 403, "원래 예약")
check("요청은 대기 그대로", one(f"select status from lesson_requests where id={r2}") == "PENDING")
sql(f"delete from lessons where id={taken}")
expect("변경 승인", call("trainer", "POST", f"/api/trainer/change-requests/{r2}/approve"), 200)
check("수업과 신청의 시각이 바뀐다", lesson_row(l2, "scheduled_started_at")[0] == f"{new_day} 14:00:00" and sql(f"select scheduled_started_at, rescheduled_at is not null from pt_bookings where id={b2}")[0] == [f"{new_day} 14:00:00", "1"])
expect("같은 요청 두 번 승인", call("trainer", "POST", f"/api/trainer/change-requests/{r2}/approve"), 403, "이미 처리")

# ---- 철회, 거절
ask4 = {"type": "RESCHEDULE", "date": new_day, "start_time": "16:00"}
expect("변경 요청(철회용)", call("user", "POST", f"/api/pt-bookings/{b4}/change-requests", ask4), 200)
expect("철회", call("user", "DELETE", f"/api/pt-bookings/{b4}/change-requests"), 200)
expect("철회한 요청은 승인할 수 없다", call("trainer", "POST", f"/api/trainer/change-requests/{request_id(l4)}/approve"), 403, "철회")
expect("변경 요청(거절용)", call("user", "POST", f"/api/pt-bookings/{b4}/change-requests", ask4), 200)
expect("거절", call("trainer", "POST", f"/api/trainer/change-requests/{request_id(l4)}/reject", {}), 200)
check("거절하면 수업 그대로", lesson_row(l4, "status")[0] == "SCHEDULED" and lesson_row(l4, "scheduled_started_at")[0] != f"{new_day} 16:00:00")

# ---- 대체 수업
busy_start = lesson_row(l4, "scheduled_started_at")[0]
busy = one(f"insert into lessons (center_id,center_user_id,trainer_id,pt_ticket_id,round,scheduled_started_at,scheduled_ended_at,status,created_at,updated_at) values (1,2,3,{ticket},9,'{busy_start}',date_add('{busy_start}', interval 1 hour),'SCHEDULED',now(),now()); select last_insert_id()")
expect("겹치는 수업이 있는 트레이너로 못 바꾼다", call("owner", "PATCH", f"/api/owner/lessons/{l4}/trainer", {"trainer_id": 3}), 403, "그 시간")
sql(f"delete from lessons where id={busy}")
expect("다른 센터 대표는 못 바꾼다", call("owner2", "PATCH", f"/api/owner/lessons/{l4}/trainer", {"trainer_id": 2}), 403, "자기 센터")
expect("트레이너 바꾸기", call("owner", "PATCH", f"/api/owner/lessons/{l4}/trainer", {"trainer_id": 2}), 200)
check("수업, 신청의 트레이너만 바뀐다", [lesson_row(l4, "trainer_id")[0], one(f"select trainer_id from pt_bookings where id={b4}"), one(f"select trainer_id from pt_tickets where id={ticket}")] == ["2", "2", "1"])
body = expect("대체 트레이너가 수업을 연다", call("trainer2", "GET", f"/api/trainer/lessons/{l4}"), 200)
body = expect("트레이너의 회원 상세", call("owner", "GET", "/api/owner/center-trainers/" + one("select id from center_trainers where center_id=1 and trainer_id=1") + "/users/1"), 200)
check("예정 수업에 대체한 수업", any(str(l["id"]) == l4 and l["trainer_id"] == 2 for l in body["data"].get("upcoming_lessons", [])), body["data"].get("upcoming_lessons"))

# ---- 마감한 수업 복구
past = fmt(NOW - datetime.timedelta(days=2))
l5 = one(f"insert into lessons (center_id,center_user_id,trainer_id,pt_ticket_id,round,scheduled_started_at,scheduled_ended_at,status,is_late_canceled,created_at,updated_at) values (1,1,1,{ticket},8,'{past}',date_add('{past}', interval 1 hour),'CANCELED',1,now(),now()); select last_insert_id()")
sql(f"insert into settlement_items (lesson_id,center_id,trainer_id,month,price,lesson_count,pay_rate,owner_id,closed_at) values ({l5},1,1,'{past[:7]}',1000000,20,50,1,now())")
item = sql(f"select * from settlement_items where lesson_id={l5}")
expect("마감한 수업은 바로 복구할 수 없다", call("trainer", "PATCH", f"/api/trainer/lessons/{l5}/restore", {"reason": "확인"}), 403, "대표 승인")
body = expect("수업 확인 현황", call("trainer", "GET", "/api/trainer/lesson-confirmations"), 200)
row = next((l for l in body["data"] if str(l["id"]) == l5), {})
check("요청할 수 있다고 내려준다", row.get("can_request_restore") == 1 and row.get("is_restorable") == 0, row)
expect("복구 요청", call("trainer", "POST", f"/api/trainer/lessons/{l5}/restore-requests", {"reason": "확인"}), 200)
expect("남의 수업 복구 요청", call("trainer2", "POST", f"/api/trainer/lessons/{l5}/restore-requests", {"reason": "확인"}), 403)
expect("복구 승인", call("owner", "POST", f"/api/owner/lesson-requests/{request_id(l5)}/approve"), 200)
check("복구됨", lesson_row(l5, "is_late_canceled, restored_at is not null") == ["0", "1"], lesson_row(l5, "is_late_canceled, restored_at"))
check("확정한 정산 줄은 그대로", sql(f"select * from settlement_items where lesson_id={l5}") == item)
expect("정산표", call("owner", "GET", f"/api/owner/settlements?month={past[:7]}"), 200)



# ---- 대체 트레이너가 담당 회원이 아니었어도 루틴을 보고 수업을 시작, 종료하고 정산은 그 트레이너에게
sql("delete from trainer_users where trainer_id=2 and center_user_id=1")
soon = NOW + datetime.timedelta(minutes=2)
b6, l6 = booking(soon, 10)
expect("담당 아닌 트레이너는 루틴을 볼 수 없다", call("trainer2", "GET", "/api/trainer/routines?center_user_id=1"), 403, "담당")
expect("오늘 수업의 트레이너 바꾸기", call("owner", "PATCH", f"/api/owner/lessons/{l6}/trainer", {"trainer_id": 2}), 200)
expect("대체 트레이너가 루틴을 본다", call("trainer2", "GET", "/api/trainer/routines?center_user_id=1"), 200)
routine = one("insert into routines (center_id,center_user_id,trainer_id,title,is_draft,created_at,updated_at) values (1,1,2,'확인용',0,now(),now()); select last_insert_id()")
item = one(f"insert into routine_exercises (routine_id,exercise_id,`order`,created_at,updated_at) select {routine}, id, 1, now(), now() from exercises limit 1; select last_insert_id()")
sql(f"insert into routine_sets (routine_exercise_id,`order`,type,weight,reps,created_at,updated_at) values ({item},1,'NORMAL',10,10,now(),now())")
expect("대체 트레이너가 수업 시작", call("trainer2", "PATCH", f"/api/trainer/lessons/{l6}/start", {"routine_id": int(routine)}), 200)
expect("대체 트레이너가 수업 종료", call("trainer2", "PATCH", f"/api/trainer/lessons/{l6}/end"), 200)
body = expect("대체 트레이너의 정산표", call("trainer2", "GET", f"/api/trainer/settlement-sheet?month={NOW:%Y-%m}"), 200)
check("정산표에 대체한 수업", f'"lesson_id": {l6},' in json.dumps(body) or f'"id": {l6},' in json.dumps(body), json.dumps(body)[:600])

# ---- 기한 후 취소
_, l7 = booking(NOW - datetime.timedelta(minutes=30), 11)
expect("기한 후 취소", call("trainer", "PATCH", f"/api/trainer/lessons/{l7}/late-cancel"), 200)
check("1회 차감, 노쇼 아님", lesson_row(l7, "status,is_late_canceled,is_no_show") == ["CANCELED", "1", "0"], lesson_row(l7, "status,is_late_canceled,is_no_show"))

# ---- 담당이 끝난 회원의 메모는 트레이너에게만 감춘다
sql(f"delete from trainer_users where trainer_id=2 and center_user_id=2;"
    f"delete from pt_bookings where trainer_id=2 and center_user_id=2 and status='PENDING';"
    f"update pt_tickets set deleted_at=now() where trainer_id=2 and center_user_id=2;"
    f"insert into trainer_users (trainer_id,center_user_id,source,coaching_memo,memo_updated_at,created_at,updated_at) values (2,2,'TICKET','지난 메모',now(),now(),now());"
    f"insert into pt_tickets (center_id,center_user_id,trainer_id,name,type,lesson_count,lesson_minutes,price,started_on,expired_on,is_restorable,created_at,updated_at) values (1,2,2,'끝난 이용권','NORMAL',1,60,1,'2026-01-01','2026-02-01',1,now(),now())")
body = expect("끝난 회원 상세(트레이너)", call("trainer2", "GET", "/api/trainer/users/2"), 200)
check("메모 감춤", body["data"]["coaching_memo"] is None and body["data"]["is_memo_locked"] == 1, body["data"])
expect("메모 고치기 막음", call("trainer2", "PATCH", "/api/trainer/users/2/coaching-memo", {"coaching_memo": "새 메모"}), 403, "담당이 끝난")
expect("트레이너 회원 목록", call("trainer2", "GET", "/api/trainer/users"), 200)
ct2 = one("select id from center_trainers where center_id=1 and trainer_id=2")
body = expect("끝난 회원 상세(대표)", call("owner", "GET", f"/api/owner/center-trainers/{ct2}/users/2"), 200)
check("대표는 메모를 본다", body["data"]["coaching_memo"] == "지난 메모", body["data"])

# ---- 휴회 처리 알림은 담당 트레이너에게
sql("""update memberships set pause_rule='{"is_allowed":1}' where center_user_id=1""")
for action in ("reject", "approve"):
    pause = one(f"insert into membership_pauses (center_id,center_user_id,status,started_on,ended_on,created_at,updated_at) values (1,1,'PENDING','{NOW.date() + datetime.timedelta(days=20)}','{NOW.date() + datetime.timedelta(days=26)}',now(),now()); select last_insert_id()")
    before = int(one("select count(*) from notifications where type='MEMBER_PAUSED'"))
    expect(f"휴회 {action}", call("owner", "POST", f"/api/owner/membership-pauses/{pause}/{action}", {"reason": "확인"}), 200)
    check(f"휴회 {action} 알림", int(one("select count(*) from notifications where type='MEMBER_PAUSED'")) > before)
    sql(f"delete from membership_pauses where id={pause}")

# ---- 정산 문의와 답변 알림 (지난 달 수업)
last_month = (NOW.replace(day=1) - datetime.timedelta(days=3)).replace(hour=10, minute=0, second=0)
l8 = one(f"insert into lessons (center_id,center_user_id,trainer_id,pt_ticket_id,round,scheduled_started_at,scheduled_ended_at,status,member_confirm_status,created_at,updated_at) values (1,1,1,{ticket},12,'{fmt(last_month)}','{fmt(last_month + datetime.timedelta(hours=1))}','COMPLETED','CONFIRMED',now(),now()); select last_insert_id()")
expect("정산 문의", call("trainer", "POST", f"/api/trainer/settlement-sheet/lessons/{l8}/objection", {"reason": "확인"}), 200)
check("대표에게 문의 알림", int(one("select count(*) from notifications where type='OWNER_SETTLEMENT_OBJECTED'")) == 1)
expect("보류 해제", call("owner", "DELETE", f"/api/owner/settlements/lessons/{l8}/hold"), 200)
check("트레이너에게 답변 알림", int(one("select count(*) from notifications where type='SETTLEMENT_ANSWERED'")) == 1)

# ---- 관리자가 확정 예약의 시각을 바꾸면 신청 시각도 같이
b9, l9 = booking(at(8, 10), 13)
moved = at(9, 15)
expect("관리자 시각 변경", call("admin", "PATCH", f"/api/admin/lessons/{l9}", {"status": "SCHEDULED", "scheduled_started_at": fmt(moved), "scheduled_ended_at": fmt(moved + datetime.timedelta(hours=1))}), 200)
check("신청 시각도 바뀜", one(f"select scheduled_started_at from pt_bookings where id={b9}") == fmt(moved))

# ---- 상품 신청은 신청 때 값을 남긴다
sql("update pt_products set price=0 where id=2 and trainer_id=1")
body = call("user", "POST", "/api/pt-bookings", {"trainer_id": 1, "pt_product_id": 2, "date": str(at(10, 9).date()), "start_time": "09:00", "cancel_policy": "PREVIOUS_DAY"})
expect("상품 신청", body, 200)
check("신청 때 상품 값", int(one("select count(*) from pt_bookings where center_user_id=1 and status='PENDING' and pt_product_id=2 and product_snapshot is not null")) == 1)

print(f"실패 {len(FAILS)}건")
sys.exit(1 if FAILS else 0)
