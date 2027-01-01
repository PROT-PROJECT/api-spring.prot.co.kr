# 국세청 사업자 상태조회 가짜 서버 (127.0.0.1:8299). 사업자번호에 따라 1111111111 계속, 2222222222 휴업, 3333333333 폐업, 4444444444 미등록, 5000000000 HTTP 500 등을 돌려준다.
# 시험: Spring 을 NTS_BASE_URL=http://127.0.0.1:8299/status NTS_SERVICE_KEY=x 로 띄우고, PHP 는 BusinessNumberChecker 의 URL 을 env(NTS_BASE_URL) 로 바꾼 사본으로 같은 값으로 띄운다

import json, http.server
class H(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers.get('content-length', 0))) or b'{}')
        b = (body.get('b_no') or [b.get('b_no') for b in body.get('businesses', [])] or [''])[0]
        def send(code, payload, ctype='application/json'):
            data = payload if isinstance(payload, bytes) else json.dumps(payload).encode()
            self.send_response(code); self.send_header('Content-Type', ctype); self.send_header('Content-Length', str(len(data))); self.end_headers(); self.wfile.write(data)
        table = {'1111111111': '01', '2222222222': '02', '3333333333': '03', '4444444444': '', '9999999999': '77', '1234567890': '01', '5555555555': '01'}
        if b == '5000000000': return send(500, {'msg': 'err'})
        if b == '6000000000': return send(200, {'status_code': 'OK'})
        if b == '7000000000': return send(200, b'not json', 'text/plain')
        if b == '8000000000': return send(200, {'data': [{'b_no': b, 'b_stt_cd': 1}]})
        if b == '8100000000': return send(200, {'data': [{'b_no': b}]})
        if b == '8200000000': return send(401, {'code': -4})
        if self.path.split('?')[0].endswith('/validate'): return send(200, {'status_code': 'OK', 'data': [{'b_no': b, 'valid': '01'}]})
        send(200, {'status_code': 'OK', 'data': [{'b_no': b, 'b_stt': '', 'b_stt_cd': table.get(b, '01')}]})
    def log_message(self, *a): pass
http.server.HTTPServer(('127.0.0.1', 8299), H).serve_forever()
