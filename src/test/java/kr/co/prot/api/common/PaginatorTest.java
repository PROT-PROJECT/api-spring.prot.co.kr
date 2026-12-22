package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PaginatorTest {

    @SuppressWarnings("unchecked")
    private static List<String> labels(Map<String, Object> page) {
        return ((List<Map<String, Object>>) ((Map<String, Object>) page.get("meta")).get("links")).stream().map(l -> (String) l.get("label")).toList();
    }

    @Test
    void 적은_페이지는_모두_보인다() {
        var page = Paginator.of(List.of(1, 2), 6, 1, 2, "http://x/api/centers");
        assertEquals(List.of("&laquo; Previous", "1", "2", "3", "Next &raquo;"), labels(page));
    }

    @Test
    void 페이지가_많으면_앞뒤와_현재_주변만_보인다() {
        // Laravel UrlWindow: 한쪽 3개씩, 14쪽 이상이면 줄임표
        var page = Paginator.of(List.of(1), 200, 10, 10, "http://x/api/centers");
        assertEquals(List.of("&laquo; Previous", "1", "2", "...", "7", "8", "9", "10", "11", "12", "13", "...", "19", "20", "Next &raquo;"), labels(page));
    }

    // 아래 기대값은 Laravel LengthAwarePaginator::linkCollection 의 실제 출력이다 (total/perPage/page)
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "200|10|1|&laquo; Previous 1 2 3 4 5 6 7 8 9 10 ... 19 20 Next &raquo;",
            "200|10|7|&laquo; Previous 1 2 3 4 5 6 7 8 9 10 ... 19 20 Next &raquo;",
            "200|10|8|&laquo; Previous 1 2 ... 5 6 7 8 9 10 11 ... 19 20 Next &raquo;",
            "200|10|14|&laquo; Previous 1 2 ... 11 12 13 14 15 16 17 18 19 20 Next &raquo;",
            "200|10|20|&laquo; Previous 1 2 ... 11 12 13 14 15 16 17 18 19 20 Next &raquo;",
            "130|10|5|&laquo; Previous 1 2 3 4 5 6 7 8 9 10 11 12 13 Next &raquo;",
            "140|10|5|&laquo; Previous 1 2 3 4 5 6 7 8 9 10 ... 13 14 Next &raquo;"})
    void 라라벨_출력과_같다(long total, int perPage, int page, String expected) {
        assertEquals(normalize(expected),
                labels(Paginator.of(List.of(1), total, page, perPage, "http://x/api/centers")));
    }

    // "&laquo; Previous" 와 "Next &raquo;" 는 공백이 들어 있어 따로 처리한다
    private static List<String> normalize(String expected) {
        String middle = expected.replace("&laquo; Previous ", "").replace(" Next &raquo;", "");
        var out = new java.util.ArrayList<String>();
        out.add("&laquo; Previous");
        out.addAll(List.of(middle.split(" ")));
        out.add("Next &raquo;");
        return out;
    }
}
