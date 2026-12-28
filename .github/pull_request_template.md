## 한 일

<!-- 무엇을, 왜 바꿨는지 -->

## PHP 와 비교한 결과

<!-- 옮긴 경로는 PHP 와 응답이 같을 때만 전환한다. 해당 없으면 "해당 없음" -->

- [ ] 읽기: `python3 contract/compare.py` — 같음 __ / __
- [ ] 쓰기: `contract/write_compare.py` (JSON, `MODE=multipart` 둘 다) — 같음 __ / __
- [ ] 정기 작업: `contract/scheduler_compare.py` — 같음 __ / __
- 다른 점이 있으면 이유:

## 확인

- [ ] `./gradlew test` 통과
- [ ] `python3 contract/schema_check.py` 통과 (SQL 이 쓰는 테이블, 열이 스키마에 있음)
- [ ] 경로를 더하거나 뺐으면 `deploy/nginx` 를 `gen.py` 로 다시 만들고 `check.py --strict-cases` 통과
- [ ] `.env`, 키, 비밀번호, 서버 주소가 코드, 로그, 이 PR 본문에 없음

## 배포 참고

<!-- 환경 변수 추가, DB(PHP 마이그레이션) 선행 조건, nginx 전환 그룹 등. 없으면 "없음" -->
