package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class JosaTest {

    @Test
    void 받침에_맞는_조사로_바꾼다() {
        assertEquals("위도는 숫자여야 합니다.", Josa.resolve("위도(은)는 숫자여야 합니다."));
        assertEquals("경도가 있을 때", Josa.resolve("경도(이)가 있을 때"));
        assertEquals("페이지 크기는", Josa.resolve("페이지 크기(은)는"));
        assertEquals("검색어를 입력", Josa.resolve("검색어(을)를 입력"));
    }

    @Test
    void 영문과_숫자는_발음의_받침으로_본다() {
        assertEquals("is device location은", Josa.resolve("is device location(은)는"));
        assertEquals("page 1은", Josa.resolve("page 1(은)는"));
        assertEquals("page 2는", Josa.resolve("page 2(은)는"));
    }
}
