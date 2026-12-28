#!/usr/bin/env python3
"""동시 요청 비교: 같은 요청을 N 개 스레드로 동시에 보내 PHP 와 Spring 의 성공 개수와 최종 DB 상태를 비교한다.
사용: python3 contract/race.py [시나리오 이름 일부] (write_compare.py 와 같은 환경변수. PHP 는 PHP_CLI_SERVER_WORKERS=12 로 띄워야 진짜 동시에 처리한다)
시나리오: 기존 쓰기 케이스(write-cases*.json)의 이름 base 를 N 번(또는 variants 를 돌려 가며) 보낸다. 요청 안의 {i} 는 스레드 번호.
같은 시나리오를 ROUNDS(기본 3)번 되풀이한다. 누가 이기는지는 달라도 되고, 상태 코드 개수와 checks 쿼리 결과가 같아야 한다."""
import collections
import concurrent.futures
import json
import os
import re
import sys
import threading
import urllib.error
import urllib.request

import write_compare as w

ROUNDS = int(os.environ.get("ROUNDS", "3"))
ALL = {c["name"]: c for f in [w.HERE / "write-cases.json", *sorted(w.HERE.glob("write-cases-*.json"))] for c in json.loads(f.read_text())}

# 시나리오. n: 동시 요청 수, base: 기존 케이스 이름, before: 추가 SQL, vary: 스레드마다 {i} 대신 쓸 값, checks: 끝난 뒤 보는 쿼리
SCENARIOS = [
    dict(name="체크인 같은 날 두 번", base="회원 체크인 QR 첫 체크인", n=8,
         checks=["select count(*) from check_ins where center_user_id=1 and checked_in_on=curdate()",
                 "select attendance_count from users where id=1",
                 "select count(*) from xp_histories where user_id=1 and earned_on=curdate()",
                 "select count(*) from point_histories where user_id=1 and reason='CHECK_IN'"]),
    dict(name="PT 예약 신청 같은 시간 8건", base="회원 예약신청 이용권", n=8,
         checks=["select count(*) from pt_bookings where center_user_id=1 and status='PENDING'"]),
    dict(name="PT 예약 수락 같은 신청 중복", base="트레이너 예약수락 새 이용권", n=8,
         checks=["select count(*) from lessons where pt_booking_id=6", "select status from pt_bookings where id=6",
                 "select count(*) from pt_tickets where center_user_id=(select center_user_id from pt_bookings where id=6) and created_at>=date_sub(now(), interval 1 hour)"]),
    dict(name="PT 예약 수락 같은 시간 두 신청", base="트레이너 예약수락 새 이용권", n=2, variants=["6", "9001"], vary_path=("/6/accept", "/{v}/accept"),
         before="create table _race_t select * from pt_bookings where id=6; update _race_t set id=9001; insert into pt_bookings select * from _race_t; drop table _race_t;",
         checks=["select count(*) from lessons where trainer_id=(select trainer_id from pt_bookings where id=6) and scheduled_started_at=(select scheduled_started_at from pt_bookings where id=6) and status!='CANCELED'",
                 "select status, count(*) from pt_bookings where id in (6,9001) group by status order by status"]),
    dict(name="쿠폰 교환 같은 키 8건", base="user 쿠폰교환 교환", n=8,
         checks=["select count(*) from user_coupons where user_id=1", "select coalesce(sum(remaining_point),0), min(remaining_point) from point_histories where user_id=1 and center_id=1"]),
    dict(name="쿠폰 교환 다른 키 8건 (포인트 450, 한 장 100)", base="user 쿠폰교환 교환", n=8, json_patch={"exchange_key": "k{i}"},
         checks=["select count(*) from user_coupons where user_id=1", "select coalesce(sum(remaining_point),0), min(remaining_point) from point_histories where user_id=1 and center_id=1",
                 "select count(*) from point_histories where user_id=1 and point<0"]),
    dict(name="쿠폰 월 발급 한도 1장", base="user 쿠폰교환 교환", n=8, path="/api/coupons/903/exchange", json_patch={"exchange_key": "m{i}"},
         checks=["select count(*) from user_coupons where user_id=1 and coupon_id=903", "select coalesce(sum(remaining_point),0) from point_histories where user_id=1 and center_id=1"]),
    dict(name="휴회 신청 중복", base="휴회 회원 신청", n=8,
         checks=["select count(*) from membership_pauses where center_user_id=1 and status in ('PENDING','APPROVED','ACTIVE')", "select count(*) from membership_pauses where center_user_id=1"]),
    dict(name="수업 종료 이중 호출", base="트레이너 수업 종료 종료", n=8,
         checks=["select status from lessons where id=14", "select count(*) from messages where lesson_id=14", "select count(*) from notifications where notifiable_type='lesson' and notifiable_id=14"]),
    dict(name="일지 전송 이중 호출", base="트레이너 일지 전송", n=8,
         checks=["select count(*) from messages where lesson_id=12", "select count(*) from notifications where notifiable_type='message'"]),
    dict(name="대표 회원 등록 같은 전화번호", base="대표 회원 등록 회원만", n=8,
         checks=["select count(*) from center_users where center_id=1 and contact='01099990001' and deleted_at is null"]),
    dict(name="회원 가입 같은 번호", base="회원 가입 성공", n=8,
         checks=["select count(*) from users where contact='01077770001'"]),
    dict(name="포인트 적립 합계", base="owner 포인트조정 적립", n=8,
         checks=["select coalesce(sum(point),0), coalesce(sum(remaining_point),0) from point_histories where user_id=1 and center_id=1", "select count(*) from point_histories where user_id=1 and center_id=1"]),
    dict(name="직접 수업 등록 같은 시간 겹침", base="트레이너 직접등록 등록", n=8,
         checks=["select count(*) from lessons where trainer_id=(select trainer_id from pt_tickets where id=4) and scheduled_started_at=concat(date_add(curdate(),interval 3 day),' 10:00:00') and status!='CANCELED'"]),
    dict(name="이용권 남은 횟수 1에 동시 8건 (시간 다름)", base="트레이너 직접등록 등록", n=8, json_patch={"scheduled_started_at": "{D+3} 1{i}:00:00"},
         before="update pt_tickets set lesson_count=(select count(*) from lessons l where l.pt_ticket_id=4 and (l.status!='CANCELED' or l.is_late_canceled=1))+2 where id=4;",
         checks=["select count(*) from lessons l where l.pt_ticket_id=4 and l.status!='CANCELED'", "select lesson_count from pt_tickets where id=4"]),
    dict(name="예약 신청 남은 횟수 1에 동시 8건 (시간 다름)", base="회원 예약신청 이용권", n=8, json_patch={"start_time": "1{i}:00"},
         before="update pt_tickets set lesson_count=(select count(*) from lessons l where l.pt_ticket_id=4 and (l.status!='CANCELED' or l.is_late_canceled=1))+1 where id=4;",
         checks=["select count(*) from pt_bookings where pt_ticket_id=4 and status='PENDING'"]),
    dict(name="대표 회원 수정 두 회원이 같은 번호로 변경", base="대표 회원 수정 이름 변경", n=8, variants=["25", "26"], vary_path=("/25", "/{v}"), json_patch={"contact": "01055663355"},
         before="update center_users set user_id=null, center_id=1, deleted_at=null where id in (25,26);",
         checks=["select count(*) from center_users where center_id=1 and contact='01055663355' and deleted_at is null"]),
]


def build(sc, i):
    case = json.loads(json.dumps(ALL[sc["base"]], ensure_ascii=False))
    if sc.get("path"):
        case["path"] = sc["path"]
    if sc.get("json_patch"):
        case["json"] = {**case.get("json", {}), **sc["json_patch"]}
    text = json.dumps(case, ensure_ascii=False).replace("{i}", str(i))
    case = json.loads(text)
    if sc.get("variants"):
        old, new = sc["vary_path"]
        case["path"] = case["path"].replace(old, new.replace("{v}", sc["variants"][i % len(sc["variants"])]))
    return case


def fire(base, sc):
    cases = [build(sc, i) for i in range(sc["n"])]
    barrier = threading.Barrier(len(cases))

    def one(case):
        barrier.wait()
        try:
            status, _ = w.call(base, case)
        except Exception as e:  # 연결 오류도 센다
            status = "ERR:" + type(e).__name__
        return status

    with concurrent.futures.ThreadPoolExecutor(len(cases)) as pool:
        return list(pool.map(one, cases))


def once(sc, base_sql):
    out = []
    base_case = ALL[sc["base"]]
    for name, base in (("php", w.PHP), ("spring", w.SPRING)):
        w.restore(base_sql)
        w.CASE_NOW = __import__("datetime").datetime.now().replace(microsecond=0)
        sql = (base_case.get("before") or "") + (sc.get("before") or "")
        if sql:
            w.sh(w.MYSQL, w.dated(sql))
        statuses = fire(base, sc)
        __import__("time").sleep(1.0)
        checks = [w.sh(w.MYSQL[:-1] + ["-N", "prot"], w.dated(q)).strip().replace("\t", ",").replace("\n", "|") for q in sc["checks"]]
        out.append((collections.Counter(statuses), checks))
    return out


def fmt(counter):
    return " ".join(f"{k}x{v}" for k, v in sorted(counter.items(), key=lambda kv: str(kv[0])))


if __name__ == "__main__":
    only = sys.argv[1] if len(sys.argv) > 1 else ""
    base_sql = w.baseline()
    bad = 0
    ran = 0
    for sc in SCENARIOS:
        if only not in sc["name"]:
            continue
        ran += 1
        problems = []
        for r in range(ROUNDS):
            (pc, pk), (sc_, sk) = once(sc, base_sql)
            line = f"  [{r + 1}] PHP {fmt(pc)} | 검사 {pk}\n      Spring {fmt(sc_)} | 검사 {sk}"
            same = pc == sc_ and pk == sk
            print(("OK   " if same else "FAIL ") + sc["name"] + "\n" + line)
            if not same:
                problems.append(r)
        bad += bool(problems)
    w.restore(base_sql)
    print(f"{ran - bad}/{ran} 같음")
    sys.exit(1 if bad else 0)
