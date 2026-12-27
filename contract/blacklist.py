"""JWT 블랙리스트 양방향 시험. 같은 DB 를 보는 PHP, Spring 에서 한쪽이 만든 토큰을 다른 쪽이 로그아웃, 갱신한 뒤 양쪽 모두 401 인지 본다.
사용: python3 contract/blacklist.py [PHP url] [Spring url]"""
import json, subprocess, sys, urllib.request, urllib.error, time
PHP = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8196"
SP = sys.argv[2] if len(sys.argv) > 2 else "http://127.0.0.1:8082"
S = {"PHP": PHP, "SP": SP}
import os
CENTER_CODE = os.environ.get("CENTER_CODE", "KS482")  # 시더 센터 코드. 대표 로그인에 필요

def call(base, method, path, body=None, token=None):
    req = urllib.request.Request(base + path, method=method, data=json.dumps(body).encode() if body is not None else None)
    req.add_header("Content-Type", "application/json"); req.add_header("Accept", "application/json")
    if token: req.add_header("Authorization", "Bearer " + token)
    try:
        r = urllib.request.urlopen(req); raw = r.read(); code = r.status
    except urllib.error.HTTPError as e:
        raw = e.read(); code = e.code
    try: return code, json.loads(raw)
    except Exception: return code, {}

def login(kind, base):
    if kind == "owner":
        c, j = call(base, "POST", "/api/owner/sign-in", {"email": "owner@naver.com", "password": "owner@naver.com", "code": CENTER_CODE})
    else:
        pre = "/api/trainer" if kind == "trainer" else "/api"
        contact = "01010000005" if kind == "trainer" else "01000000001"
        # 발송 한도(IP 기준)를 피하려고 로컬 시험 DB 에 인증 완료 기록을 직접 넣는다
        acct = "trainer" if kind == "trainer" else "user"
        sql = ("delete from contact_verifications where contact='%s'; insert into contact_verifications (contact, account_type, code, verified_at, expires_at, created_at, updated_at) "
               "values ('%s', '%s', '123456', now(), now() + interval 1 hour, now(), now())") % (contact, contact, acct)
        subprocess.run(["docker", "exec", "prot-c-mysql", "mysql", "-uroot", "-proot", "prot", "-e", sql], capture_output=True)
        c, j = call(base, "POST", pre + "/sign-in", {"contact": contact})
    tok = j.get("token") or j.get("access_token") or (j.get("data") or {}).get("token") or (j.get("data") or {}).get("access_token")
    if not tok: sys.exit(f"{kind} 로그인 실패 {base} {c} keys={list(j)[:6]} {str(j)[:100] if c>=400 else ''}")
    return tok

PRE = {"user": "/api", "trainer": "/api/trainer", "owner": "/api/owner"}
ME = {"user": "/api/users/me", "trainer": "/api/trainer/trainers/me", "owner": "/api/owner/owners/me"}
bad = 0
later = []  # 재발급은 60초 유예가 있어 옛 토큰을 한꺼번에 나중에 다시 본다
def check(label, got, want):
    global bad
    ok = got == want; bad += not ok
    print(("OK   " if ok else "FAIL ") + label, got if not ok else "")

for kind in ("user", "trainer", "owner"):
    for issue in ("PHP", "SP"):
        for act in (("logout",) if kind == "owner" else ("logout", "renew")):  # 대표는 renew-token 이 없다
            for on in ("PHP", "SP"):
                time.sleep(1.1)  # 같은 초에 만든 토큰은 jti 가 같지 않지만 iat 겹침을 피한다
                t = login(kind, S[issue])
                first = call(S[on], "GET", ME[kind], token=t)[0]
                if act == "logout":
                    c, _ = call(S[on], "POST", PRE[kind] + "/logout", token=t)
                else:
                    c, j = call(S[on], "POST", PRE[kind] + "/renew-token", token=t)
                    newt = (j.get("token") or j.get("access_token") or (j.get("data") or {}).get("token") or (j.get("data") or {}).get("access_token"))
                lab = f"{kind} {issue}발급 → {on}에서 {act}"
                check(lab + " (전 200)", first, 200)
                check(lab + f" ({act} 응답 2xx)", c // 100, 2)
                if act == "logout":
                    check(lab + " 뒤 PHP 에서 옛 토큰", call(PHP, "GET", ME[kind], token=t)[0], 401)
                    check(lab + " 뒤 Spring 에서 옛 토큰", call(SP, "GET", ME[kind], token=t)[0], 401)
                else:
                    check(lab + " 직후(유예 60초) PHP 에서 옛 토큰", call(PHP, "GET", ME[kind], token=t)[0], 200)
                    check(lab + " 직후(유예 60초) Spring 에서 옛 토큰", call(SP, "GET", ME[kind], token=t)[0], 200)
                    later.append((lab, kind, t))
                if act == "renew":
                    check(lab + " 새 토큰 PHP", call(PHP, "GET", ME[kind], token=newt)[0], 200)
                    check(lab + " 새 토큰 Spring", call(SP, "GET", ME[kind], token=newt)[0], 200)
print("재발급 유예(60초)가 지나기를 기다립니다"); time.sleep(62)
for lab, kind, t in later:
    check(lab + " 62초 뒤 PHP 에서 옛 토큰", call(PHP, "GET", ME[kind], token=t)[0], 401)
    check(lab + " 62초 뒤 Spring 에서 옛 토큰", call(SP, "GET", ME[kind], token=t)[0], 401)
print("\n불일치", bad)
