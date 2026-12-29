package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 기대하는 이름은 PHP resources/lang/ko/validation.php 의 attributes 와 같다 */
class FieldNamesTest {

    @Test
    void 이름이_있으면_한국어_이름이고_배열_칸은_번호를_별표로_바꿔_찾는다() {
        assertEquals("수업 확인 기한", FieldNames.of("lesson_confirm_hours"));
        assertEquals("레슨 횟수", FieldNames.of("lesson_count"));
        assertEquals("게시 종료일", FieldNames.of("ends_on"));
        assertEquals("발행처", FieldNames.of("certificates.2.issuer"));
        assertEquals("운동", FieldNames.of("exercise_ids.3"));
        assertEquals("무게", FieldNames.of("exercises.0.sets.12.weight"));
        assertEquals("세트", FieldNames.of("routine_exercises.1.routine_sets.0.id"));
    }

    @Test
    void 이름이_없으면_밑줄을_공백으로_바꾼_필드명이다() {
        assertEquals("some new field", FieldNames.of("some_new_field"));
        assertEquals("some new.0.field", FieldNames.of("some_new.0.field"));
    }

    @Test
    void 요청마다_준_이름이_전역_이름보다_먼저다() {
        Rules r = new Rules(Map.of("lesson_confirm_hours", "x"), Map.of("lesson_confirm_hours", "확인 기한"));
        assertEquals("확인 기한", r.name("lesson_confirm_hours"));
        assertEquals("수업 확인 기한", new Rules(Map.of(), Map.of()).name("lesson_confirm_hours"));
    }

    @Test
    void 코드가_적은_이름이_PHP_기본_영어면_한국어_이름으로_바뀐다() {
        Rules r = new Rules(Map.of(), Map.of("asks_existing", "asks existing", "started_on", "휴회 시작일"));
        assertEquals("기존 이용권 적용", r.name("asks_existing"));
        assertEquals("휴회 시작일", r.name("started_on"));
        r.addError("asks_existing", "asks existing", ":attribute(은)는 참 또는 거짓이어야 합니다.");
        r.addError("ended_on", "ended on", ":attribute(은)는 정수여야 합니다.");
        r.addError("started_on", "started on", ":attribute(은)는 날짜여야 합니다.");
        var body = org.junit.jupiter.api.Assertions.assertThrows(ValidationFailedException.class, r::validate).toBody();
        @SuppressWarnings("unchecked")
        Map<String, Object> errors = (Map<String, Object>) body.get("errors");
        assertEquals(List.of("기존 이용권 적용은 참 또는 거짓이어야 합니다."), errors.get("asks_existing"));
        assertEquals(List.of("종료일은 정수여야 합니다."), errors.get("ended_on"));
        assertEquals(List.of("휴회 시작일은 날짜여야 합니다."), errors.get("started_on"));
    }
}
