#!/bin/sh
# 운영 Spring 을 띄우기 전에 환경 변수가 빠지지 않았는지 본다. 값은 출력하지 않고 설정 여부만 말한다.
# 사용: 서버에서 Spring 과 같은 환경으로 `sh deploy/preflight.sh` (환경 변수를 불러온 셸에서)
need="PROT_ENVIRONMENT MAIL_HOST MAIL_USERNAME MAIL_PASSWORD MAIL_FROM_ADDRESS APP_NAME JWT_SECRET SPRING_DATASOURCE_URL SPRING_DATASOURCE_USERNAME SPRING_DATASOURCE_PASSWORD FIREBASE_CREDENTIALS REVERB_APP_ID REVERB_APP_KEY REVERB_APP_SECRET REVERB_HOST REVERB_PORT REVERB_SCHEME APP_CLIENT_URL TOSS_BILLING_SECRET_KEY NTS_SERVICE_KEY AWS_BUCKET PROT_MEDIA_BASE_URL"
bad=0
# 문자 업체: SMS_PROVIDER=solapi 면 SOLAPI_*, 아니면 네이버 SENS 의 NCP_*
if [ "${SMS_PROVIDER-}" = "solapi" ]; then need="$need SOLAPI_API_KEY SOLAPI_API_SECRET SOLAPI_FROM"; else need="$need NCP_ACCESS_KEY NCP_SECRET_KEY NCP_SENS_SERVICE_ID NCP_SENS_FROM"; fi
# 시간대: JAVA_OPTS 의 -Duser.timezone 이 없어도 ProtApiApplication.main 이 JVM 시간대를 서울로 고정한다 (시작 로그 "JVM 기본 시간대를 Asia/Seoul 로 고정함"). 확인할 환경 변수는 없다
# 선택 항목: 비어 있으면 해당 소셜 로그인은 모두 거절한다 (닫힘). KAKAO_API_BASE, KAKAO_AUTH_BASE, APPLE_AUTH_BASE, APPLE_KEYS_URL 은 시험용이라 보지 않는다
for v in KAKAO_APP_ID KAKAO_REST_API_KEY KAKAO_CLIENT_SECRET KAKAO_REDIRECT_URIS APPLE_CLIENT_ID APPLE_TEAM_ID APPLE_KEY_ID APPLE_PRIVATE_KEY APPLE_REDIRECT_URIS; do
  eval "val=\${$v-}"
  if [ -z "$val" ]; then echo "선택  $v 없음 (해당 소셜 로그인 꺼짐)"; else echo "있음  $v"; fi
done
# 카카오 연결 끊기(탈퇴, 연결 해제)용 어드민 키. 없으면 그 호출만 건너뛴다 (로그인은 그대로)
eval "val=\${KAKAO_ADMIN_KEY-}"
if [ -z "$val" ]; then echo "선택  KAKAO_ADMIN_KEY 없음 (카카오 연결 끊기 건너뜀)"; else echo "있음  KAKAO_ADMIN_KEY"; fi
# SOCIAL_TOKEN_KEY(base64 32바이트): Apple 탈퇴 때 토큰 철회(스토어 심사 요건)에 쓴다. 없거나 길이가 틀려도 로그인은 되고 토큰 저장과 철회만 조용히 빠진다(로그에도 안 남는다). Apple 을 쓰면 필수
eval "val=\${SOCIAL_TOKEN_KEY-}"
if [ -z "$val" ]; then
  if [ -n "${APPLE_CLIENT_ID-}" ]; then echo "경고  SOCIAL_TOKEN_KEY 없음: Apple 로그인은 되지만 탈퇴 때 Apple 토큰 철회가 빠진다"; bad=1; else echo "선택  SOCIAL_TOKEN_KEY 없음 (Apple 로그인을 쓰지 않으면 괜찮다)"; fi
elif [ "$(printf %s "$val" | base64 -d 2>/dev/null | wc -c | tr -d ' ')" != 32 ]; then echo "경고  SOCIAL_TOKEN_KEY 가 base64 32바이트가 아니다 (없는 것과 같다)"; bad=1
else echo "있음  SOCIAL_TOKEN_KEY"; fi
# 정기 작업 스위치: 기본은 꺼짐(정기 작업은 PHP 크론이 돈다). 켜면 PHP 크론이 옮긴 19개를 끈 뒤여야 한다 (deploy/YOUR-TODO.md 5장)
case "${PROT_SCHEDULER_ENABLED-}" in
  true|TRUE|True) echo "경고  PROT_SCHEDULER_ENABLED 켜짐: PHP 크론이 옮긴 작업을 끄지 않았으면 알림이 두 번 간다" ;;
  *) echo "있음  PROT_SCHEDULER_ENABLED 꺼짐 (정기 작업은 PHP 크론)" ;;
esac
# 사진 저장소(PROT_MEDIA_STORAGE 를 비우면 prod 는 s3). 키와 리전은 서버의 IAM 역할로 받을 수도 있어 선택이다. cwebp 가 없으면 경량본 없이 원본만 나간다
for v in AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_DEFAULT_REGION AWS_ENDPOINT; do
  eval "val=\${$v-}"
  if [ -z "$val" ]; then echo "선택  $v 없음 (IAM 역할이나 기본 AWS 주소를 쓰는 경우만 괜찮다)"; else echo "있음  $v"; fi
done
if [ -n "${PROT_MEDIA_STORAGE-}" ] && [ "${PROT_MEDIA_STORAGE-}" != "s3" ]; then echo "경고  PROT_MEDIA_STORAGE=$PROT_MEDIA_STORAGE (운영은 s3 여야 PHP 와 같은 사진을 본다)"; bad=1; fi
[ -n "${ERASURE_BUCKET-}" ] || echo "경고  ERASURE_BUCKET 없음: 지운 계정 목록이 서버 폴더에만 남아 서버 디스크를 되돌리면 함께 사라진다"
command -v "${PROT_MEDIA_CWEBP:-cwebp}" >/dev/null 2>&1 || echo "경고  cwebp(libwebp-tools) 없음: 경량본 없이 원본만 나간다"
# PT 건강정보(암호화 칸)를 읽고 쓰는 키. PHP 서버의 APP_KEY 와 같은 값이어야 한다. 없으면 그 4개 라우트는 501 로 PHP 에 넘긴다
eval "val=\${APP_KEY-}"
if [ -z "$val" ]; then echo "선택  APP_KEY 없음 (PT 건강정보 라우트는 PHP 로 넘김)"; else echo "있음  APP_KEY"; fi
for v in $need; do
  eval "val=\${$v-}"
  if [ -z "$val" ]; then echo "빠짐  $v"; bad=1; else echo "있음  $v"; fi
done
[ "${PROT_ENVIRONMENT-}" = "prod" ] || { echo "경고  PROT_ENVIRONMENT 가 prod 가 아니다 (인증번호 문자를 보내지 않는다)"; bad=1; }
[ ${#JWT_SECRET} -ge 32 ] 2>/dev/null || echo "경고  JWT_SECRET 길이 확인 필요"
exit $bad
