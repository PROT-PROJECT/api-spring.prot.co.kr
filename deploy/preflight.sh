#!/bin/sh
# 운영 Spring 을 띄우기 전에 환경 변수가 빠지지 않았는지 본다. 값은 출력하지 않고 설정 여부만 말한다.
# 사용: 서버에서 Spring 과 같은 환경으로 `sh deploy/preflight.sh` (환경 변수를 불러온 셸에서)
need="PROT_ENVIRONMENT JWT_SECRET SPRING_DATASOURCE_URL SPRING_DATASOURCE_USERNAME SPRING_DATASOURCE_PASSWORD NCP_ACCESS_KEY NCP_SECRET_KEY NCP_SENS_SERVICE_ID NCP_SENS_FROM FIREBASE_CREDENTIALS REVERB_APP_ID REVERB_APP_KEY REVERB_APP_SECRET REVERB_HOST REVERB_PORT REVERB_SCHEME APP_CLIENT_URL TOSS_BILLING_SECRET_KEY NTS_SERVICE_KEY"
bad=0
# 시간대: JAVA_OPTS 의 -Duser.timezone 이 없어도 ProtApiApplication.main 이 JVM 시간대를 서울로 고정한다 (시작 로그 "JVM 기본 시간대를 Asia/Seoul 로 고정함"). 확인할 환경 변수는 없다
# 선택 항목: 비어 있으면 해당 소셜 로그인은 모두 거절한다 (닫힘). KAKAO_API_BASE, KAKAO_AUTH_BASE, APPLE_AUTH_BASE, APPLE_KEYS_URL 은 시험용이라 보지 않는다
for v in KAKAO_APP_ID KAKAO_REST_API_KEY KAKAO_CLIENT_SECRET KAKAO_REDIRECT_URIS APPLE_CLIENT_ID APPLE_TEAM_ID APPLE_KEY_ID APPLE_PRIVATE_KEY APPLE_REDIRECT_URIS SOCIAL_TOKEN_KEY; do
  eval "val=\${$v-}"
  if [ -z "$val" ]; then echo "선택  $v 없음 (해당 소셜 로그인 꺼짐)"; else echo "있음  $v"; fi
done
# 카카오 연결 끊기(탈퇴, 연결 해제)용 어드민 키. 없으면 그 호출만 건너뛴다 (로그인은 그대로)
eval "val=\${KAKAO_ADMIN_KEY-}"
if [ -z "$val" ]; then echo "선택  KAKAO_ADMIN_KEY 없음 (카카오 연결 끊기 건너뜀)"; else echo "있음  KAKAO_ADMIN_KEY"; fi
# PT 건강정보(암호화 칸)를 읽고 쓰는 키. PHP 서버의 APP_KEY 와 같은 값이어야 한다. 없으면 그 4개 라우트는 501 로 PHP 에 넘긴다
eval "val=\${APP_KEY-}"
if [ -z "$val" ]; then echo "선택  APP_KEY 없음 (PT 건강정보 라우트는 PHP 로 넘김)"; else echo "있음  APP_KEY"; fi
for v in $need; do
  eval "val=\${$v-}"
  if [ -z "$val" ]; then echo "빠짐  $v"; bad=1; else echo "있음  $v"; fi
done
[ "${PROT_ENVIRONMENT-}" = "prod" ] || { echo "경고  PROT_ENVIRONMENT 가 prod 가 아니다 (인증번호 123456 고정)"; bad=1; }
[ ${#JWT_SECRET} -ge 32 ] 2>/dev/null || echo "경고  JWT_SECRET 길이 확인 필요"
exit $bad
