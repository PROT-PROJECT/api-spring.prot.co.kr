package kr.co.prot.api.common;

import java.util.List;

/** Laravel $request->boolean (PHP FILTER_VALIDATE_BOOLEAN): 1, true, on, yes 를 대소문자 구분 없이 참으로 본다. 숫자 1.0 도 "1" 이 되어 참, 배열 등은 거짓 */
public final class LaravelBool {

    private LaravelBool() {
    }

    public static boolean of(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof Number n) {
            return n.doubleValue() == 1.0;
        }
        return v instanceof String s && List.of("1", "true", "on", "yes").contains(s.trim().toLowerCase());
    }
}
