#!/usr/bin/env python3
"""쓰기 경로 비교: 같은 요청을 PHP 와 Spring 에 따로 보내고 응답과 DB 변경을 비교한다.
요청마다 기준 DB 를 되돌려 놓고 시작하므로 서로 영향을 주지 않는다 (케이스당 약 3초).
사용: python3 contract/write_compare.py [케이스 이름 일부]  (PHP 8199, Spring 8080, Docker MySQL 3307 이 떠 있어야 한다)
케이스: contract/write-cases.json  {name, method, path, as, json, before(SQL, 선택)}"""
import json, uuid
import os, os, re, subprocess, sys, time, urllib.request, urllib.error, datetime, pathlib

HERE = pathlib.Path(__file__).resolve().parent
PHP, SPRING = os.environ.get("PHP_URL", "http://localhost:8199"), os.environ.get("SPRING_URL", "http://localhost:8080")
DB_CONTAINER = os.environ.get("DB_CONTAINER", "api-springprotcokr-mysql-1")
MYSQL = ["docker", "exec", "-i", DB_CONTAINER, "mysql", "-uroot", "-proot", "prot"]
DUMP = ["docker", "exec", DB_CONTAINER, "mysqldump", "-uroot", "-proot", "--single-transaction", "prot"]
# center_app_usages 는 PHP 가 캐시로 하루 한 번만 쓰므로 DB 를 되돌려도 다시 쓰지 않아 비교에서 뺀다 (읽기 비교에서 확인했다)
SKIP_TABLES = {"center_app_usages", "jwt_blacklists", "migrations", "failed_jobs", "cache", "cache_locks", "sessions"}

# 토큰은 compare.py 의 PHP 코드를 그대로 쓴다 (import 하면 비교가 돌아가므로 앞부분만 실행)
_src = (HERE / "compare.py").read_text()
_g = {"__name__": "x", "__file__": str(HERE / "compare.py")}
exec(_src[:_src.index("TOKENS = make_tokens()")], _g)
TOKENS = _g["make_tokens"]()


def sh(cmd, stdin=None):
    r = subprocess.run(cmd, input=stdin, capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit(f"명령 실패: {' '.join(cmd[:4])}\n{r.stderr[:400]}")
    return r.stdout


def baseline():
    path = HERE / ".baseline.sql"
    if not path.exists():
        path.write_text(sh(DUMP))
    return path.read_text()


def restore(sql):
    sh(MYSQL, sql)


def mask_encrypted(line):
    """Laravel 암호문('eyJ...' base64 JSON)은 매번 다르다. 환경 변수 APP_KEY 가 있으면 풀어서 글자로 비교하고, 없으면 '<ENC>' 로 가린다 (pt_health_records)"""
    def sub(m):
        key = os.environ.get("APP_KEY", "")
        if not key:
            return "'<ENC>'"
        import base64
        try:
            j = json.loads(base64.b64decode(m.group(1)))
            k = base64.b64decode(key[7:]) if key.startswith("base64:") else key.encode()
            r = subprocess.run(["openssl", "enc", "-d", "-aes-256-cbc", "-K", k.hex(), "-iv", base64.b64decode(j["iv"]).hex(), "-a", "-A"], input=j["value"], capture_output=True, text=True)
            return "'<DEC:%s>'" % r.stdout if r.returncode == 0 else "'<ENC?>'"
        except Exception:
            return "'<ENC?>'"
    return re.sub(r"'(eyJ[A-Za-z0-9+/=]{20,})'", sub, line)


def snapshot(now):
    out = sh(DUMP + ["--skip-extended-insert", "--compact", "--no-create-info"] + [f"--ignore-table=prot.{t}" for t in SKIP_TABLES])
    lines = []
    for line in out.splitlines():
        if line.startswith("INSERT INTO"):
            if line.startswith("INSERT INTO `trainers` ") or line.startswith("INSERT INTO `centers` "):
                line = re.sub(r"'[A-HJ-NP-Z2-9]{5}'", "'<CODE5>'", line)  # 트레이너, 센터 코드는 만들 때마다 무작위
            line = re.sub(r"'[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}'", "'<UUID>'", line) if line.startswith("INSERT INTO `center_subscriptions` ") else line
            line = mask_encrypted(line)
            lines.append(re.sub(r"'\$2[aby]\$\d\d\$[./A-Za-z0-9]{53}'", "'<HASH>'", re.sub(r"'[A-Za-z0-9]{32}'", "'<RAND32>'", normalize_times(line, now).replace("'0:0:0:0:0:0:0:1'", "'127.0.0.1'"))))
    return sorted(lines)


def normalize_times(text, now):
    def sub(m):
        try:
            t = datetime.datetime.strptime(m.group(0)[1:-1], "%Y-%m-%d %H:%M:%S")
        except ValueError:
            return m.group(0)
        # datetime 칸은 서울 시각, timestamp 칸은 mysqldump 가 UTC 로 내보낸다
        for h in (0, 3 / 60, 24, 48, 72):   # 3/60 = 인증번호 만료 시각(발송 + 3분). 그 표만 (다른 표의 우연한 시각이 흔들리지 않게)
            if h == 3 / 60 and "contact_verifications" not in text:
                continue
            base = now + datetime.timedelta(hours=h)
            near = min(abs((t - base).total_seconds()), abs((t - base + datetime.timedelta(hours=9)).total_seconds()))   # 서울 시각 칸, 또는 UTC 로 내보낸 timestamp 칸 (+9시간 쪽은 우연히 맞는 시드 행만 가려서 뺌)
            if near < 120:
                return "'<NOW%s>'" % ("" if h == 0 else "+3m" if h < 1 else "+%dh" % h)
        return m.group(0)
    text = re.sub(r"'\d{4}-\d\d-\d\d \d\d:\d\d:\d\d'", sub, text)
    # JSON 칸 안의 시각 (덤프에서는 \"2026-12-28 18:07:41\" 로 보인다)
    return re.sub(r'\\"\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\\"', lambda m: sub(re.match(r".*", "'" + m.group(0)[2:-2] + "'")).replace("'", '\\"') if sub(re.match(r".*", "'" + m.group(0)[2:-2] + "'")).startswith("'<") else m.group(0), text)


CASE_NOW = datetime.datetime.now()


def encrypted(m):
    """{ENC:글자} 는 APP_KEY 로 Laravel 암호화한 값('...' 따옴표 포함)으로 바뀐다. APP_KEY 가 없으면 NULL (pt_health_records 시험 데이터)"""
    key = os.environ.get("APP_KEY", "")
    if not key:
        return "NULL"
    import base64, hashlib, hmac
    k = base64.b64decode(key[7:]) if key.startswith("base64:") else key.encode()
    iv = os.urandom(16)
    r = subprocess.run(["openssl", "enc", "-aes-256-cbc", "-K", k.hex(), "-iv", iv.hex(), "-a", "-A"], input=m.group(1), capture_output=True, text=True)
    value, iv64 = r.stdout, base64.b64encode(iv).decode()
    mac = hmac.new(k, (iv64 + value).encode(), hashlib.sha256).hexdigest()
    return "'" + base64.b64encode(json.dumps({"iv": iv64, "value": value, "mac": mac, "tag": ""}, separators=(",", ":")).encode()).decode() + "'"


def dated(text):
    """{D+1} 은 내일, {D-1} 은 어제 날짜 (Y-m-d). 상대 날짜가 필요한 케이스에 쓴다.
    {T-31m}, {T+3m}, {T-2d}, {T} 는 케이스를 시작한 시각에서 분(m), 시간(h), 일(d)만큼 옮긴 'Y-m-d H:i:s'.
    PHP 와 Spring 실행이 같은 값을 쓰므로 시드한 시각이 DB 비교에서 어긋나지 않는다"""
    def t(m):
        n = int(m.group(1) or 0)
        unit = {"m": "minutes", "h": "hours", "d": "days"}[m.group(2) or "m"]
        return (CASE_NOW + datetime.timedelta(**{unit: n})).strftime("%Y-%m-%d %H:%M:%S")
    text = re.sub(r"\{ENC:([^}]*)\}", encrypted, text)
    text = re.sub(r"\{T([+-]\d+)?([mhd])?\}", t, text)
    return re.sub(r"\{D([+-]\d+)?\}", lambda m: (datetime.date.today() + datetime.timedelta(days=int(m.group(1) or 0))).isoformat(), text)


MODE = os.environ.get("MODE", "json")  # multipart 이면 웹 화면(lib/util/axiosInstance.js, form.js)과 똑같이 보낸다


def form_fields(data, key=None, out=None):
    """lib/util/form.js buildFormData: 중첩은 a[b], 배열은 a[0], null 은 '', 불리언은 '1'/'0', 빈 배열과 빈 객체는 보내지 않는다"""
    out = [] if out is None else out
    if isinstance(data, (dict, list)):
        for k, v in (data.items() if isinstance(data, dict) else enumerate(data)):
            form_fields(v, f"{key}[{k}]" if key is not None else str(k), out)
    else:
        out.append((key, "" if data is None else ("1" if data is True else "0" if data is False else json_scalar(data))))
    return out


def json_scalar(v):
    return str(v) if not isinstance(v, float) or v != int(v) else str(int(v))


def multipart(fields):
    b = "----prot" + uuid.uuid4().hex
    body = b"".join(f'--{b}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode() for k, v in fields) + f"--{b}--\r\n".encode()
    return body, "multipart/form-data; boundary=" + b


def call(base, case):
    case = json.loads(dated(json.dumps(case, ensure_ascii=False)))
    data = json.dumps(case["json"]).encode() if "json" in case else None
    headers = {"Accept": "application/json", "Content-Type": "application/json"}
    method = case["method"]
    if MODE == "multipart" and method in ("POST", "PATCH"):
        # axios 는 GET 이 아닌 요청을 모두 multipart 로 보내고 PATCH 는 POST + _method 로 바꾼다. 본문이 객체가 아닌 케이스(깨진 JSON 시험 등)는 그대로 둔다
        body = case.get("json", {}) if isinstance(case.get("json", {}), dict) else None
        if body is not None:
            fields = form_fields(body)
            if method == "PATCH":
                fields.append(("_method", "patch")); method = "POST"
            data, headers["Content-Type"] = multipart(fields)
    if case.get("as"):
        headers["Authorization"] = "Bearer " + TOKENS[case["as"]]
    headers.update(case.get("headers", {}))
    req = urllib.request.Request(base + case["path"], data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req) as r:
            status, body = r.status, r.read()
    except urllib.error.HTTPError as e:
        status, body = e.code, e.read()
    try:
        return status, json.loads(body)
    except ValueError:
        return status, body.decode(errors="replace")[:200]


DEBUG_KEYS = {"exception", "file", "line", "trace"}  # PHP 디버그 모드 오류 본문


def jwt_shape(token):
    """로그인 토큰은 값이 매번 다르므로 모양(헤더, 클레임 이름과 타입, exp-iat, sub, prv, iss 의 경로)만 비교한다"""
    import base64
    try:
        h, c, _ = token.split(".")
        dec = lambda x: json.loads(base64.urlsafe_b64decode(x + "=" * (-len(x) % 4)))
        head, claims = dec(h), dec(c)
        iss_path = re.sub(r"^https?://[^/]+", "", claims.get("iss", ""))
        return {"header": head, "claims": [(k, type(x).__name__) for k, x in claims.items()], "ttl": claims["exp"] - claims["iat"],
                "nbf_is_iat": claims["nbf"] == claims["iat"], "sub": claims["sub"], "prv": claims["prv"], "iss_path": iss_path,
                "jti_len": len(claims["jti"]), "jti_alnum": claims["jti"].isalnum(), "iat_is_now": abs(claims["iat"] - now_ts()) < 120}
    except Exception:
        return "<not a jwt>"


def now_ts():
    return int(time.time())


def norm_json(v, now, base):
    if isinstance(v, dict):
        if isinstance(v.get("token"), str) and v["token"].count(".") == 2:
            v = {**v, "token": jwt_shape(v["token"])}
        return {k: ("<SEC>" if k == "elapsed_seconds" and isinstance(x, (int, float)) else "<RAND32>" if k == "check_in_code" and isinstance(x, str) and len(x) == 32 else "<CODE5>" if k in ("trainer_code", "code") and isinstance(x, str) and re.fullmatch("[A-HJ-NP-Z2-9]{5}", x) else "<UUID>" if k == "customer_key" and isinstance(x, str) else norm_json(x, now, base)) for k, x in v.items() if k not in DEBUG_KEYS}
    if isinstance(v, list):
        return [norm_json(x, now, base) for x in v]
    if isinstance(v, float) and v == int(v):
        return int(v)
    if isinstance(v, str):
        v = v.replace(base, "<BASE>")
        m = re.fullmatch(r"(\d{4}-\d\d-\d\d) (\d\d:\d\d:\d\d)", v)
        iso = re.fullmatch(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(\.\d+)?Z", v)
        try:
            if m:
                t = datetime.datetime.strptime(v, "%Y-%m-%d %H:%M:%S")
            elif iso:
                t = datetime.datetime.strptime(iso.group(1), "%Y-%m-%dT%H:%M:%S") + datetime.timedelta(hours=9)
            else:
                return v
            for h in (0, 24, 48, 72):
                if abs((t - now - datetime.timedelta(hours=h)).total_seconds()) < 120:
                    return "<NOW%s>" % ("" if h == 0 else "+%dh" % h)
            return v
        except ValueError:
            return v
    return v


def diff(a, b, path=""):
    if type(a) != type(b):
        return [f"{path}: PHP {a!r:.80} / Spring {b!r:.80}"]
    if isinstance(a, dict):
        out = []
        for k in sorted(set(a) | set(b)):
            if k not in a:
                out.append(f"{path}.{k}: PHP 에 없음")
            elif k not in b:
                out.append(f"{path}.{k}: Spring 에 없음")
            else:
                out += diff(a[k], b[k], f"{path}.{k}")
        return out
    if isinstance(a, list):
        if len(a) != len(b):
            return [f"{path}: 길이 PHP {len(a)} / Spring {len(b)}"]
        return [d for i, (x, y) in enumerate(zip(a, b)) for d in diff(x, y, f"{path}[{i}]")]
    return [] if a == b else [f"{path}: PHP {a!r:.80} / Spring {b!r:.80}"]


def run(case, base_sql):
    global CASE_NOW
    CASE_NOW = datetime.datetime.now().replace(microsecond=0)
    results = []
    for name, base in (("php", PHP), ("spring", SPRING)):
        restore(base_sql)
        if case.get("before"):
            sh(MYSQL, dated(case["before"]))
        now = datetime.datetime.now()   # 서버가 느려도(복원에 몇 분) 각자 요청 직전 시각으로 가린다
        status, body = call(base, case)
        time.sleep(0.5)  # PHP 는 응답을 보낸 뒤에 앱 사용 기록을 남긴다
        results.append((status, norm_json(body, now, base), snapshot(now)))
    (sa, ba, da), (sb, bb, db) = results
    problems = []
    if sa != sb:
        problems.append(f"상태 코드 PHP {sa} / Spring {sb}")
    problems += diff(ba, bb)
    for line in sorted(set(da) - set(db)):
        problems.append("DB PHP 에만: " + line[:230])
    for line in sorted(set(db) - set(da)):
        problems.append("DB Spring 에만: " + line[:230])
    return problems


if __name__ == "__main__":
    cases = [c for f in [HERE / "write-cases.json", *sorted(HERE.glob("write-cases-*.json"))] for c in json.loads(f.read_text())]
    only = sys.argv[1] if len(sys.argv) > 1 else ""
    base_sql = baseline()
    bad = 0
    ran = 0
    for case in cases:
        if only not in case["name"]:
            continue
        ran += 1
        problems = run(case, base_sql)
        print(("OK   " if not problems else "FAIL ") + case["name"])
        for p in problems[:8]:
            print("      " + p)
        bad += bool(problems)
    restore(base_sql)
    print(f"{ran - bad}/{ran} 같음")
    sys.exit(1 if bad else 0)
