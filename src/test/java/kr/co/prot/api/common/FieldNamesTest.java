package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** 기대하는 이름은 PHP resources/lang/ko/validation.php 의 attributes 와 같다 */
class FieldNamesTest {

    @Test
    void 이름이_있으면_한국어_이름이고_배열_칸은_번호를_별표로_바꿔_찾는다() {
        assertEquals("수업 확인 기한", FieldNames.of("lesson_confirm_hours"));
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
}
