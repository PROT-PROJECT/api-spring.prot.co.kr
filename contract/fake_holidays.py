#!/usr/bin/env python3
# 공공데이터포털 특일 정보 가짜 서버 (기본 127.0.0.1:8397, 인자로 포트). holidays:sync 를 PHP 와 Spring 에 같은 응답으로 시험한다.
# 시험: PHP 는 app/Services/HolidaySync.php 의 URL 상수를 http://127.0.0.1:8397/holidays 로 바꾼 사본(저장소에는 넣지 않는다)으로,
#       Spring 은 HOLIDAY_BASE_URL=http://127.0.0.1:8397/holidays 로 띄우고 둘 다 NTS_SERVICE_KEY 는 FAKE_KEY (기본 'fake+key/1=2 3') 로 둔다.
# 장면 고르기: POST /_scenario/<이름> (맞닿은 횟수도 0 으로 되돌린다). GET /_stats 는 {"hits":n,"bad_key":n} 를 돌려준다. 요청마다 한 줄씩 표준 출력에 남긴다 (키는 적지 않는다)
import http.server, json, os, sys, urllib.parse

KEY = os.environ.get("FAKE_KEY", "fake+key/1=2 3")
state = {"scenario": "normal", "hits": 0, "bad_key": 0}
DROP = object()


def head(code="00"):
    return {"header": {"resultCode": code, "resultMsg": "NORMAL SERVICE." if code == "00" else "UNKNOWN_ERROR"}}


def item(date, name, holiday="Y", **extra):
    return {"dateKind": "01", "dateName": name, "isHoliday": holiday, "locdate": date, "seq": 1, **extra}


def ok(items):
    return 200, {"response": {**head(), "body": {"items": ({"item": items} if items else ""), "numOfRows": 100, "pageNo": 1}}}


def scenario(name, year, hit):
    y = int(year)
    d = lambda md: int(f"{y}{md}")
    if name == "normal":
        return ok([item(d("0101"), "1월1일"), item(d("1225"), "기독탄신일"), item(d("0717"), "제헌절", "N")])
    if name == "single":  # 1건이면 배열이 아니라 객체, 내년은 0건(items 가 빈 글자)
        return (200, {"response": {**head(), "body": {"items": {"item": item(d("1225"), "기독탄신일")}}}}) if hit == 1 else ok([])
    if name == "empty":
        return ok([])
    if name == "long":
        return ok([item(d("0603"), "임시공휴일(제9회 전국동시지방선거 투표일)"), item(d("0606"), "현충일")])
    if name == "dup":
        return ok([item(d("1225"), "기독탄신일"), item(d("1225"), "중복이름")])
    if name == "string_date":
        return ok([item(str(d("1225")), "기독탄신일")])
    if name == "null_name":
        return ok([item(d("1225"), None)])
    if name == "no_name":
        return ok([{"isHoliday": "Y", "locdate": d("1225")}])
    if name == "err403":
        return 403, {"OpenAPI_ServiceResponse": {"cmmMsgHeader": {"errMsg": "SERVICE_KEY_IS_NOT_REGISTERED_ERROR", "returnReasonCode": "30"}}}
    if name == "xml":
        return 200, "<OpenAPI_ServiceResponse><cmmMsgHeader><errMsg>SERVICE ERROR</errMsg></cmmMsgHeader></OpenAPI_ServiceResponse>"
    if name == "code99":
        return 200, {"response": head("99")}
    if name == "second_fails":  # 올해는 받고 내년이 실패: 올해 것은 남는다
        return ok([item(d("1225"), "기독탄신일")]) if hit == 1 else (200, {"response": head("99")})
    if name == "http500_ok_body":  # 상태 코드는 보지 않고 결과 코드만 본다
        status, body = ok([item(d("1225"), "기독탄신일")])
        return 500, body
    if name == "bad_date":  # 앞의 날은 등록하고 읽지 못하는 날짜에서 실패
        return ok([item(d("1225"), "기독탄신일"), item("abc", "이상한날")])
    if name == "drop_all":
        return DROP
    if name == "drop_once":  # 처음 한 번만 연결을 끊는다
        return DROP if hit == 1 else ok([item(d("1225"), "기독탄신일")])
    raise KeyError(name)


class H(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        if self.path.startswith("/_scenario/"):
            state.update(scenario=urllib.parse.unquote(self.path.split("/", 2)[2]), hits=0, bad_key=0)
            return self.send(200, {"scenario": state["scenario"]})
        self.send(404, {})

    def do_GET(self):
        url = urllib.parse.urlparse(self.path)
        if url.path == "/_stats":
            return self.send(200, {"hits": state["hits"], "bad_key": state["bad_key"]})
        q = {k: v[0] for k, v in urllib.parse.parse_qs(url.query, keep_blank_values=True).items()}
        state["hits"] += 1
        right = q.get("serviceKey") == KEY and q.get("numOfRows") == "100" and q.get("_type") == "json" and q.get("solYear", "").isdigit() and set(q) == {"serviceKey", "solYear", "numOfRows", "_type"}
        print(f"{state['scenario']} hit={state['hits']} solYear={q.get('solYear')} params_ok={right}", flush=True)
        if not right:
            state["bad_key"] += 1
            return self.send(403, {"OpenAPI_ServiceResponse": {"cmmMsgHeader": {"errMsg": "SERVICE_KEY_IS_NOT_REGISTERED_ERROR", "returnReasonCode": "30"}}})
        out = scenario(state["scenario"], q["solYear"], state["hits"])
        if out is DROP:
            self.close_connection = True
            return self.connection.close()
        self.send(*out)

    def send(self, code, payload):
        data = payload.encode() if isinstance(payload, str) else json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json" if not isinstance(payload, str) else "text/xml")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *a):
        pass


if __name__ == "__main__":
    http.server.ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1]) if len(sys.argv) > 1 else 8397), H).serve_forever()
