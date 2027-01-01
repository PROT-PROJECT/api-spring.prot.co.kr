package kr.co.prot.api.scheduler;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.SafeLog;
import kr.co.prot.api.media.MediaStorage;
import kr.co.prot.api.pthealth.PtHealthRecords;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PHP Console\EraseWithdrawnAccounts + Traits\ErasesPersonalInfo (accounts:erase-withdrawn, 매일 05:00).
 * 탈퇴하고 7일(계정 복구 기간)이 지난 회원, 트레이너 계정의 개인정보를 지운다. 계정 행은 다른 기록이 가리켜서 이름, 연락처를 지운 채 남기고,
 * 본인이 쓴 글과 올린 파일은 지운다. 센터 명부, 회원권, 이용권, 예약, 수업, 루틴, 결제는 센터의 기록이라 남긴다. 출석은 이름과 시각만 분리 보관하고 원본을 지운다 (CheckInRetention).
 * 대표는 직접 탈퇴한(withdrawn_at) 계정만 같은 기간 뒤에 지운다 (eraseOwners).
 * 저장소의 파일 삭제는 되돌릴 수 없어 트랜잭션으로 묶지 않고 몇 번을 불러도 같은 결과가 되게 한다 (PHP 와 같다).
 * 중간에 오류가 나거나, 신고를 처리하지 않은 대화의 메시지가 남거나, 파일을 지우지 못하면 personal_info_erased_at 이 비어 있어 다음 날 다시 지운다.
 * 한 계정의 오류로 다른 계정이 밀리지 않게 기록만 하고 넘어간다. 로그에는 계정 id 와 예외 종류만 남기고 개인정보는 남기지 않는다 (SafeLog)
 */
@Component
public class WithdrawnAccountEraser {

    static final String ERASED_NAME = "알 수 없음";
    private static final Logger LOG = LoggerFactory.getLogger(WithdrawnAccountEraser.class);
    private static final int REJOIN_BLOCKED_DAYS = 7;
    private static final int VERIFIED_TTL_MINUTES = 30;
    private static final int CHUNK = 1000;
    /** 서버가 트레이너 이름으로 만든 수업 안내 카드. 회원이 수업일지를 계속 열 수 있게 직접 쓴 글에서 뺀다 */
    private static final List<String> LESSON_NOTICE_TYPES = List.of("LESSON_ENDED", "JOURNAL_ARRIVED");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final MediaStorage storage;
    private final PtHealthRecords health;
    private final CheckInRetention retention;
    private final ErasureLedger ledger;
    /** 이 서버가 파일을 지울 수 있는 저장소 이름 (media.disk, conversions_disk 와 맞춰 본다. PHP MEDIA_DISK) */
    private final String mediaDisk;

    public WithdrawnAccountEraser(JdbcClient jdbc, TransactionTemplate tx, MediaStorage storage, PtHealthRecords health, CheckInRetention retention, ErasureLedger ledger, @Value("${prot.media.disk:s3}") String mediaDisk) {
        this.ledger = ledger;
        this.jdbc = jdbc;
        this.tx = tx;
        this.storage = storage;
        this.health = health;
        this.retention = retention;
        this.mediaDisk = mediaDisk;
    }

    /** accounts:erase-withdrawn (매일 05:00) */
    @Scheduled(cron = "0 0 5 * * *", zone = "Asia/Seoul")
    public void eraseScheduled() {
        try {
            if (eraseAll()) {
                LOG.warn("accounts:erase-withdrawn 일부 계정을 지우지 못했습니다 (다음 날 다시 지웁니다)");
            }
        } catch (RuntimeException e) {
            LOG.error("accounts:erase-withdrawn 실패", SafeLog.scrub(e));
        }
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }

    /** 지울 계정(회원, 트레이너)을 모두 지운다. 한 계정이라도 실패했으면 true (PHP 명령의 FAILURE) */
    public boolean eraseAll() {
        boolean hasFailed = false;
        for (String type : List.of("user", "trainer")) {
            long last = 0;
            while (true) {
                // wherePersonalInfoErasable + eachById: 복구 기간이 지났고 아직 다 지우지 않은 탈퇴 계정을 id 순으로 천 개씩
                List<Map<String, Object>> chunk = jdbc.sql("select * from " + table(type) + " where deleted_at is not null and deleted_at <= :cutoff and personal_info_erased_at is null and id > :last order by id limit " + CHUNK)
                        .param("cutoff", now().minusDays(REJOIN_BLOCKED_DAYS)).param("last", last).query().listOfRows();
                if (chunk.isEmpty()) {
                    break;
                }
                for (Map<String, Object> account : chunk) {
                    last = id(account.get("id"));
                    try {
                        erase(type, account);
                    } catch (RuntimeException e) {
                        LOG.error("탈퇴 계정 개인정보 삭제 실패 type={} id={}", type, last, SafeLog.scrub(e));
                        hasFailed = true;
                    }
                }
            }
        }
        hasFailed |= eraseOwners();
        // 이미 개인정보를 지운 회원에게 출석 횟수와 경험치가 남아 있으면 지운다 (경험치를 남기던 때에 지운 계정)
        for (Long userId : jdbc.sql("select u.id from users u where u.deleted_at is not null and u.personal_info_erased_at is not null and (u.xp > 0 or u.attendance_count > 0"
                + " or u.representative_title is not null or u.kept_title is not null or exists (select 1 from xp_histories x where x.user_id = u.id))").query(Long.class).list()) {
            eraseGrowth(userId);
        }
        // 이미 개인정보를 지운 회원의 출석이 남아 있으면 분리해 보관한다 (출석을 분리하기 전에 지운 계정)
        for (Long userId : jdbc.sql("select u.id from users u where u.deleted_at is not null and u.personal_info_erased_at is not null"
                + " and exists (select 1 from check_ins c join center_users cu on cu.id = c.center_user_id where cu.user_id = u.id) order by u.id").query(Long.class).list()) {
            retention.separate(jdbc.sql("select id from center_users where user_id = :id").param("id", userId).query(Long.class).list());
        }
        return hasFailed;
    }

    /**
     * PHP Owner::erasePersonalInfo. 센터와 거래 기록, 동의 기록은 남긴다. 관리자가 지운 대표(withdrawn_at 없음)는 지우지 않는다.
     * 결제 카드가 남은 대표는 Toss 키를 지울 수 있는 PHP 의 같은 명령에 맡긴다
     */
    private boolean eraseOwners() {
        boolean hasFailed = false;
        for (Map<String, Object> owner : jdbc.sql("select o.id, o.contact from owners o where o.deleted_at <= :cutoff and o.withdrawn_at is not null and o.personal_info_erased_at is null"
                        + " and not exists (select 1 from center_subscriptions s join centers c on c.id = s.center_id where c.owner_id = o.id and s.billing_key is not null) order by o.id")
                .param("cutoff", now().minusDays(REJOIN_BLOCKED_DAYS)).query().listOfRows()) {
            try {
                eraseOwner(id(owner.get("id")), owner.get("contact"));
            } catch (RuntimeException e) {
                LOG.error("탈퇴 계정 개인정보 삭제 실패 type=owner id={}", owner.get("id"), SafeLog.scrub(e));
                hasFailed = true;
            }
        }
        return hasFailed;
    }

    private void eraseOwner(long id, Object contact) {
        remember("owner", id);
        String reported = " exists (select 1 from conversation_reports r where r.conversation_id = m.conversation_id and r.handled_at is null)";
        if (contact != null) {
            jdbc.sql("delete from contact_verifications where contact = :c and account_type = 'owner' and updated_at < :before")
                    .param("c", contact).param("before", now().minusMinutes(VERIFIED_TTL_MINUTES)).update();
        }
        for (String t : List.of("notifications", "notification_settings", "push_tokens", "client_errors")) {
            jdbc.sql("delete from " + t + " where account_type = 'owner' and account_id = :id").param("id", id).update();
        }
        jdbc.sql("delete from owner_support_inquiries where owner_id = :id").param("id", id).update();
        boolean keepContact = jdbc.sql("select count(*) from messages m where " + written("m") + " and" + reported)
                .param("type", "owner").param("id", id).query(Long.class).single() > 0;
        jdbc.sql("update owners set name = :n, contact = :c, email = null, password = '', updated_at = :now where id = :id")
                .param("n", ERASED_NAME).param("c", keepContact ? contact : null, java.sql.Types.VARCHAR).param("now", now()).param("id", id).update();

        List<Long> remainingMedia = new ArrayList<>();
        for (Long messageId : jdbc.sql("select m.id from messages m where " + written("m") + " and not" + reported + " order by m.id")
                .param("type", "owner").param("id", id).query(Long.class).list()) {
            if (eraseMedia("message", messageId, remainingMedia)) {
                jdbc.sql("delete from messages where id = :id").param("id", messageId).update();
            }
        }
        if (!remainingMedia.isEmpty()) {
            throw new IllegalStateException("저장소에서 지우지 못한 파일이 있습니다. media id: " + remainingMedia);
        }
        jdbc.sql("update owners set contact = null, personal_info_erased_at = :now where id = :id and not exists (select 1 from messages m where " + written("m") + ")")
                .param("now", now()).param("type", "owner").param("id", id).update();
    }

    /** User::eraseGrowth — 계정에 딸린 출석 횟수, 경험치, 칭호. 헬스장 명부의 출석 기록(check_ins)은 eraseCenterUserRecords 가 분리 보관한다 */
    private void eraseGrowth(long userId) {
        jdbc.sql("delete from xp_histories where user_id = :id").param("id", userId).update();
        jdbc.sql("update users set xp = 0, attendance_count = 0, representative_title = null, kept_title = null, updated_at = :now where id = :id and (xp <> 0 or attendance_count <> 0 or representative_title is not null or kept_title is not null)")
                .param("now", now()).param("id", userId).update();
    }

    private static String table(String type) {
        return type + "s";
    }

    private static long id(Object v) {
        return ((Number) v).longValue();
    }

    // 백업을 되살리면 지운 값이 돌아와서, 지우기 전에 DB 밖 목록에 남긴다 (ErasureReapplier)
    private void remember(String type, long id) {
        jdbc.sql("select created_at from " + table(type) + " where id = :id").param("id", id).query().listOfRows()
                .forEach(r -> ledger.record(type, id, ErasureLedger.time(r.get("created_at")), now()));
    }

    /** 되살아난 계정 하나를 다시 지운다 (ErasureReapplier). 결제 카드가 남은 대표는 매일 삭제와 같게 PHP 에 맡긴다 */
    void eraseAgain(String type, Map<String, Object> account) {
        if (!type.equals("owner")) {
            erase(type, account);
            return;
        }
        long id = id(account.get("id"));
        if (jdbc.sql("select count(*) from center_subscriptions s join centers c on c.id = s.center_id where c.owner_id = :id and s.billing_key is not null").param("id", id).query(Long.class).single() > 0) {
            throw new IllegalStateException("결제 카드가 남은 대표는 PHP 의 accounts:reapply-erasures 로 지웁니다.");
        }
        eraseOwner(id, account.get("contact"));
    }

    /** erasePersonalInfo — 몇 번을 불러도 같은 결과 */
    void erase(String type, Map<String, Object> account) {
        long id = id(account.get("id"));
        List<Long> remainingMedia = new ArrayList<>();
        remember(type, id);
        // 연락처를 지우기 전에 그 번호의 인증 기록부터 지운다. 같은 번호로 새로 가입하는 중인 인증은 남긴다
        if (account.get("contact") != null) {
            jdbc.sql("delete from contact_verifications where contact = :c and account_type = :t and updated_at < :before")
                    .param("c", account.get("contact")).param("t", type).param("before", now().minusMinutes(VERIFIED_TTL_MINUTES)).update();
        }

        boolean keepContact = account.get("suspended_at") != null || hasPendingReport(type, id);
        Object contact = keepContact ? account.get("contact") : null;
        if (!ERASED_NAME.equals(account.get("name")) || !Objects.equals(contact, account.get("contact"))) {
            jdbc.sql("update " + table(type) + " set name = :n, contact = :c, updated_at = :now where id = :id")
                    .param("n", ERASED_NAME).param("c", contact, java.sql.Types.VARCHAR).param("now", now()).param("id", id).update();
        }
        eraseMedia(type, id, remainingMedia);

        for (String t : List.of("notifications", "notification_settings", "push_tokens", "client_errors")) {
            jdbc.sql("delete from " + t + " where account_type = :t and account_id = :id").param("t", type).param("id", id).update();
        }

        if (type.equals("user")) {
            eraseUserRecords(id, account, keepContact, remainingMedia);
        } else {
            eraseTrainerRecords(id, account, keepContact, remainingMedia);
        }

        // 신고를 처리하기 전인 대화의 메시지는 관리자가 확인할 수 있게 두고 처리한 뒤에 지운다
        long last = 0;
        while (true) {
            List<Long> ids = jdbc.sql("select m.id from messages m where " + written("m") + " and m.id > :last and not exists (select 1 from conversations c where c.id = m.conversation_id"
                    + " and exists (select 1 from conversation_reports r where r.conversation_id = c.id and r.handled_at is null)) order by m.id limit " + CHUNK)
                    .param("type", type).param("id", id).param("last", last).query(Long.class).list();
            if (ids.isEmpty()) {
                break;
            }
            for (Long messageId : ids) {
                last = messageId;
                if (eraseMedia("message", messageId, remainingMedia)) {
                    jdbc.sql("delete from messages where id = :id").param("id", messageId).update();
                }
            }
        }

        // 파일을 지우지 못해도 나머지 개인정보는 위에서 다 지우고, 끝에서 한 번에 알린다
        if (!remainingMedia.isEmpty()) {
            throw new IllegalStateException("저장소에서 지우지 못한 파일이 있습니다. media id: " + remainingMedia);
        }
        long left = jdbc.sql("select count(*) from messages m where " + written("m")).param("type", type).param("id", id).query(Long.class).single();
        if (left == 0) {
            markErased(type, id);
        }
    }

    /** 직접 쓴 메시지 (글, 사진, 파일). 수업 안내 카드는 뺀다. 바인드: type, id */
    private static String written(String m) {
        return m + ".sender_type = :type and " + m + ".sender_id = :id and " + m + ".type not in ('" + String.join("', '", LESSON_NOTICE_TYPES) + "')";
    }

    /** 이 계정이 메시지를 보낸 대화에 상대가 신고하고 관리자가 처리하지 않은 신고가 있는지. 내가 신고한 행은 내 계정 칸(user_id, trainer_id)이 차 있다 */
    public boolean hasPendingReport(String type, long id) {
        return jdbc.sql("select count(*) from messages m where " + written("m") + " and exists (select 1 from conversations c where c.id = m.conversation_id"
                + " and exists (select 1 from conversation_reports r where r.conversation_id = c.id and r.handled_at is null and r." + type + "_id is null))")
                .param("type", type).param("id", id).query(Long.class).single() > 0;
    }

    /**
     * 모델에 올린 파일을 저장소에서 지우고 미디어 행을 지운다. 다 지웠으면 true 다. 지우지 못한 파일은 행을 남겨 다음 날 다시 지운다 (id 는 remaining 에 더한다).
     * PHP 처럼 원본과 경량본의 키를 직접 지운다 (폴더 목록을 부르지 않아 목록 권한이 없어도 된다). 지운 결과(오류)는 저장소가 던진다
     */
    private boolean eraseMedia(String modelType, long modelId, List<Long> remaining) {
        for (Map<String, Object> media : jdbc.sql("select id, file_name, disk, conversions_disk, generated_conversions from media where model_type = :t and model_id = :i order by id")
                .param("t", modelType).param("i", modelId).query().listOfRows()) {
            long mediaId = id(media.get("id"));
            if (deleteFiles(mediaId, String.valueOf(media.get("file_name")), media.get("disk"), media.get("conversions_disk"), media.get("generated_conversions"))) {
                jdbc.sql("delete from media where id = :id").param("id", mediaId).update();
            } else {
                remaining.add(mediaId);
            }
        }
        return jdbc.sql("select count(*) from media where model_type = :t and model_id = :i").param("t", modelType).param("i", modelId).query(Long.class).single() == 0;
    }

    /**
     * 원본({id}/{파일})과 만든 경량본({id}/conversions/{이름}-optimized.webp)을 지운다. 지웠으면 true.
     * 행의 disk(경량본은 conversions_disk, 없으면 disk)가 이 서버의 저장소와 다르면 그 파일은 이 서버가 지울 수 없으니 지우지 않고 false 로 남긴다 (행도 남아 다음 날 다시 본다)
     */
    private boolean deleteFiles(long mediaId, String fileName, Object disk, Object conversionsDisk, Object conversions) {
        boolean hasConversion = conversions != null && conversions.toString().matches("(?s).*\"optimized\"\\s*:\\s*true.*");
        Object conversionDisk = conversionsDisk != null ? conversionsDisk : disk;
        if (!mediaDisk.equals(disk) || (hasConversion && !mediaDisk.equals(conversionDisk))) {
            LOG.error("사진이 다른 저장소({})에 있어 지우지 못함 media={}", mediaDisk, mediaId);
            return false;
        }
        List<String> keys = new ArrayList<>();
        keys.add(mediaId + "/" + fileName);
        if (hasConversion) {
            int dot = fileName.lastIndexOf('.');
            keys.add(mediaId + "/conversions/" + (dot > 0 ? fileName.substring(0, dot) : fileName) + "-optimized.webp");
        }
        try {
            storage.delete(keys);
            return true;
        } catch (RuntimeException e) {
            LOG.error("사진 파일 삭제 실패 media={}", mediaId, SafeLog.scrub(e));
            return false;
        }
    }

    /** User::eraseOwnRecords */
    private void eraseUserRecords(long id, Map<String, Object> account, boolean keepSocial, List<Long> remainingMedia) {
        if (account.get("nickname") != null || account.get("nickname_changed_at") != null) {
            jdbc.sql("update users set nickname = null, nickname_changed_at = null, updated_at = :now where id = :id").param("now", now()).param("id", id).update();
        }
        eraseGrowth(id);
        // 카카오, Apple 연결을 지운다. 정지했거나 신고를 확인 중인 계정은 연락처처럼 남겨 다시 가입하지 못하게 한다
        if (!keepSocial) {
            jdbc.sql("delete from user_social_accounts where user_id = :id").param("id", id).update();
        }

        eraseHealthRecords(id);

        List<Long> centerUserIds = centerUserIdsOf(id);
        if (!centerUserIds.isEmpty()) {
            eraseCenterUserRecords(centerUserIds, remainingMedia);
        }

        // 차단은 센터 명부가 없어도 만들 수 있다
        jdbc.sql("delete from blocks where user_id = :id").param("id", id).update();
        jdbc.sql("delete from trainer_blocks where user_id = :id").param("id", id).update();
    }

    // 탈퇴한 명부도 포함한다. 지점 제공 동의를 철회해 연결이 끊긴 명부(withdrawn_user_id)에 남긴 기록도 지운다
    private List<Long> centerUserIdsOf(long userId) {
        return jdbc.sql("select id from center_users where user_id = :id or withdrawn_user_id = :id").param("id", userId).query(Long.class).list();
    }

    /** 회원의 센터 명부(탈퇴한 명부 포함)에 매달린 기록: 문의(사진 포함), 후기, 수업 의견, 운동 기록, 출석, 요청 설명 */
    private void eraseCenterUserRecords(List<Long> centerUserIds, List<Long> remainingMedia) {
        long last = 0;
        while (true) {
            List<Long> inquiries = jdbc.sql("select id from inquiries where center_user_id in (:ids) and id > :last order by id limit " + CHUNK)
                    .param("ids", centerUserIds).param("last", last).query(Long.class).list();
            if (inquiries.isEmpty()) {
                break;
            }
            for (Long inquiryId : inquiries) {
                last = inquiryId;
                if (eraseMedia("inquiry", inquiryId, remainingMedia)) {
                    jdbc.sql("delete from inquiries where id = :id").param("id", inquiryId).update();
                }
            }
        }
        jdbc.sql("delete from reviews where center_user_id in (:ids)").param("ids", centerUserIds).update();
        jdbc.sql("update lessons set satisfaction_opinion = null, updated_at = :now where center_user_id in (:ids) and satisfaction_opinion is not null").param("now", now()).param("ids", centerUserIds).update();

        jdbc.sql("delete from workout_sets where workout_id in (select id from workouts where center_user_id in (:ids))").param("ids", centerUserIds).update();
        jdbc.sql("delete from workouts where center_user_id in (:ids)").param("ids", centerUserIds).update();

        // 출석은 이름과 입장, 퇴장 시각만 분리해 보관 기간 동안 두고 원본은 지운다
        retention.separate(centerUserIds);

        for (String requests : List.of("pt_bookings", "pt_booking_orders", "consultations")) {
            jdbc.sql("update " + requests + " set description = null, updated_at = :now where center_user_id in (:ids) and description is not null").param("now", now()).param("ids", centerUserIds).update();
        }

        // 상담 결과는 담당자가 회원에 대해 적은 글이라 설명과 같이 지운다
        jdbc.sql("update consultations set result = null, updated_at = :now where center_user_id in (:ids) and result is not null").param("now", now()).param("ids", centerUserIds).update();

        // 예약 변경·취소 요청에 회원이 적은 사유 (회차 복구 사유는 트레이너가 적은 글이다)
        jdbc.sql("update lesson_requests set reason = null where center_user_id in (:ids) and type != 'RESTORE'").param("ids", centerUserIds).update();
    }

    /**
     * PtHealthRecord::deleteAndWithdraw 를 기록마다. 이용권 행을 먼저 잠근 뒤 기록을 다시 읽고 지운다 (동의 API, 파기 작업과 같은 이용권 → 기록 순서)
     */
    private void eraseHealthRecords(long userId) {
        for (Map<String, Object> listed : jdbc.sql("select id, pt_ticket_id from pt_health_records where user_id = :u order by id").param("u", userId).query().listOfRows()) {
            tx.executeWithoutResult(status -> {
                // 첫 문장이 이용권 행 잠금이다. 잠근 뒤 기록이 아직 있는지 다시 본다 (그 사이 파기 작업이나 다른 쪽이 지웠을 수 있다)
                jdbc.sql("select id from pt_tickets where id = :t for update").param("t", listed.get("pt_ticket_id")).query().listOfRows();
                List<Map<String, Object>> still = jdbc.sql("select * from pt_health_records where id = :id").param("id", listed.get("id")).query().listOfRows();
                if (!still.isEmpty()) {
                    health.deleteAndWithdraw(still.get(0));
                }
            });
        }
    }

    /** Trainer::eraseOwnRecords. 프로필이 없으면 PHP 도 오류(null 의 certificates())라 같이 실패한다 */
    private void eraseTrainerRecords(long id, Map<String, Object> account, boolean keepSocial, List<Long> remainingMedia) {
        List<Map<String, Object>> profiles = jdbc.sql("select * from trainer_profiles where trainer_id = :id order by id limit 1").param("id", id).query().listOfRows();
        if (profiles.isEmpty()) {
            throw new IllegalStateException("트레이너 프로필이 없습니다. trainer=" + id);
        }
        Map<String, Object> profile = profiles.get(0);
        long profileId = id(profile.get("id"));
        jdbc.sql("delete from trainer_certificates where trainer_profile_id = :id").param("id", profileId).update();
        eraseMedia("trainer_profile", profileId, remainingMedia);
        if (profile.get("career_started_year") != null || profile.get("specialties") != null || profile.get("introduction") != null || profile.get("one_line_introduction") != null) {
            jdbc.sql("update trainer_profiles set career_started_year = null, specialties = null, introduction = null, one_line_introduction = null, updated_at = :now where id = :id")
                    .param("now", now()).param("id", profileId).update();
        }

        jdbc.sql("update reviews set reply = null, replied_at = null, updated_at = :now where trainer_id = :id and reply is not null").param("now", now()).param("id", id).update();

        // 회차 복구 요청에 트레이너가 적은 사유
        jdbc.sql("update lesson_requests set reason = null where trainer_id = :id and type = 'RESTORE'").param("id", id).update();

        jdbc.sql("delete from blocks where trainer_id = :id").param("id", id).update();
        jdbc.sql("delete from trainer_blocks where trainer_id = :id").param("id", id).update();

        // 카카오, Apple 연결을 지운다. 정지했거나 신고를 확인 중인 계정은 연락처처럼 남겨 다시 가입하지 못하게 한다
        if (!keepSocial) {
            jdbc.sql("delete from trainer_social_accounts where trainer_id = :id").param("id", id).update();
        }

        // 개인별 탈퇴 사유는 복구 기간이 지나면 남기지 않는다
        if (account.get("withdraw_reason") != null) {
            jdbc.sql("update trainers set withdraw_reason = null, updated_at = :now where id = :id").param("now", now()).param("id", id).update();
        }
    }

    /**
     * 지움을 표시하면서 탈퇴 사유는 익명 통계(월, 계정 종류, 사유)로만 남기고 계정에서는 지운다. 두 번 불려도 한 번만 센다.
     * 트레이너는 위에서 사유를 이미 비워서 사유 칸이 빈 글자로 센다 (PHP 도 같은 순서라 같다)
     */
    private void markErased(String type, long id) {
        tx.executeWithoutResult(status -> {
            // 첫 문장이 계정 행 잠금이다
            Map<String, Object> account = jdbc.sql("select personal_info_erased_at, suspended_at, withdraw_reason, date_format(deleted_at, '%Y-%m') as month from " + table(type) + " where id = :id for update")
                    .param("id", id).query().singleRow();
            if (account.get("personal_info_erased_at") != null) {
                return;
            }
            String month = account.get("month") == null ? now().toString().substring(0, 7) : account.get("month").toString();
            String reason = account.get("withdraw_reason") == null ? "" : account.get("withdraw_reason").toString();
            jdbc.sql("insert ignore into withdraw_stats (month, account_type, reason) values (:m, :t, :r)").param("m", month).param("t", type).param("r", reason).update();
            jdbc.sql("update withdraw_stats set `count` = `count` + 1 where month = :m and account_type = :t and reason = :r").param("m", month).param("t", type).param("r", reason).update();
            LocalDateTime now = now();
            // 지우는 사이에 정지가 풀렸으면 남겨 두었던 연락처와 소셜 연결도 지운다 (정지 해제는 지움 표시 전이라 두고 간다)
            boolean suspended = account.get("suspended_at") != null;
            if (!suspended) {
                jdbc.sql("delete from " + type + "_social_accounts where " + type + "_id = :id").param("id", id).update();
            }
            jdbc.sql("update " + table(type) + " set " + (suspended ? "" : "contact = null, ") + "withdraw_reason = null, personal_info_erased_at = :now, updated_at = :now where id = :id").param("now", now).param("id", id).update();
        });
    }
}
