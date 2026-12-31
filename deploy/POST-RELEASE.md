# 출시 뒤 Spring 으로 옮길 것 (설계)

2026-12-28 기준 PHP `dev`(1cf6e22, 마이그레이션 116개)와 이 저장소를 대조해 만들었다. 키와 값은 적지 않고 환경 변수는 이름만 적는다. 다음 개발 주기의 시작점이다. 2026-12-29 에 열려 있던 PR(미디어 업로드, 관리자 비밀번호 찾기, 정기 작업 옮김, 공휴일, 탈퇴 계정 삭제, PT 건강정보, 알림·동의 수정)을 모두 병합한 상태에 맞춰 수와 상태를 고쳤다.

## 0. 남은 것의 정확한 수

PHP 라우트 462개((메서드, 경로) 쌍, `deploy/nginx/php-routes.txt`) 가운데 Spring 이 처리하는 것을 빼면 다음이 남는다. 이전 문서의 "약 55개"는 옮긴 뒤 줄었다.

| 구분 | 개수 | 내용 |
|---|---|---|
| PHP 가 전부 처리 | 17 | 채팅 13(대화 열기 3, 메시지 3, 읽음 2, 신고 2, 접속 인증 3), 구독 카드와 결제 2, 토스 키 저장·삭제 2 |
| Spring 이 일부만 처리(501 이면 PHP 로 되돌림, `fallback-501.txt` 19줄) | 19 | 토스 결제, 환불, 영수증, 구독, 센터 삭제와 수정, 대표 계정 삭제, 계약 조건 등록(빌링 키가 있을 때) 15, PT 건강정보 4(`APP_KEY` 가 없을 때만) |
| Spring 핸들러는 있으나 nginx 가 PHP 로 보냄(`php-only.txt`) | 0 | 비어 있다 |
| PHP 정기 작업 | 4 | Kernel 23개 가운데 Spring 에 없는 것: 토스 4(subscriptions:charge, confirm-payments, end-canceled, payments:close-unconfirmed-orders). 나머지 19개는 Spring 에 있다(꺼짐). PHP 크론이 계속 돈다, `CUTOVER.md` 6장 |

PHP 가 전부 처리하는 17개를 컨트롤러별로 보면:

- 채팅: `POST /api/conversations`(회원, 트레이너, 대표 각 1), `PATCH …/{}/read`(회원, 트레이너), `POST …/{}/reports`(회원, 트레이너), `POST …/{}/messages`(3종), `POST /api/broadcasting/auth`(3종)
- 토스: `POST /api/owner/subscription/card`, `POST /api/owner/subscription/pay`, `PATCH·DELETE /api/owner/center/toss-key`

사진(multipart)을 받는 라우트 10개(`POST /api/images`, `PATCH /api/owner/center`, `POST·PATCH /api/owner/notices`, `POST /api/inquiries`, `PATCH /api/trainer/profile`, `PUT·PATCH /api/admin/trainer-profiles/{}`, `PUT·PATCH /api/admin/notices/{}`)와 관리자 비밀번호 찾기 2개는 Spring 이 처리하게 됐다(3장, 5장).

`PUT` 과 `PATCH` 가 함께 보이는 것은 같은 컨트롤러 메서드다.

## 0-A. 열었다 (2026-12-28)

`php-only.txt` 의 3줄(`PATCH /api/owner/center/booking-cancel-policy`, `PATCH /api/owner/notifications/read-all`, `PATCH /api/owner/notifications/{id}/read`)은 쓰기 케이스를 JSON, multipart 두 모드로 비교해 PHP 와 같음을 확인하고(`대표 취소규칙` 27개, 새 `대표 알림` 14개) 줄을 지웠다. `gen.py` 를 다시 돌렸고 `check.py --strict-cases` 가 통과한다. 그래서 위 표의 "Spring 핸들러는 있으나 PHP 로 보냄" 은 0개이고 `php-only.txt` 는 비었다.

## 옮기는 순서 (제안)

| 순서 | 묶음 | 크기 | 이유 | 상태 |
|---|---|---|---|---|
| 1 | 0-A 세 줄 열기 | 작음 | | **끝남** (2026-12-28) |
| 2 | 정기 작업 중 DB 만 쓰는 것: model:prune 2개, jwt-blacklist-prune, queue:prune-failed, accounts:erase-withdrawn (pt-health:purge 는 PT 건강정보와 같이) | 작음 | 외부 연동 없음, 시험이 쉬움 | **끝남** (2026-12-29, 꺼짐) |
| 3 | 관리자 비밀번호 재설정(메일) | 작음~중간 | 쓰는 사람이 적고 SMTP 만 새로 필요 | **끝남** (2026-12-29) |
| 4 | holidays:sync(공공데이터포털) | 작음 | | **끝남** (`scheduler/HolidaySync`, 가짜 서버 `contract/fake_holidays.py` 로 17건 비교, 꺼짐) |
| 5 | 채팅 쓰기(대화 열기, 읽음, 신고, 메시지(글), broadcasting/auth) | 중간 | Reverb 발행기는 이미 있음. 사진 메시지는 6번 뒤 | 남음 |
| 6 | 미디어 업로드(S3, 썸네일) | 큼 | 사진 라우트 10개와 채팅 사진 메시지를 연다. 새 의존성이 가장 많음 | **끝남**(사진 라우트 10개, 2026-12-29). 채팅 사진 메시지는 5번 때 |
| 7 | 토스 결제 중 돈이 움직이지 않는 것(환불 전 조회, 영수증, 구독 조회, 토스 키 저장) | 중간 | APP_KEY 암호화 호환이 핵심 | 남음 |
| 8 | 토스 결제 승인, 취소, 환불, 구독 카드, 정기 청구 | 큼 | 돈이 움직인다. 가장 마지막에 하나씩 | 남음 |
| 9 | 정기 작업 토스 4개(charge, confirm-payments, end-canceled, close-unconfirmed-orders)와 스케줄러 전환 | 중간 | 8번 뒤. 그때 PHP 크론을 끈다 | 남음 |

2~4번과 6번이 끝나 정기 작업 23개 가운데 19개가 Spring 에 있다(꺼짐). 남은 4개(토스)를 9번까지 끝내야 PHP 크론을 끌 수 있다.

---

## 1. 토스 결제, 구독, 정기 청구, 환불 (큼, 위험 가장 높음)

**PHP 구현 위치**
- 호출: `app/Services/TossPayments.php`(승인, 조회, 취소, 126줄), `app/Services/TossBilling.php`(자동결제 카드 등록, 청구, 주문번호 조회, 취소, 빌링 키 삭제, 157줄)
- 업무: `app/Services/SubscriptionBilling.php`(621줄: 즉시 결제, 정기 결제, 카드 등록, 해지, 해지 취소, 환불, 면제, 가격 변경, 실패 횟수, 결과 모름 확인), `app/Models/Payment.php`(PT 결제: 확정, 환불), `app/Models/CenterSubscription.php`, `SubscriptionPayment.php`, `PtBookingOrder.php`, `CenterTossKey.php`
- 컨트롤러: `PtBookingController`(orders, orders/confirm, cancel, 783줄), `Trainer\PtBookingController::reject`, `Owner\PaymentController`(refund, receipt), `Owner\SubscriptionController`(show, card, pay, cancel), `Admin\SubscriptionPaymentController::refund`, `Admin\CenterController`(구독 해지, 센터 삭제), `Owner\TossKeyController`
- 큐 작업: `Jobs\DeleteTossBillingKey`, `Jobs\CloseEndedCenter`(토스 취소 포함)

**외부 연동**
- 토스페이먼츠 API 둘 `https://api.tosspayments.com/v1`: ① PT 결제용(`/payments/confirm`, `/payments/{key}`, `/payments/{key}/cancel`), 시크릿 키는 **센터마다 대표가 등록한 키**(운영) 또는 `TOSS_SECRET_KEY`(로컬, 개발, 센터 키가 없는 옛 주문). ② 프로티 이용요금 자동결제용(`/billing/authorizations/issue`, `/billing/{billingKey}`, `/payments/orders/{orderId}`, `/billing/{key}` 삭제), 시크릿 키 `TOSS_BILLING_SECRET_KEY`(프로티 명의 계정). 두 키를 섞지 않는다(PHP 주석).
- 인증은 HTTP Basic(시크릿 키, 빈 비밀번호), 타임아웃 30초.
- 프론트가 쓰는 클라이언트 키(`NEXT_PUBLIC_TOSS_*`)는 서버가 쓰지 않는다. Spring 이 새로 알 필요 없다.

**DB**: 새 테이블, 열 없음. `payments`, `pt_booking_orders`, `center_toss_keys`, `center_subscriptions`, `subscription_payments` 가 이미 있다. Spring 에는 해지, 가격 변경, 면제 등 돈이 움직이지 않는 부분(`owner/SubscriptionBilling.java`)과 환불 전 검사가 이미 있고, 501 로 PHP 에 돌린다.

**Spring 에 새로 필요한 것**
- HTTP 클라이언트: `RestClient`(이미 Spring 에 포함)로 충분. 별도 의존성 없음. 기본 URL 은 `prot.toss.base-url` 같은 설정으로 뺀다(시험용 가짜 서버 때문에).
- **Laravel `encrypted` 호환 암호화**: `center_toss_keys.secret_key` 와 `center_subscriptions.billing_key` 는 `encrypted` 캐스트라 `APP_KEY` 로 AES-256-CBC(키 길이에 따라 GCM) 암호화한 JSON(iv, value, mac)을 base64 한 값이다. Spring 이 읽고 쓰려면 같은 `APP_KEY`(와 `APP_PREVIOUS_KEYS` 가 있으면 그것까지)를 받아 같은 형식으로 암호화, 복호화해야 한다. JDK 내장(`javax.crypto`, HmacSHA256)으로 가능하고 의존성은 필요 없다. 키 형식은 `base64:` 접두사다.
- 청구, 환불 중복 방지를 위한 잠금 규칙을 PHP 와 똑같이 옮긴다: 결제 승인은 **트랜잭션 밖**에서 부르고(토스를 기다리는 동안 잠금을 쥐지 않게), 환불의 취소 호출은 환불 기록 트랜잭션의 **마지막**에 불러 실패하면 롤백한다. 결과를 모르는 청구는 `subscription_payments` 의 확인 대기 행으로 남기고 `subscriptions:confirm-payments` 가 주문번호로 조회해 끝낸다.
- 큐 작업(빌링 키 삭제, 끝난 센터 정리)은 Laravel `jobs` 테이블에 PHP 직렬화로 들어가므로 Spring 이 같은 큐에 넣을 수 없다. Spring 은 자체 재시도(재시도 행을 DB 에 두고 정기 작업이 처리)로 대신한다.

**비교 시험**
- 토스 가짜 서버를 만든다(`contract/fake_toss.py`, 승인, 조회, 취소, 청구, 주문번호 조회, 빌링 키 삭제, 오류 코드 재현, 시간 초과 지연). Spring 은 기본 URL 설정으로 가짜 서버를 보게 한다.
- **PHP 쪽 변경은 이미 PHP `dev` 에 있다.** 기본 URL 을 설정에서 읽는다(`config('services.toss.base_url')`, 환경 변수 `TOSS_BASE_URL`). PHP `main` 에는 아직 없고 PHP `dev` → `main` 때 올라간다. 비교 시험은 PHP `dev` 로 하고, `main` 으로 시험하려면 PHP 저장소를 복사한 시험용 폴더에서만 바꿔 비교한다(원본 PHP 폴더는 건드리지 않는다).
- 토스 문서의 테스트 키(PHP 주석의 "토스 문서 테스트 키")로는 실제 샌드박스를 부를 수 있어서 응답 모양 확인에는 쓸 수 있다. 그러나 자동결제(빌링)는 카드 인증 키(`authKey`)를 프론트의 토스 화면에서만 받아 샌드박스 비교가 어렵다. 그래서 정기 청구는 가짜 서버로만 시험한다.
- 비교 방식은 기존 `write_compare.py` 와 같다(같은 시작 DB, PHP 한 번, Spring 한 번, 응답과 DB 변화 비교). 추가로 **가짜 서버가 받은 호출 목록**(경로, 본문, 순서, 횟수)을 두 서버가 같은지 비교한다. 이중 청구, 환불 중복은 이 호출 횟수로 잡는다.
- 정기 명령은 `scheduler_compare.py` 에 케이스를 더한다.

**위험**
- **이중 청구**: PHP 정기 청구(`subscriptions:charge`)와 Spring 이 동시에 돌면 같은 센터를 두 번 청구한다. 한쪽만 켠다(`CUTOVER.md` 6장). 같은 센터가 두 서버에서 동시에 `chargeNow` 와 `chargeScheduled` 를 하는 경합도 `lock()`(센터 구독 행 잠금) 규칙을 옮겨 막는다. 시험은 `race.py` 에 시나리오를 더한다.
- **환불 중복**: 같은 결제를 두 곳에서 환불하면 토스는 두 번째를 오류로 거절하지만 DB 의 환불 행은 두 개가 생길 수 있다. 환불 행을 잠그고 결제 상태를 먼저 바꾸는 PHP 순서를 그대로 옮긴다.
- **결과 모름**: 토스 시간 초과에서 돈이 나갔는지 모르는 상태를 "확인 대기"로 남기지 않고 실패로 처리하면 돈은 나갔는데 이용이 안 켜진다. `TossBilling::isResultUnknown` 규칙을 그대로 옮긴다.
- **키 공유**: `APP_KEY` 를 Spring 에 주면 암호화된 토스 키와 빌링 키를 Spring 이 복호화할 수 있다. 운영 서버 환경 변수로만 주고 로그에 남기지 않는다(`SafeLog`, `preflight.sh` 에 이름 추가). 센터 시크릿 키는 응답에 내리지 않는다. 같은 `APP_KEY` 가 아니면 PHP 가 Spring 이 쓴 값을 못 읽는다.
- 테스트 키가 운영에 들어가면 돈을 받지 않고 예약이 생긴다(PHP `CenterTossKey` 주석). 키 접두사 검사(`live_gck_`, `live_gsk_`)를 그대로 옮긴다.

**옮기는 순서**: (a) 토스 키 저장, 삭제(암호화 호환 시험) → (b) 영수증, 구독 조회, 환불 전 조회 → (c) PT 주문 승인, 결제 취소, 거절, 환불 → (d) 구독 카드 등록, 즉시 결제 → (e) 정기 청구와 확인 작업, 스케줄러. 각 단계마다 nginx 지도에서 그 경로만 열고, 막히면 한 줄로 되돌린다.

---

## 2. Reverb 채팅과 broadcasting/auth (중간)

> 상태: **남음**. 이 장의 13개 라우트가 PHP 가 전부 처리하는 17개의 일부다(0장).

**PHP 구현 위치**
- 컨트롤러: `ConversationController`(회원 104줄), `MessageController`, `Owner\ConversationController`, `Owner\MessageController`, `Trainer\ConversationController`, `Trainer\MessageController`, `BroadcastController`(Laravel 기본, 가드마다 `/api/broadcasting/auth`)
- 업무: `app/Models/Conversation.php`(`open`, `sendMessageFrom`, `readBy`, `reportBy`, `getAccountChannelNames`), `Message.php`, `ConversationReport.php`, `app/Events/MessageSent.php`, 채널 규칙 `routes/channels.php`

**외부 연동**: Reverb(웹소켓 서버, 별도 프로세스, pm2 `reverb.api…`). 서버에서 Reverb 로 보내는 것은 Pusher 호환 HTTP 발행(`REVERB_HOST`, `REVERB_PORT`, `REVERB_SCHEME`, 앱 ID, 앱 키, 앱 시크릿). 앱은 nginx 의 `/app` 프록시로 Reverb 에 직접 붙는다. 비공개 채널(`users.{id}`, `trainers.{id}`, `owners.{id}`) 접속 권한은 `broadcasting/auth` 가 `HMAC-SHA256(socket_id:channel_name)` 서명 `앱키:서명` 을 돌려주는 것이다.

**Spring 에 이미 있는 것**: `notification/Reverb.java`(발행기). 대화, 메시지 조회는 이미 Spring 이 한다(읽기 3종).

**새로 필요한 것**
- 의존성, 설정 없음(HMAC 은 JDK). `POST /api/broadcasting/auth`(3 가드): 요청의 계정이 채널 주인인지 확인(채널 이름의 id 는 글자로 비교)하고 `{"auth": "<앱키>:<서명>"}` 을 돌려준다.
- 쓰기 4종: 대화 열기(상대가 센터 소속 활동 트레이너인지, 이미 있으면 그 대화), 읽음, 신고, 메시지 보내기(글, **사진은 미디어 묶음 뒤**, 차단 여부, 푸시 알림). 메시지 저장이 **커밋된 뒤에** `message.sent` 를 `{conversation_id, message_id}` 만 담아 상대 계정 채널에 발행하고, 발행이 실패해도 저장 응답은 성공으로 둔다(PHP `ShouldRescue`).
- **메시지 보내기 제한 (PHP api#46)**: 계정마다 10초에 10개(첫 요청부터 10초 창, 회원·트레이너·대표 계정은 따로 셈). 넘으면 HTTP 403 과 본문 `{"message":"메시지를 너무 빠르게 보내고 있어요. 잠시 후 다시 시도해주세요.","status_code":403}` (웹과 설치된 앱이 403 의 message 를 알림으로 띄운다). 대상은 `POST /api/conversations/{}/messages`, `/api/trainer/conversations/{}/messages`, `/api/owner/conversations/{}/messages`. 서버 메모리 `RateCounter` 로 넣고, 메시지 저장이 Spring 으로 넘어가기 전에 들어가야 한다(없으면 전환 때 제한이 조용히 사라진다).
- **메시지 푸시 본문 (PHP api#47)**: 메시지 푸시 본문은 글, 사진, 파일 모두 "새 메시지가 도착했어요" 로 보낸다(대화 원문을 싣지 않는다). 제목(보낸 사람)과 여는 주소는 그대로이고, 메시지 푸시는 앱 알림 목록에 저장하지 않는다. 채팅 쓰기를 옮길 때 같은 문구와 같은 규칙으로 푸시를 만든다(PHP 에서 `Message::getPreview()` 는 지워졌다).
- DB 변경 없음(`conversations`, `messages`, `conversation_reports`, `blocks` 가 있음).

**비교 시험**: Reverb 는 가짜 서버로 대신할 수 있다(Pusher 호환 발행을 받는 작은 HTTP 서버가 발행 본문, 서명 헤더를 기록). PHP 도 같은 가짜 서버를 보게 `REVERB_*` 를 준다. 응답과 DB 는 `write_compare.py`, 발행 본문은 가짜 서버 기록으로 비교한다. 서명(`auth_signature`, `body_md5`)은 시각이 들어가 값이 달라 형식만 비교하고, 서명 계산은 고정 시각의 단위 시험으로 확인한다. 실제 Reverb 와 앱 접속은 운영과 같은 키로 한 번 직접 확인(사용자 단계).

**위험**: 이중 알림(같은 메시지에 PHP 와 Spring 이 둘 다 발행하지 않게 경로 단위로 한쪽만), 읽음 처리 경합(`readBy` 가 조건부 갱신), 차단 우회, 신고 중복. 낮음~중간.

---

## 3. 미디어 업로드: S3, 썸네일, multipart (큼, 새 의존성 가장 많음)

> 상태: **옮김** (2026-12-29, 사진 라우트 10개. 환경 변수 `AWS_BUCKET`, `PROT_MEDIA_BASE_URL`, 선택 `AWS_*`). 아래는 옮기기 전 설계 기록이고, 채팅 사진 메시지만 5번 때 남는다.

**PHP 구현 위치**: `app/Traits/UseMedia.php`(`addMediaFile`, `syncMedia`, `addOptimizedMediaCollection`), Spatie `laravel-medialibrary` v11, `config/media-library.php`, `app/Http/Controllers/Api/ImageController.php`(에디터용 `POST /api/images`), `Image` 모델, 요청 규칙 `ImageRequest`(허용 확장자, 최대 크기, 위험 확장자 차단). 사진이 붙는 모델: User(img), Trainer(img), TrainerProfile(photo_imgs), Center(logo_img, photo_imgs), Notice(imgs), Inquiry(photo_imgs), Message(photo_img, attachment_file), Image(file).

**동작 규칙(옮겨야 할 것)**
- 저장 이름은 무작위 40자 + 확장자, 화면 이름(`name`)은 올린 파일 이름 그대로. 경로는 `{media id}/{저장 이름}`, 경량본은 `{media id}/conversions/{이름}-optimized.webp`(Spring 의 `MediaUrls` 가 읽는 쪽은 이미 이 규칙).
- 경량본: 너비 600(없으면 원본 너비), 비율 유지, 확대 안 함, WebP 품질 80. 움직이는 GIF 는 경량본을 만들지 않는다. 컬렉션이 한 개 파일(`singleFile`)이면 새 파일이 이전 것을 대체.
- `media` 행: `model_type`, `model_id`, `collection_name`, `name`, `file_name`, `mime_type`, `disk`, `conversions_disk`, `size`, `manipulations`, `custom_properties`, `generated_conversions`(`{"optimized": true}`), `responsive_images`, `order_column`, `uuid`.
- `syncMedia`: 요청에 온 `{id}` 로 남길 것을 고르고 새 파일을 더하고 나머지는 지운다(FormData 라 id 가 글자로 온다).
- PHP 는 경량본을 큐 작업으로 만든다(`QUEUE_CONVERSIONS_BY_DEFAULT`). 그 사이 행의 `generated_conversions` 가 비어 있어 Spring 읽기는 원본 주소를 쓴다.

**외부 연동**: AWS S3(`MEDIA_DISK=s3`, 환경 변수 `AWS_*`, 버킷, 리전, CDN 주소 `PROT_MEDIA_BASE_URL` 은 Spring 이 이미 읽음).

**Spring 에 새로 필요한 것**
- 의존성: AWS SDK v2 `s3`. 이미지 변환은 JDK `ImageIO` 로 리사이즈하고 **WebP 쓰기**는 JDK 가 못 한다. 선택지 ① `webp-imageio` 계열 네이티브 라이브러리(플랫폼별 네이티브, 도커 alpine 이미지에서 확인 필요), ② 이미지에 `libwebp`(`cwebp`)를 설치해 프로세스로 호출, ③ 경량본을 JPEG 로 만들고 `media` 행만 맞추기(주소 규칙이 달라져 읽기 쪽 수정이 필요해 비권장). **먼저 선택지를 정하고 작은 시험으로 확인할 것**(이 묶음의 가장 큰 불확실성).
- multipart 파일 파트 처리: 지금 `RequestNormalizeFilter` 는 파일 파트를 버린다. 파일을 받는 컨트롤러는 파트를 직접 읽도록 해야 한다(요청 크기 한도 `spring.servlet.multipart.*`, nginx `client_max_body_size`, PHP `post_max_size` 와 같게).
- 검사 규칙: 허용 확장자, 최대 크기(`Image::UPLOAD_EXTENSIONS`, `MAX_UPLOAD_KILOBYTES`), 내용 형식 확인(`mimes` 는 내용, `extensions` 는 이름), Spatie 가 막는 확장자 목록(`blockedExtensionRule`). 이 규칙은 PHP 코드에서 그대로 읽어 옮긴다.
- DB 변경 없음(`media` 테이블 그대로). 변환은 큐가 없으니 Spring 은 요청 안에서 바로 하거나 별도 스레드로 하고, 끝나면 `generated_conversions` 를 갱신한다.
- 파일 삭제(교체, 삭제)도 S3 객체를 지운다(원본과 경량본).

**비교 시험**: S3 는 MinIO 컨테이너로 대신한다. PHP 와 Spring 이 같은 MinIO(경로 방식 엔드포인트 설정)에 쓰게 하고, 비교는 ① 응답, ② `media` 행(무작위 이름은 형식만), ③ 올라간 객체 키 목록과 크기 범위, ④ 경량본의 크기(가로, 세로)와 형식으로 한다. 이미지 바이트는 인코더가 달라 같을 수 없다. 썸네일 가로·세로, WebP 여부, GIF 는 변환 없음을 확인한다.

**위험**: 파일 이름 경로 조작, 위험 확장자 우회(PHP 가 이미 막은 `IMG.cgi.jpg` 류), 이미지 폭탄(큰 이미지 메모리, `-XX:MaxRAMPercentage` 재측정 필요), 교체 중 실패로 고아 객체, 공개 버킷에서 id 추측(PHP 는 무작위 저장 이름으로 막음, 그대로).

**옮기는 순서**: `POST /api/images`(에디터, 가장 단순) → 공지 이미지 → 센터 사진 → 트레이너 프로필, 문의 → 채팅 사진 메시지 → 관리자 쪽. 한 모델씩 열고 PHP 가 만든 행을 Spring 이 읽고 고치는 것(그 반대도)을 시험한다.

---

## 4. 토스 키 저장(APP_KEY 암호화)

> 상태: **남음** (`PATCH·DELETE /api/owner/center/toss-key` 는 PHP 가 전부 처리하는 17개에 든다).

1장 (a)에 포함된다. 따로 보면: `PATCH·DELETE /api/owner/center/toss-key`, 모델 `CenterTossKey`(`register` 규칙: 같은 클라이언트 키는 시크릿만 바꾸고, 다른 상점이면 이전 행을 지운 행으로 남김, 7일 만료 규칙), 키 접두사 검사, 최대 길이 100.
- 새로 필요한 것: Laravel `encrypted` 호환(`APP_KEY`)만. 크기 작음~중간.
- 시험: PHP 가 암호화한 행을 Spring 이 복호화하고, Spring 이 쓴 행을 PHP(`artisan tinker`)가 복호화하는 양방향 시험. 응답에 키를 내리지 않는지 확인.
- 위험: `APP_KEY` 노출, 잘못된 형식으로 쓰면 PHP 가 읽다가 500. 이 시험이 통과하기 전에는 쓰기 경로를 열지 않는다.

## 5. 관리자 비밀번호 재설정(메일) (작음~중간)

> 상태: **옮김** (2026-12-29, `POST /api/admin/password-reset`, `/code`). 코드 보관과 횟수 제한은 서버 메모리, 메일은 응답 뒤 별도 스레드. 암호화는 `MAIL_ENCRYPTION` 이 아니라 포트로 정한다(`deploy/README.md`). 아래는 옮기기 전 설계 기록이다.

**PHP 구현 위치**: `AdminPasswordResetController`(74줄: `store` 코드 발송, `update` 재설정), `app/Mail/VerificationCode.php`, `AdminPasswordResetRequest`.
**동작**: 이메일당 시간당 발송 횟수 제한(`RateLimiter` 키 `admin-password-code:{email}`), 코드는 해시해 캐시에 10분(`CODE_MINUTES`) 보관, 발송, 실패 횟수 모두 시간당 5회(`MAX_PER_HOUR`), 메일은 응답 뒤에 보낸다. 재설정은 틀린 코드를 시간당 횟수로 제한하고, 맞으면 캐시와 실패 횟수를 지운다. 관리자가 없는 이메일에도 같은 응답을 준다(계정 존재 노출 방지, 코드에서 확인).
**외부 연동**: SMTP(`MAIL_MAILER`, `MAIL_HOST`, `MAIL_PORT`, `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_FROM_ADDRESS`).
**Spring 에 새로 필요한 것**: `spring-boot-starter-mail`, 메일 설정, 코드 해시 보관소와 횟수 제한. 코드는 Laravel 캐시(파일)에 있어 Spring 이 읽지 못하므로 **두 라우트를 같은 시점에 함께 옮긴다**(전환 순간에 발송한 코드는 못 쓴다. 허용). 보관소는 요청 제한 저장소 결정(`MIGRATION-STATUS.md` 결정 대기)과 같이 정한다. DB 테이블을 새로 만들면 PHP 마이그레이션이 필요하다(PHP 저장소 작업).
**시험**: SMTP 가짜 서버(MailHog 류 컨테이너)로 메일 본문, 수신자를 비교. 코드는 메일에서 읽어 재설정 요청에 쓴다. 횟수 제한은 단위 시험.
**위험**: 코드 노출(로그에 찍지 않기, `SafeLog`), 계정 존재 노출, 횟수 제한을 인스턴스 메모리에 두면 다중 인스턴스에서 약해짐.

## 6. 정기 작업 (Kernel 23개 가운데 19개는 2026-12-31 까지 Spring 으로 옮겨 꺼 둠, 남은 4개가 토스)

| # | 명령(시각) | PHP 위치 | 외부 연동 | 크기 | 비고 |
|---|---|---|---|---|---|
| 1 | `model:prune` 알림 (매일 04:00) | `Models\Notification`(KEEP 30일) | 없음 | 작음 | 삭제 쿼리 하나. **옮김** (`scheduler/PruneCommands`, 비교 `scheduler-cases-d.json`) |
| 2 | `model:prune` 6모델 (매일 04:10) | LocationUsage 6개월, ContactVerification 1일(updated_at), ClientError 3개월, CenterAppUsage, AppInstallClick, AppInstall | 없음 | 작음 | 각 모델의 `prunable()` 조건 그대로. **옮김** (`PruneCommands`) |
| 3 | `jwt-blacklist-prune` (04:20) | `JwtBlacklistStorage::prune` | 없음 | 작음 | `expires_at < now`(Seoul). **옮김** (`PruneCommands`) |
| 4 | `queue:prune-failed` (매일) | Laravel 기본 | 없음 | 작음 | 큐가 없어지면 필요 없음. **옮김** (`PruneCommands`, 같은 `failed_jobs` 를 지움) |
| 5 | `accounts:erase-withdrawn` (05:00) | `EraseWithdrawnAccounts` + `ErasesPersonalInfo` 트레이트 | 없음 | 중간 | 탈퇴 7일 뒤 개인정보 삭제. 지우는 범위는 트레이트에 있다. 계정마다 실패를 건너뛰고 다음 날 다시 한다. **옮김**: `scheduler/WithdrawnAccountEraser` (사진은 `MediaStorage`, 건강정보는 `PtHealthRecords`), 시험 22건 비교 |
| 6 | `holidays:sync` (04:30) | `Services\HolidaySync` | 공공데이터포털 한국천문연구원 특일 정보(`NTS`와 같은 서비스 키, `services.nts.service_key`) | 작음 | 올해와 다음 해(`now()->year`, `+1`), 없는 날짜만 더함, 재시도 3회. **옮김**: `HolidaySync`, 주소는 시험용 `HOLIDAY_BASE_URL`, 가짜 서버로 PHP 와 17건 비교 |
| 7 | `subscriptions:end-canceled` (00:05) | `EndCanceledSubscriptions`, `SubscriptionBilling::endCanceled`, `Jobs\CloseEndedCenter` | 토스(남은 예약 환불) | 중간 | 1장과 같이 |
| 8 | `subscriptions:confirm-payments` (매분) | `ConfirmSubscriptionPayments` | 토스(주문번호 조회) | 중간 | 2분 지난 결과 모름 결제만, 토스 장애면 다음에 다시 |
| 9 | `subscriptions:charge` (10:00) | `ChargeSubscriptions`, `SubscriptionBilling::chargeScheduled` | 토스(자동결제) | 큼 | 이중 청구 위험 최고 |
| 10 | `payments:close-unconfirmed-orders` (10분마다) | `CloseUnconfirmedPaymentOrders` | 토스(조회, 취소) | 중간 | 결과 모름 주문을 정리 |
| 11 | `pt-health:purge` (매일 04:20) | `Console\Commands\PurgePtHealthRecords` | 없음 | 작음 | 계약이 끝난 PT 건강정보를 지우고 동의를 철회로 남김. **옮김** (PT 건강정보와 같이, `ScheduledCommands.purgePtHealthRecords`) |
| 12 | `check-ins:purge-retained` (05:30) | `Console\Commands\PurgeRetainedCheckIns` | 없음 | 작음 | 탈퇴 회원의 분리 보관 출석과 명부의 마지막 방문일을 보관 기간이 지나면 지움. **옮김** (`scheduler/CheckInRetention`, 비교 `scheduler-cases-b-retention.json`) |

**전환**: 1~6번, 11번, 12번은 옮겼고(꺼짐), 남은 7~10번(토스)은 토스 묶음 뒤에 옮긴다. PHP `Kernel.php` 에서 옮긴 것을 환경 변수로 끄는 변경을 먼저 배포하고(스케줄러 이중 실행 방지), Spring 에서 `PROT_SCHEDULER_ENABLED=true` 를 켠다(`CUTOVER.md` 6장 "나중에 옮길 때"). 모두 옮기면 PHP 크론 자체를 끌 수 있다. 비교는 `scheduler_compare.py` 에 케이스를 더한다(같은 시작 DB 에서 `artisan` 한 번, Spring 트리거 한 번, DB 변화 비교).

---

## 7. 공통 준비 (어느 묶음이든 먼저)

- **가짜 외부 서버 모음** `contract/fakes/`: 토스, Reverb 발행, 공공데이터포털, SMTP, S3(MinIO). 받은 호출을 기록해 PHP, Spring 이 같은지 비교하는 도구를 하나로 만든다.
- **PHP 저장소의 작은 변경**: 토스 기본 URL 은 설정에서 읽도록 PHP `dev` 에 이미 있다(`TOSS_BASE_URL`, `main` 에는 아직). 공공데이터포털은 시험용 주소를 따로 둔다.
- **환경 변수 추가**(이름만): `APP_KEY`(토스 키, 빌링 키 복호화), `TOSS_SECRET_KEY`, `TOSS_BILLING_SECRET_KEY`, `AWS_*`, `MEDIA_DISK`, `MAIL_*`, 공공데이터포털 서비스 키. `deploy/preflight.sh` 에 `MAIL_*`, `APP_NAME`, `AWS_BUCKET`, `PROT_MEDIA_BASE_URL`, `TOSS_BILLING_SECRET_KEY`, `NTS_SERVICE_KEY` 는 이미 필수, `APP_KEY`, `AWS_*`, 소셜 로그인 이름은 선택으로 들어 있다. 토스를 옮길 때 `TOSS_SECRET_KEY` 를 더하고 `APP_KEY` 를 필수로 올린다.
- **큐 작업자**: PHP 가 아직 큐에 넣는 곳(알림, 푸시, 빌링 키 삭제, 끝난 센터 정리)이 남아 있는 동안 PHP 큐 프로세스(pm2)는 계속 돈다. 모두 옮긴 뒤에 끈다.
- **요청 한도, 로그인 실패 횟수 저장소**: 서버 메모리로 정했다(2026-12-28, Redis 는 붙이지 않는다). 비밀번호 재설정 횟수 제한도 같다. 인스턴스를 늘리면 한도가 인스턴스마다 따로 센다.
- **건강 기록 삭제**: 개인정보 삭제(`erase-withdrawn`)가 `pt_health_records` 를 지우고 동의를 철회로 남기는 것까지 Spring 이 한다 (`WithdrawnAccountEraser` → `PtHealthRecords.deleteAndWithdraw`). `pt-health:purge`(매일 04:20)도 Spring 에 있다.
