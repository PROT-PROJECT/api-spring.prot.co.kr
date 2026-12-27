"""프로토콜 수준 비교: 본문 형태, 메서드, CORS, 헤더, 오류 응답 형태를 PHP 와 Spring 에 똑같이 보내 다른 곳을 출력한다.
읽기만 하는 요청 위주(쓰기는 검증에서 막히는 입력만 보낸다). 환경변수는 write_compare 와 같다."""
import http.client, json, os, sys, urllib.parse
import write_compare as w

PHP, SP = urllib.parse.urlparse(w.PHP), urllib.parse.urlparse(w.SPRING)
ADMIN = "Bearer " + w.TOKENS["admin"]
USER = "Bearer " + w.TOKENS["user"]
JSON = {"Accept": "application/json", "Content-Type": "application/json"}
SHOW_HEADERS = ["content-type", "cache-control", "access-control-allow-origin", "access-control-allow-methods", "access-control-allow-headers",
                "access-control-allow-credentials", "access-control-max-age", "access-control-expose-headers", "vary", "allow", "x-content-type-options",
                "x-frame-options", "x-xss-protection", "strict-transport-security", "referrer-policy", "server", "x-powered-by", "www-authenticate", "content-length", "content-language"]


def send(u, method, path, headers=None, body=None):
    c = http.client.HTTPConnection(u.hostname, u.port, timeout=60)
    try:
        c.putrequest(method, path, skip_accept_encoding=True, skip_host=False)
        for k, v in (headers or {}).items():
            c.putheader(k, v)
        if body is not None:
            c.putheader("Content-Length", str(len(body)))
        c.endheaders(body if body is not None else None)
        r = c.getresponse()
        data = r.read()
        return r.status, {k.lower(): v for k, v in r.getheaders()}, data
    except Exception as e:
        return 0, {}, repr(e).encode()
    finally:
        c.close()


def shape(v):
    """본문을 구조만 남겨 비교: 값은 문자열이면 그대로(오류 문구 비교), 숫자·시각은 자리표"""
    return v


def parse(data):
    try:
        return json.loads(data)
    except Exception:
        return data[:120].decode(errors="replace")


def cases():
    big = lambda n: b'{"email":"' + b"a" * n + b'"}'
    deep = lambda n: b"[" * n + b"]" * n
    L = []
    def add(name, method, path, headers=None, body=None):
        L.append((name, method, path, headers, body))
    lg = "/api/admin/login"
    for ct in [None, "application/json", "application/json; charset=utf-8", "text/plain", "application/x-www-form-urlencoded", "multipart/form-data; boundary=x", "application/xml"]:
        h = {"Accept": "application/json"}
        if ct: h["Content-Type"] = ct
        add(f"login 본문 JSON, CT={ct}", "POST", lg, h, b'{"email":"a@b.co","password":"x"}')
        add(f"login 본문 form, CT={ct}", "POST", lg, h, b"email=a%40b.co&password=x")
    for nm, b in [("깨진 JSON", b'{"email":'), ("빈 본문", b""), ("빈 객체", b"{}"), ("배열", b"[]"), ("배열 안 객체", b'[{"email":"a@b.co"}]'), ("숫자", b"5"), ("문자열", b'"x"'),
                  ("null", b"null"), ("true", b"true"), ("값 null", b'{"email":null,"password":null}'), ("유니코드 이스케이프", b'{"email":"\\u0061@b.co","password":"\\ud55c"}'),
                  ("이모지", '{"email":"😀@b.co","password":"😀"}'.encode()), ("BOM", b'\xef\xbb\xbf{"email":"a@b.co","password":"x"}'), ("잘못된 UTF-8", b'{"email":"\xff\xfe","password":"x"}'),
                  ("중첩 깊은 객체 20", b'{"a":' * 20 + b"1" + b"}" * 20), ("중첩 깊은 배열 600", deep(600)), ("중첩 깊은 배열 5000", deep(5000)),
                  ("배열 값", b'{"email":["a"],"password":{"x":1}}'), ("중복 키", b'{"email":"a@b.co","email":"c@d.co","password":"x"}'), ("숫자 값", b'{"email":123,"password":456}'),
                  ("큰 본문 100KB", big(100_000)), ("큰 본문 1MB", big(1_000_000)), ("큰 본문 20MB", big(20_000_000))]:
        add("login " + nm, "POST", lg, JSON, b)
    # 인증 필요한 JSON 쓰기
    add("회원 삭제 ids 문자열", "DELETE", "/api/admin/users", {**JSON, "Authorization": ADMIN}, b'{"ids":"1"}')
    add("회원 삭제 ids 객체", "DELETE", "/api/admin/users", {**JSON, "Authorization": ADMIN}, b'{"ids":{"a":1}}')
    add("회원 삭제 본문 form", "DELETE", "/api/admin/users", {"Accept": "application/json", "Content-Type": "application/x-www-form-urlencoded", "Authorization": ADMIN}, b"ids%5B%5D=999999")
    add("회원 삭제 쿼리로 ids", "DELETE", "/api/admin/users?ids[]=999999", {"Accept": "application/json", "Authorization": ADMIN}, None)
    # 메서드, 경로
    for m in ["GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS", "TRACE"]:
        add(f"{m} 없는 경로", m, "/api/nothing-here", {"Accept": "application/json"}, None)
        add(f"{m} 없는 경로 Accept 없음", m, "/api/nothing-here", {}, None)
        add(f"{m} login", m, lg, {"Accept": "application/json"}, None)
        add(f"{m} 관리자 users(인증)", m, "/api/admin/users", {"Accept": "application/json", "Authorization": ADMIN}, None)
        add(f"{m} 루트", m, "/", {"Accept": "application/json"}, None)
    add("없는 경로 Accept html", "GET", "/api/nothing-here", {"Accept": "text/html"}, None)
    add("인증 경로 Accept html 토큰 없음", "GET", "/api/admin/users", {"Accept": "text/html"}, None)
    add("인증 경로 Accept 없음 토큰 없음", "GET", "/api/admin/users", {}, None)
    add("인증 경로 Accept */*", "GET", "/api/admin/users", {"Accept": "*/*"}, None)
    add("422 Accept html", "POST", lg, {"Accept": "text/html", "Content-Type": "application/json"}, b"{}")
    add("422 Accept 없음", "POST", lg, {"Content-Type": "application/json"}, b"{}")
    add("끝 슬래시", "GET", "/api/admin/users/", {"Accept": "application/json", "Authorization": ADMIN}, None)
    add("대문자 경로", "GET", "/API/admin/users", {"Accept": "application/json", "Authorization": ADMIN}, None)
    add("이중 슬래시", "GET", "//api/admin/users", {"Accept": "application/json", "Authorization": ADMIN}, None)
    add("점 경로", "GET", "/api/admin/../admin/users", {"Accept": "application/json", "Authorization": ADMIN}, None)
    add("퍼센트 인코딩 경로", "GET", "/api/admin/%75sers", {"Accept": "application/json", "Authorization": ADMIN}, None)
    add("세미콜론 경로", "GET", "/api/admin/users;x=1", {"Accept": "application/json", "Authorization": ADMIN}, None)
    add("확장자 붙은 경로", "GET", "/api/admin/users.json", {"Accept": "application/json", "Authorization": ADMIN}, None)
    # CORS
    for origin in ["http://localhost:3000", "https://prot.co.kr", "https://dev.prot.co.kr", "https://evil.example", "null", "capacitor://localhost", "https://localhost"]:
        for path in ["/api/admin/users", lg, "/api/nothing-here"]:
            add(f"프리플라이트 {origin} {path}", "OPTIONS", path, {"Origin": origin, "Access-Control-Request-Method": "POST", "Access-Control-Request-Headers": "authorization,content-type,x-center-id"}, None)
        add(f"GET Origin {origin}", "GET", "/api/admin/users", {"Accept": "application/json", "Origin": origin, "Authorization": ADMIN}, None)
        add(f"401 Origin {origin}", "GET", "/api/admin/users", {"Accept": "application/json", "Origin": origin}, None)
        add(f"422 Origin {origin}", "POST", lg, {**JSON, "Origin": origin}, b"{}")
    add("프리플라이트 PUT/헤더 X-Foo", "OPTIONS", "/api/admin/users", {"Origin": "https://prot.co.kr", "Access-Control-Request-Method": "PUT", "Access-Control-Request-Headers": "x-foo"}, None)
    add("OPTIONS Origin 없음", "OPTIONS", "/api/admin/users", {}, None)
    # Authorization 형식
    for nm, a in [("없음", None), ("Bearer 만", "Bearer"), ("Bearer 빈 토큰", "Bearer "), ("토큰만", ADMIN.split()[1]), ("소문자 bearer", "bearer " + ADMIN.split()[1]), ("대문자 BEARER", "BEARER " + ADMIN.split()[1]),
                  ("토큰 두 개", ADMIN + " " + ADMIN.split()[1]), ("Basic", "Basic YTpi"), ("공백 두 개", "Bearer  " + ADMIN.split()[1]), ("쓰레기 토큰", "Bearer abc.def.ghi"), ("깨진 서명", ADMIN[:-3] + "xyz"),
                  ("다른 역할 토큰", USER), ("Bearer 뒤 null", "Bearer null"), ("긴 토큰", "Bearer " + "a" * 20000)]:
        h = {"Accept": "application/json"}
        if a is not None: h["Authorization"] = a
        add(f"Authorization {nm}", "GET", "/api/admin/users", h, None)
    # 입력 모양
    for nm, q in [("한글 쿼리", "word=%ED%95%9C%EA%B8%80"), ("한글 날것 쿼리", "word=한글"), ("중복 키", "page=1&page=2"), ("중복 키 per_page", "per_page=1&per_page=abc"), ("배열 키", "word[]=1"),
                  ("배열 키 page", "page[]=1"), ("맵 키", "word[a]=1"), ("빈 키", "=1"), ("키만", "word"), ("퍼센트 깨짐", "word=%zz"), ("퍼센트 끝", "word=%"), ("널 문자", "word=a%00b"),
                  ("플러스", "word=a+b"), ("긴 쿼리 10KB", "word=" + "a" * 10000), ("긴 쿼리 100KB", "word=" + "a" * 100000), ("쿼리 변수 많음", "&".join(f"k{i}=1" for i in range(3000))),
                  ("이모지 쿼리", "word=%F0%9F%98%80"), ("잘못된 UTF-8 쿼리", "word=%FF%FE"), ("세미콜론 구분", "word=1;page=2")]:
        add(f"쿼리 {nm}", "GET", "/api/admin/users?" + q, {"Accept": "application/json", "Authorization": ADMIN}, None)
    add("긴 URL 8KB", "GET", "/api/admin/users?x=" + "a" * 8000, {"Accept": "application/json", "Authorization": ADMIN}, None)
    add("긴 URL 70KB", "GET", "/api/admin/users?x=" + "a" * 70000, {"Accept": "application/json", "Authorization": ADMIN}, None)
    add("긴 경로 5000", "GET", "/api/" + "a" * 5000, {"Accept": "application/json"}, None)
    add("긴 숫자 경로", "GET", "/api/admin/users/" + "9" * 40, {"Accept": "application/json", "Authorization": ADMIN}, None)
    add("한글 경로", "GET", "/api/%ED%95%9C%EA%B8%80", {"Accept": "application/json"}, None)
    add("큰 헤더 20KB", "GET", "/api/admin/users", {"Accept": "application/json", "Authorization": ADMIN, "X-Big": "a" * 20000}, None)
    add("Accept-Encoding gzip", "GET", "/api/admin/users", {"Accept": "application/json", "Authorization": ADMIN, "Accept-Encoding": "gzip"}, None)
    add("Range", "GET", "/api/admin/users", {"Accept": "application/json", "Authorization": ADMIN, "Range": "bytes=0-5"}, None)
    add("If-None-Match", "GET", "/api/admin/users", {"Accept": "application/json", "Authorization": ADMIN, "If-None-Match": "*"}, None)
    add("X-HTTP-Method-Override", "POST", "/api/admin/users", {"Accept": "application/json", "Authorization": ADMIN, "X-HTTP-Method-Override": "DELETE", "Content-Type": "application/json"}, b'{"ids":[999999]}')
    add("_method 필드", "POST", "/api/admin/users", {"Accept": "application/json", "Authorization": ADMIN, "Content-Type": "application/json"}, b'{"_method":"DELETE","ids":[999999]}')
    return L


def hdr_view(h):
    return {k: h.get(k) for k in SHOW_HEADERS if k in h}


def main():
    flt = sys.argv[1] if len(sys.argv) > 1 else ""
    out = []
    for name, m, path, h, b in cases():
        if flt not in name:
            continue
        h = dict(h or {})
        a = send(PHP, m, path, h, b)
        s = send(SP, m, path, h, b)
        ha, hs = hdr_view(a[1]), hdr_view(s[1])
        ba, bs = (parse(a[2]) if m != "HEAD" else ""), (parse(s[2]) if m != "HEAD" else "")
        # 서버 주소와 목록 시각, 사용자 목록 안의 시각 같은 값은 비교에서 뺀다
        norm = lambda v: json.loads(json.dumps(v, ensure_ascii=False).replace(w.PHP, "BASE").replace(w.SPRING, "BASE"))
        ba, bs = norm(ba), norm(bs)
        out.append(dict(name=name, method=m, path=path[:80], php=[a[0], ha, ba], spring=[s[0], hs, bs]))
        flag = []
        if a[0] != s[0]: flag.append("상태")
        if ba != bs: flag.append("본문")
        keys = sorted(set(ha) | set(hs))
        hd = [k for k in keys if ha.get(k) != hs.get(k) and k not in ("content-length", "vary") ]
        if hd: flag.append("헤더:" + ",".join(hd))
        print(("차이 " if flag else "같음 ") + name + (f" [{m} {path[:60]}]" if flag else "") + ("  → " + " ".join(flag) if flag else ""), flush=True)
    json.dump(out, open(os.environ.get("EDGE_OUT", "/tmp/b-edge.json"), "w"), ensure_ascii=False, indent=1, default=str)
    n = sum(1 for o in out if o["php"][0] != o["spring"][0] or o["php"][2] != o["spring"][2])
    print(f"전체 {len(out)}건, 상태 또는 본문이 다른 것 {n}건")


main()
