#!/usr/bin/env python3
"""쓰기 경로 비교: 같은 요청을 PHP 와 Spring 에 따로 보내고 응답과 DB 변경을 비교한다.
요청마다 기준 DB 를 되돌려 놓고 시작하므로 서로 영향을 주지 않는다 (케이스당 약 3초).
사용: python3 contract/write_compare.py [케이스 이름 일부]  (PHP 8199, Spring 8080, Docker MySQL 3307 이 떠 있어야 한다)
케이스: contract/write-cases.json  {name, method, path, as, json, before(SQL, 선택)}
선택 항목: fresh(PHP 캐시 폴더 PHP_CACHE_DIR 를 비우고 시작), pre/post(본 요청 앞뒤에 보낼 요청들. {method,path,json,as,headers,times,mail,sleep}; mail 이면 FAKE_SMTP_OUT 에 도착한 메일의
  6자리 인증번호를 {MAILCODE}(마지막), {MAILCODE0}(첫째) 로 쓴다. post 응답은 본문에 함께 담겨 비교된다), mail_check(본 요청이 보낸 메일을 DB 줄처럼 비교), {RAND}/{RANDIP}(케이스를 돌릴 때마다 바뀌는 글자, IP)"""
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


# 사진 파일 비교: MEDIA_ROOT(PHP 의 public 디스크이자 Spring 의 사진 폴더)가 있으면 요청마다 처음 상태로 되돌리고 요청이 만든, 지운 파일을 비교한다
MEDIA_ROOT = pathlib.Path(os.environ["MEDIA_ROOT"]) if os.environ.get("MEDIA_ROOT") else None
MEDIA_BASELINE = HERE / ".baseline-media"
MEDIA_NAME = re.compile(r"^(\d+/(?:conversions/)?)[A-Za-z0-9]{40}(-optimized\.webp|\.[A-Za-z0-9]+)?$")


def media_key(rel):
    m = MEDIA_NAME.match(rel)
    return m.group(1) + "<RAND40>" + (m.group(2) or "") if m else rel


def media_restore():
    if MEDIA_ROOT is None:
        return
    root_note = MEDIA_BASELINE.with_name(MEDIA_BASELINE.name + ".root")
    if MEDIA_BASELINE.exists():
        # 기준 사본은 처음 쓴 MEDIA_ROOT 의 것이다. 다른 폴더로 돌리면 그 폴더의 사진이 사본으로 덮이므로 멈춘다
        if not root_note.exists() or root_note.read_text().strip() != str(MEDIA_ROOT):
            sys.exit(f"MEDIA_ROOT 가 기준 사본({MEDIA_BASELINE.name})을 만들 때와 다릅니다. 사본을 지우고(rm -r) 다시 시작하세요.")
    else:
        sh(["rsync", "-a", str(MEDIA_ROOT) + "/", str(MEDIA_BASELINE) + "/"])
        root_note.write_text(str(MEDIA_ROOT))
    sh(["rsync", "-a", "--delete", str(MEDIA_BASELINE) + "/", str(MEDIA_ROOT) + "/"])


def webp_size(data):
    """RIFF 머리의 가로, 세로 (VP8, VP8L, VP8X)"""
    kind = data[12:16]
    if kind == b"VP8 ":
        return (int.from_bytes(data[26:28], "little") & 0x3FFF, int.from_bytes(data[28:30], "little") & 0x3FFF)
    if kind == b"VP8L":
        bits = int.from_bytes(data[21:25], "little")
        return ((bits & 0x3FFF) + 1, ((bits >> 14) & 0x3FFF) + 1)
    if kind == b"VP8X":
        return (1 + int.from_bytes(data[24:27], "little"), 1 + int.from_bytes(data[27:30], "little"))
    return None


def webp_colors(path):
    """MEDIA_COLORS=1 이면 네 귀퉁이 칸 가운데의 색 이름 (dwebp 가 있어야 한다). 사진을 돌린 방향이 PHP 와 같은지 본다"""
    if not os.environ.get("MEDIA_COLORS"):
        return ""
    ppm = subprocess.run(["dwebp", "-ppm", "-o", "-", str(path)], capture_output=True).stdout
    head = ppm.split(b"\n", 3)
    w, h = map(int, head[1].split())
    px = head[3]
    def name(x, y):
        i = (y * w + x) * 3
        r, g, bl = px[i], px[i + 1], px[i + 2]
        return {(1, 0, 0): "red", (0, 1, 0): "green", (0, 0, 1): "blue", (1, 1, 0): "yellow"}.get((r > 128, g > 128, bl > 128), "?%d,%d,%d" % (r, g, bl))
    return " [TL=%s TR=%s BL=%s BR=%s]" % (name(w // 4, h // 4), name(3 * w // 4, h // 4), name(w // 4, 3 * h // 4), name(3 * w // 4, 3 * h // 4))


def media_list():
    out = {}
    if MEDIA_ROOT is None:
        return out
    for f in MEDIA_ROOT.rglob("*"):
        if f.is_file() and f.name != ".gitignore":
            rel = str(f.relative_to(MEDIA_ROOT))
            m = MEDIA_NAME.match(rel)
            if not m:
                continue   # 시드 파일 같은 이름은 지운 것만 본다 (아래에서 이름 그대로)
            data = f.read_bytes()
            key = m.group(1) + "<RAND40>" + (m.group(2) or "")
            out[key] = ("webp %sx%s%s" % (*webp_size(data), webp_colors(f))) if rel.endswith(".webp") and webp_size(data) else "%d bytes" % len(data)
    return out


def media_all():
    return {str(f.relative_to(MEDIA_ROOT)) for f in MEDIA_ROOT.rglob("*") if f.is_file() and f.name != ".gitignore"} if MEDIA_ROOT else set()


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
            if line.startswith("INSERT INTO `contact_verifications` "):
                line = re.sub(r"'[0-9a-f]{64}'", "'<TOKEN_HASH>'", line)  # 확인할 때마다 새로 만드는 값의 해시
            if line.startswith("INSERT INTO `media` "):
                line = re.sub(r"'[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}'", "'<UUID>'", line)
                line = re.sub(r"'[A-Za-z0-9]{40}(\.[A-Za-z0-9]+)?'", lambda m: "'<RAND40>%s'" % (m.group(1) or ""), line)
            lines.append(re.sub(r"'\$2[aby]\$\d\d\$[./A-Za-z0-9]{53}'", "'<HASH>'", re.sub(r"'[A-Za-z0-9]{32}'", "'<RAND32>'", normalize_times(line, now).replace("'0:0:0:0:0:0:0:1'", "'127.0.0.1'"))))
    return sorted(lines)


def normalize_times(text, now):
    def sub(m):
        try:
            t = datetime.datetime.strptime(m.group(0)[1:-1], "%Y-%m-%d %H:%M:%S")
        except ValueError:
            return m.group(0)
        # datetime 칸은 서울 시각, timestamp 칸은 mysqldump 가 UTC 로 내보낸다
        # 168 = 트레이너 초대 만료 (7일)
        for h in (0, 3 / 60, 24, 48, 72, 168):   # 3/60 = 인증번호 만료 시각(발송 + 3분). 그 표만 (다른 표의 우연한 시각이 흔들리지 않게)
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


def multipart(fields, files=()):
    b = "----prot" + uuid.uuid4().hex
    body = b"".join(f'--{b}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode() for k, v in fields)
    for f in files:
        name = f.get("name") or pathlib.Path(f.get("path", "x")).name
        if "repeat" in f:
            data = f["repeat"].encode() * f["times"]
        else:
            data = (HERE / "fixtures" / f["path"]).read_bytes()
        body += f'--{b}\r\nContent-Disposition: form-data; name="{f["field"]}"; filename="{name}"\r\nContent-Type: {f.get("type", "application/octet-stream")}\r\n\r\n'.encode() + data + b"\r\n"
    return body + f"--{b}--\r\n".encode(), "multipart/form-data; boundary=" + b


MAIL_OUT = os.environ.get("FAKE_SMTP_OUT")   # contract/fake_smtp.py 의 출력 파일. 있으면 pre 단계의 mail 로 인증번호를 받을 수 있다
PHP_CACHE_DIR = os.environ.get("PHP_CACHE_DIR")   # fresh 케이스는 PHP 요청 전에 이 폴더(file 캐시)를 비운다 (횟수 제한과 인증번호가 케이스끼리 이어지지 않게)


class MailMissing(Exception):
    pass


def mail_lines():
    try:
        return pathlib.Path(MAIL_OUT).read_text().splitlines() if MAIL_OUT else []
    except FileNotFoundError:
        return []


def wait_mail(before, secs=6):
    """before 줄 이후에 새로 온 메일 줄들 (온 게 없으면 secs 초까지 기다린다)"""
    for _ in range(secs * 10):
        lines = mail_lines()
        if len(lines) > before:
            time.sleep(0.3)
            return [json.loads(l) for l in mail_lines()[before:]]
        time.sleep(0.1)
    return []


def call(base, case):
    """pre 단계(요청, mail 이면 도착한 메일의 인증번호를 {MAILCODE}, 첫 것은 {MAILCODE0} 으로)를 먼저 보내고, 본 요청을 보낸다. post 단계가 있으면 응답에 함께 담는다"""
    codes = []
    def fill(c):
        text = json.dumps(c, ensure_ascii=False)
        for i, code in enumerate(codes):
            text = text.replace("{MAILCODE%d}" % i, code)
        return json.loads(text.replace("{MAILCODE}", codes[-1] if codes else "000000"))
    for n, step in enumerate(case.get("pre", [])):
        if "sleep" in step:
            time.sleep(step["sleep"])
            continue
        before = len(mail_lines())
        for _ in range(step.get("times", 1)):
            send(base, fill(step))
        if step.get("mail"):
            got = wait_mail(before)
            m = re.search(r"\d{6}", got[-1]["body"]) if got else None
            if not m:
                raise MailMissing("pre %d단계 %s" % (n + 1, step.get("path", "")))   # 메일이 안 오면 가짜 번호로 넘어가지 않고 실패로 본다 (둘 다 발송 못 해도 같게 보이는 것을 막는다)
            codes.append(m.group(0))
    main = send(base, fill(case))
    if case.get("post"):
        return main[0], {"main": main[1], "post": [send(base, fill(st)) for st in case["post"]]}
    return main


def send(base, case):
    case = json.loads(dated(json.dumps(case, ensure_ascii=False)))
    data = json.dumps(case["json"]).encode() if "json" in case else None
    headers = {"Accept": "application/json", "Content-Type": "application/json"}
    method = case["method"]
    if MODE == "multipart" and method in ("POST", "PATCH", "PUT"):
        # axios 는 GET 이 아닌 요청을 모두 multipart 로 보내고 PATCH 는 POST + _method 로 바꾼다. 본문이 객체가 아닌 케이스(깨진 JSON 시험 등)는 그대로 둔다
        body = case.get("json", {}) if isinstance(case.get("json", {}), dict) else None
        if body is not None:
            fields = form_fields(body)
            if method == "PATCH":
                fields.append(("_method", "patch")); method = "POST"
            data, headers["Content-Type"] = multipart(fields)
    if case.get("files"):
        # 파일이 있는 케이스는 늘 multipart 다 (글 필드는 form 방식으로 펴고, PATCH 는 POST + _method)
        fields = form_fields(case.get("json", {}))
        if method in ("PATCH", "PUT"):
            fields.append(("_method", method.lower())); method = "POST"
        data, headers["Content-Type"] = multipart(fields, case["files"])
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


# 올린 사진 주소의 무작위 저장 이름 ({id}/{40자}.ext, {id}/conversions/{40자}-optimized.webp)
RAND40_URL = re.compile(r"(/\d+/(?:conversions/)?)[A-Za-z0-9]{40}(-optimized\.webp|\.[A-Za-z0-9]+)?$")


def norm_json(v, now, base):
    if isinstance(v, dict):
        if isinstance(v.get("token"), str) and v["token"].count(".") == 2:
            v = {**v, "token": jwt_shape(v["token"])}
        return {k: ("<SEC>" if k == "elapsed_seconds" and isinstance(x, (int, float)) else "<RAND32>" if k == "check_in_code" and isinstance(x, str) and len(x) == 32 else "<TOKEN>" if k == "verification_token" and isinstance(x, str) else "<CODE5>" if k in ("trainer_code", "code") and isinstance(x, str) and re.fullmatch("[A-HJ-NP-Z2-9]{5}", x) else "<UUID>" if k == "customer_key" and isinstance(x, str) else norm_json(x, now, base)) for k, x in v.items() if k not in DEBUG_KEYS}
    if isinstance(v, list):
        return [norm_json(x, now, base) for x in v]
    if isinstance(v, float) and v == int(v):
        return int(v)
    if isinstance(v, str):
        v = v.replace(base, "<BASE>")
        v = RAND40_URL.sub(lambda m: m.group(1) + "<RAND40>" + (m.group(2) or ""), v)
        m = re.fullmatch(r"(\d{4}-\d\d-\d\d) (\d\d:\d\d:\d\d)", v)
        iso = re.fullmatch(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(\.\d+)?Z", v)
        try:
            if m:
                t = datetime.datetime.strptime(v, "%Y-%m-%d %H:%M:%S")
            elif iso:
                t = datetime.datetime.strptime(iso.group(1), "%Y-%m-%dT%H:%M:%S") + datetime.timedelta(hours=9)
            else:
                return v
            for h in (0, 24, 48, 72, 168):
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


def needs_env(case):
    """fresh, mail_check, 메일을 받는 pre 단계가 있는 케이스는 가짜 SMTP 출력(FAKE_SMTP_OUT)과 PHP 캐시 폴더(PHP_CACHE_DIR)가 있어야 같은 조건으로 비교된다. 없으면 건너뛴다"""
    mail = case.get("mail_check") or any(st.get("mail") for st in case.get("pre", []))
    return (mail and not MAIL_OUT) or (case.get("fresh") and not PHP_CACHE_DIR)


def run(case, base_sql):
    global CASE_NOW
    CASE_NOW = datetime.datetime.now().replace(microsecond=0)
    # {RAND} 는 8자리 무작위 글자, {RANDIP} 는 10.x.y.z (Spring 의 IP 별 횟수 제한). 케이스를 돌릴 때마다 바뀌고 PHP 와 Spring 이 같은 값을 쓴다
    rnd = uuid.uuid4().hex[:8]
    case = json.loads(json.dumps(case, ensure_ascii=False).replace("{RAND}", rnd).replace("{RANDIP}", "10.%d.%d.%d" % tuple(int(rnd[i:i + 2], 16) for i in (0, 2, 4))))
    results = []
    for name, base in (("php", PHP), ("spring", SPRING)):
        restore(base_sql)
        if case.get("fresh") and PHP_CACHE_DIR and base == PHP:
            for f in pathlib.Path(PHP_CACHE_DIR).glob("*"):
                if f.name != ".gitignore":
                    subprocess.run(["rm", "-rf", str(f)])
        media_restore()
        if case.get("before"):
            sh(MYSQL, dated(case["before"]))
        files_before, all_before = media_list(), media_all()
        now = datetime.datetime.now()   # 서버가 느려도(복원에 몇 분) 각자 요청 직전 시각으로 가린다
        mails_before = len(mail_lines())
        try:
            status, body = call(base, case)
        except MailMissing as e:
            return [f"{name} 쪽에서 인증번호 메일이 오지 않음 ({e})"]
        time.sleep(0.5)  # PHP 는 응답을 보낸 뒤에 앱 사용 기록을 남긴다
        files_after, all_after = media_list(), media_all()
        made = sorted(f"{k} {v}" for k, v in files_after.items() if files_before.get(k) != v)
        gone = sorted(all_before - all_after)
        snap = snapshot(now) + ["FILE+ " + x for x in made] + ["FILE- " + media_key(x) for x in gone]
        if case.get("mail_check"):   # 본 요청이 낳은 메일 (받는 사람, 제목, 본문의 6자리 숫자는 가림)을 DB 줄처럼 비교한다. pre 단계가 보낸 메일은 뺀다
            n_pre = sum(1 for st in case.get("pre", []) if st.get("mail"))
            time.sleep(1.5)
            snap = sorted(snap + ["MAIL to=%s subject=%s type=%s body=%s" % (m["to"], m["subject"], m["content_type"], re.sub(r"\d{6}", "<CODE6>", m["body"])) for m in [json.loads(l) for l in mail_lines()[mails_before:]][n_pre:]])
        results.append((status, norm_json(body, now, base), snap))
    if os.environ.get("SHOW_FILES"):
        for who, r in zip(("PHP", "Spring"), results):
            print("   ", who, [x for x in r[2] if x.startswith("FILE")])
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
        if needs_env(case):
            print("SKIP " + case["name"] + " (FAKE_SMTP_OUT, PHP_CACHE_DIR 필요)")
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
