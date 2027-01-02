package kr.co.prot.api.trainerapp;

import java.time.LocalDate;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 담당이 이어지는 연결 (PHP TrainerUser::scopeWhereOngoing). 이 트레이너와 PT 이용권이 있었는데 모두 끝났고 남은 예정 수업, 대기 신청도 없으면
 * 담당이 끝난 것이다. 이용권 없이 담당 회원으로만 등록한 연결은 이어지는 것으로 본다. 대체 수업으로만 맡은 연결(등록 코드가 아니고 이용권 없이 수업만 있음)은
 * 남은 수업이 없으면 끝난 것이다. 코칭 메모 열람과 휴회 알림이 같이 쓴다.
 */
public final class AssignedTrainers {

    private static final String TICKET = "select 1 from pt_tickets o where o.trainer_id = tu.trainer_id and o.center_user_id = tu.center_user_id and o.deleted_at is null";

    /** 코드 등록만으로는 세지 않는, 이용권이나 남은 수업·신청이 있는 연결 */
    private static final String WORK = " (exists (" + TICKET + " and o.refunded_at is null and o.expired_on >= :today"
            + " and (select count(*) from lessons ul where ul.pt_ticket_id = o.id and (ul.status != 'CANCELED' or ul.is_late_canceled = 1)) < o.lesson_count)"
            + " or exists (select 1 from lessons ol where ol.trainer_id = tu.trainer_id and ol.center_user_id = tu.center_user_id and ol.status in ('SCHEDULED', 'IN_PROGRESS'))"
            + " or exists (select 1 from pt_bookings ob where ob.trainer_id = tu.trainer_id and ob.center_user_id = tu.center_user_id and ob.status = 'PENDING')) ";

    private static final String CODE_ONLY = "tu.source = 'CODE' and not exists (" + TICKET + ")";

    /** trainer_users 별칭 tu 와 :today 를 쓰는 조건 */
    public static final String ONGOING = " ((" + CODE_ONLY + ") or" + WORK + ") ";

    /** 담당을 넘긴 상태 — :t 의 담당은 끝났고 :cu 를 다른 트레이너가 이어서 맡고 있다. 일지(루틴) 저장과 알림만 쓴다. :today 를 쓴다 */
    public static final String HANDED_OVER = " (not exists (select 1 from trainer_users tu where tu.center_user_id = :cu and tu.trainer_id = :t and ((" + CODE_ONLY
            + " and not exists (select 1 from lessons hl where hl.trainer_id = tu.trainer_id and hl.center_user_id = tu.center_user_id)) or" + WORK + "))"
            + " and exists (select 1 from trainer_users tu where tu.center_user_id = :cu and tu.trainer_id != :t and" + WORK + ")) ";

    /** PHP Conversation::isAssigned. 처음 신청한 회원은 수락 전까지 연결 행이 없어 대기 신청은 따로 본다 */
    private static final String ASSIGNED = "exists (select 1 from trainer_users tu where tu.trainer_id = :t and tu.center_user_id = :cu and" + ONGOING + ")"
            + " or exists (select 1 from pt_bookings pb where pb.trainer_id = :t and pb.center_user_id = :cu and pb.status = 'PENDING')";

    public static boolean isAssigned(JdbcClient jdbc, long trainerId, long centerUserId) {
        return check(jdbc, ASSIGNED, trainerId, centerUserId);
    }

    /** PHP Conversation::canEnter. 담당이거나 이미 대화가 있다 */
    public static boolean canEnter(JdbcClient jdbc, long trainerId, long centerUserId) {
        return check(jdbc, ASSIGNED + " or exists (select 1 from conversations c where c.type = 'USER_TRAINER' and c.trainer_id = :t and c.center_user_id = :cu)", trainerId, centerUserId);
    }

    private static boolean check(JdbcClient jdbc, String condition, long trainerId, long centerUserId) {
        return jdbc.sql("select count(*) from dual where " + condition)
                .param("t", trainerId).param("cu", centerUserId).param("today", LocalDate.now(Dates.SEOUL)).query(Long.class).single() > 0;
    }

    private AssignedTrainers() {
    }
}
