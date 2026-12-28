# 웹 화면 통합 시험 (Playwright)
nginx(docker, 포트 8400)가 prot-routes.conf 지도대로 Spring(8081)·PHP(8197)로 나누고, Next 웹(3400, `NEXT_PUBLIC_API_URL=http://127.0.0.1:8400`, REVERB 값 비움)을 그 앞에 붙여 걷는다.
- 웹은 `localhost:3400` 으로 연다 (127.0.0.1 이면 Next 개발 서버가 스크립트를 막아 화면이 동작하지 않는다).
- `walk.mjs 라벨 출력.json` 은 회원·트레이너·대표가 로그인하고 화면 약 80개를 걸으며 API 4xx/5xx, 콘솔·페이지 오류, 빈 화면, 이동을 모은다. `summ.py` 로 요약.
- `flows.mjs 출력.json` 은 쓰기 흐름(공지 작성·수정, 일지 전송, 알림 설정, PT 예약 요청)을 한다. 실행 사이에 DB 를 되돌린다.
- PHP 만 보려면 nginx 의 prot-switch.conf 에 `~^ 1;` 를 넣고 `nginx -s reload`.
- 로그인: 번호(010…) 를 다 넣으면 인증번호 요청이 자동으로 가고, 인증번호 6자리를 넣으면 로그인까지 이어진다. 입력은 `pressSequentially` 로 한 글자씩 넣어야 폼이 반응한다.
