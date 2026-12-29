package kr.co.prot.api.common;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.RequestPath;

/**
 * 컨트롤러를 고를 때 MVC 가 보는 경로. 구간마다 % 를 풀고 ';' 뒤는 뺀다.
 * getRequestURI() 는 풀기 전 글자라 경로로 역할, 요금, 횟수 제한을 가르는 필터는 이 값으로 비교한다
 */
public final class RequestPaths {

    private RequestPaths() {
    }

    public static String of(HttpServletRequest request) {
        RequestPath parsed = RequestPath.parse(request.getRequestURI(), request.getContextPath());
        StringBuilder path = new StringBuilder();
        for (PathContainer.Element element : parsed.pathWithinApplication().elements()) {
            path.append(element instanceof PathContainer.PathSegment segment ? segment.valueToMatch() : element.value());
        }
        return path.toString();
    }
}
