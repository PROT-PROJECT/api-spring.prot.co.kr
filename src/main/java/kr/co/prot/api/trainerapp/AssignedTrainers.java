package kr.co.prot.api.trainerapp;

/**
 * 담당이 이어지는 연결 (PHP TrainerUser::scopeWhereOngoing). 이 트레이너와 PT 이용권이 있었는데 모두 끝났고 남은 예정 수업, 대기 신청도 없으면
 * 담당이 끝난 것이다. 이용권 없이 담당 회원으로만 등록한 연결은 이어지는 것으로 본다. 대체 수업으로만 맡은 연결(등록 코드가 아니고 이용권 없이 수업만 있음)은
 * 남은 수업이 없으면 끝난 것이다. 코칭 메모 열람과 휴회 알림이 같이 쓴다.
 */
public final class AssignedTrainers {

    private static final String TICKET = "select 1 from pt_tickets o where o.trainer_id = tu.trainer_id and o.center_user_id = tu.center_user_id and o.deleted_at is null";

    /** trainer_users 별칭 tu 와 :today 를 쓰는 조건 */
    public static final String ONGOING = " ((not exists (" + TICKET + ")"
            + " and (tu.source = 'CODE' or not exists (select 1 from lessons al where al.trainer_id = tu.trainer_id and al.center_user_id = tu.center_user_id and al.status != 'CANCELED')))"
            + " or exists (" + TICKET + " and o.refunded_at is null and o.expired_on >= :today"
            + " and (select count(*) from lessons ul where ul.pt_ticket_id = o.id and (ul.status != 'CANCELED' or ul.is_late_canceled = 1)) < o.lesson_count)"
            + " or exists (select 1 from lessons ol where ol.trainer_id = tu.trainer_id and ol.center_user_id = tu.center_user_id and ol.status in ('SCHEDULED', 'IN_PROGRESS'))"
            + " or exists (select 1 from pt_bookings ob where ob.trainer_id = tu.trainer_id and ob.center_user_id = tu.center_user_id and ob.status = 'PENDING')) ";

    private AssignedTrainers() {
    }
}
