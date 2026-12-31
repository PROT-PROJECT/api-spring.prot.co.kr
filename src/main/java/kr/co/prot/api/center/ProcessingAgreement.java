package kr.co.prot.api.center;

import org.springframework.jdbc.core.simple.JdbcClient;

/** 처리위탁 합의 전에는 새 지점에 회원을 등록하지 않는다. 이미 있는 지점은 processing_agreement_required 가 0 이라 그대로다 (PHP Center::canRegisterMembers) */
public final class ProcessingAgreement {

    public static final String MESSAGE = "개인정보 처리위탁 합의가 끝나기 전이라 회원을 등록할 수 없어요. 프로티 고객센터에 문의해 주세요.";
    public static final String MEMBER_MESSAGE = "아직 회원 등록을 받지 않는 헬스장이에요. 헬스장에 문의해 주세요.";

    private ProcessingAgreement() {
    }

    public static boolean blocks(JdbcClient jdbc, long centerId) {
        return jdbc.sql("select count(*) from centers where id = :id and processing_agreement_required = 1 and processing_agreed_at is null")
                .param("id", centerId).query(Long.class).single() > 0;
    }
}
