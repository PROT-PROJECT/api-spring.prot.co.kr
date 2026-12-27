#!/usr/bin/env python3
"""가짜 SENS 문자 서버 (실제 발송 없이 Spring 의 SmsSender 를 시험한다). 받은 요청을 한 줄씩 출력하고 성공으로 답한다.
사용: python3 contract/fake_sens.py 8990   그리고 Spring 을 PROT_SMS_BASE_URL=http://127.0.0.1:8990 PROT_ENVIRONMENT=prod NCP_* 더미 값으로 띄운다.
FAIL=1 환경 변수면 실패로 답한다"""
import hashlib, hmac, base64, json, os, sys
from http.server import BaseHTTPRequestHandler, HTTPServer

ACCESS, SECRET = os.environ.get("NCP_ACCESS_KEY", "ak"), os.environ.get("NCP_SECRET_KEY", "sk")


class H(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        ts = self.headers.get("x-ncp-apigw-timestamp", "")
        expect = base64.b64encode(hmac.new(SECRET.encode(), f"POST {self.path}\n{ts}\n{ACCESS}".encode(), hashlib.sha256).digest()).decode()
        ok = self.headers.get("x-ncp-apigw-signature-v2") == expect and self.headers.get("x-ncp-iam-access-key") == ACCESS
        print(json.dumps({"path": self.path, "signature_ok": ok, "body": json.loads(body)}, ensure_ascii=False), flush=True)
        fail = os.environ.get("FAIL") == "1" or not ok
        self.send_response(500 if fail else 202)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps({"statusName": "fail" if fail else "success"}).encode())

    def log_message(self, *a):
        pass


HTTPServer(("127.0.0.1", int(sys.argv[1])), H).serve_forever()
