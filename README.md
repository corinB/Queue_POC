# 영화 티켓 예매 POC

**인기 회차에서 대기 순번을 확인하는 요청이 몰리면, 이미 입장한 사람의 예매 확정도 늦어질까?**

**현재 상태** · 이 브랜치는 Redis 직접 대기 가입을 적용한 3단계 Spring MVC 구현이다. 4단계 WebFlux도 같은 대기 가입 방식을 사용한다. 로컬 Docker에서 K3s와 k6의 CPU를 분리한 Booking Pod 한 개 실험에서 첫 재현 미달 아래 마지막 통과는 MVC 18,500명, WebFlux 10,000명이었다. 10,000명에서 WebFlux는 비슷한 처리량으로 Booking CPU 시간을 약 23% 줄였다. [단일 Pod 비교 결과](doc/design/06-load-test.md#booking-pod-한-개-용량-비교) · [3단계 10,000명 60분 결과](doc/load-test-results.md)

영화 한 회차에 구매자가 몰리는 상황을 재현하는 백엔드 실험이다. 공통 비교에서는 대기자가 5초마다 순번을 확인한다. 이 조건에서 1만 명이 대기하면 초당 약 2천 건의 조회가 생긴다. 조회와 예매 확정은 같은 서버 자원을 두고 경쟁할 수 있다. 3단계 K3s 확장 검증은 뒤쪽 순번의 조회를 분산해 초당 약 1,019건을 처리했다.

**1단계 실험 경로** · 두 요청이 만나는 지점은 `ticket-availability`다.

```mermaid
flowchart LR
    Q["대기자 · 5초마다 순번 조회"] --> T["ticket-availability"]
    B["구매자 · 예매 확정"] --> T
    T -->|승인 요청| P["payments"]
    P --> G["fake-pg"]
```

## 한 사람이 세 장을 사는 과정

구매자는 영화와 회차를 고르고 수량 없이 줄을 선다. 선두가 유효한 순번 조회를 할 때 결제 정원에 여유가 있으면 입장한다. 결제 화면에서 3장을 고른 A는 **결제 인원 1명**에 해당한다. 재고에서는 **티켓 3장**을 전부 임시 확보해야 30,000원의 승인을 요청할 수 있다. 이 과정을 선점이라고 한다.

마감 직전에 보낸 승인 요청의 응답을 잃으면 표를 즉시 반환할 수 없다. 결제사가 이미 돈을 받았을 수 있기 때문이다. 이때 누가 원거래를 확인하고, 누락된 발급이나 중복된 재고 복구를 어떻게 막을지도 실험의 일부다.

## 비교할 네 단계

| 단계 | 바꾸는 조건 | 확인할 질문 |
|---|---|---|
| 1 · 기준 구현 | 회차·재고와 대기·예매를 한 서버에 두고, 순번 조회 중 대기만 갱신한 경우와 입장까지 시도한 경우를 구분한다. | 대기 인원이 늘 때 순번 조회와 예매 확정은 각각 얼마나 늦어지는가? |
| 2 · 대기열 최적화 | 서버 구성을 유지한다. 일반 폴링의 중복 순번 조회 제거와 선두 폴링의 입장 윈도우를 각각 검증한다. | 같은 부하에서 순번 조회 비용과 정원 반환 후 재입장 시간이 각각 얼마나 달라지는가? |
| 3 · 서버 분리 | 대기·입장은 `booking`으로 옮긴다. 예매 서버는 HTTP 승인으로 판매를 확정하고 Redis에 반환 대상을 등록한다. `booking`은 Kafka 알림과 Redis 주기 조회를 통해 정원을 반환한다. 티켓 발급은 별도로 진행한다. | 순번 조회와 예매 확정의 자원 경쟁은 얼마나 줄고, 판매 확정 후 정원 반환까지 얼마나 걸리는가? |
| [4 · Booking WebFlux](https://github.com/corinB/Queue_POC/tree/stage-4-booking-webflux) | Booking의 HTTP·Redis·내부 HTTP 요청 경로와 폴링·철회가 호출하는 입장 창 및 복구 처리를 전환한다. Redis 직접 가입은 MVC에도 적용한다. | 같은 Pod 한 개와 부하에서 응답 지연, 시스템 자원 사용량, 통과 인원은 어떻게 달라지는가? |

각 요청의 p95 응답 시간과 초당 처리량을 별도로 비교한다. 선두 추월, 중복 입장, 초과 판매, 중복 발급이 없는지 먼저 확인한다. [실험 조건과 결과 해석](doc/design/05-architecture.md)

## 설계를 읽는 순서

1. [구매 흐름](doc/design/01-business-flow.md) — 티켓이 부족할 때 수량을 바꾸거나 기다리는 과정과 전액 환불
2. [업무 경계](doc/design/02-domain-design.md) — 한 사람이 3장을 살 때 네 업무가 각각 확인하는 사실
3. [도메인 모델](doc/design/03-domain-model.md) — 일곱 모델의 역할과 가예약·판매의 차이
4. [동시성과 장애 복구](doc/design/04-consistency.md) — 한 명만 더 입장할 수 있을 때의 경합과 응답 유실 이후의 처리
5. [단계별 시스템 아키텍처](doc/design/05-architecture.md#단계별-시스템-아키텍처) — Redis 한 대를 유지하며 바뀌는 요청 경로와 배포 구성
6. [단계별 부하 실험](doc/design/06-load-test.md) — 공통 60분 비교 조건, 단일 Pod MVC·WebFlux 실측, 환불과 정산 판정

연동 구현에 사용할 계약은 [외부 API](doc/design/api/external.openapi.yaml), [내부 API](doc/design/api/internal.openapi.yaml), [Kafka 이벤트](doc/design/api/events.asyncapi.yaml)에서 확인한다.

## 현재 실행할 수 있는 범위

[`Screening`](ticket-availability/src/main/java/com/example/ticketing/availability/schedule/domain/model/Screening.java)은 회차 ID, 세 시각, 최초 판매 수량과 등록 시각을 보존한다. 예를 들어 100장 회차에 같은 일정이 다시 오면 동일한 등록으로 판단하고, 120장으로 바뀌면 충돌로 판정한다. 오픈 정각부터 마감 직전까지 접수할 수 있는지도 확인한다.

[`TicketHolds`](ticket-availability/src/main/java/com/example/ticketing/availability/inventory/domain/model/TicketHolds.java)는 지금 확보할 수 있는 장수를, [`TicketStock`](ticket-availability/src/main/java/com/example/ticketing/availability/inventory/domain/model/TicketStock.java)은 실제 판매량을 관리한다.

| 10장 중 3장을 구매하는 과정 | 가용 | 가예약 | 판매 |
|---|---:|---:|---:|
| 3장 전량 확보 | 7 | 3 | 0 |
| 승인 후 판매 기록 | 7 | 3 | 3 |
| 판매 확인 후 가예약 소진 | 7 | 0 | 3 |
| 전량 취소 후 판매 복구 | 7 | 0 | 0 |
| 복구분을 가용에 반영 | 10 | 0 | 0 |

판매 직후에는 같은 3장이 양쪽에 잠시 보인다. 소진할 때 가용량을 다시 줄이지 않는다. 승인 결과가 불분명하면 가예약을 보호하고, 거절이 확인되면 전량을 돌려놓는다.

`AdmissionQueue`와 `ActiveEntry`는 대기번호, 활성 신청 기한, 선두 입장과 결제 인원을 판단한다. `Reservation`은 구매 기한, 수량 선택, 전량 선점 확인, 승인·판매 뒤 발급과 전체 취소를 처리한다. `Payment`와 `Refund`는 승인과 전액 환불의 원거래·금액·전송 근거를 대조한다. [도메인별 책임과 구현 범위](doc/design/03-domain-model.md)

1·2단계는 `ticket-availability`가 대기부터 발급까지 맡는다. 3·4단계에서는 `booking`이 대기 접수부터 정원 반환까지 맡고, 예매·판매·발급·환불은 `ticket-availability`에 둔다. 예매 서버가 회차 개설을 커밋한 뒤 공유 Redis에 확인 근거를 기록한다. 신규 대기 가입은 대기 등록·개설 확인 근거·재고를 Redis에서 함께 검사한다. [가입 경로와 WebFlux 전환 범위](doc/design/05-architecture.md#대기-접수에-필요한-회차-준비) · [단계별 부하 실행 안내](load-test/README.md)

| 프로젝트 | 기본 포트 | 역할 |
|---|---:|---|
| `ticket-availability` | 8081 | 회차·재고·예매·발급·환불, 1·2단계의 대기·입장 |
| `payments` | 8083 | 인증 대조, 결제 승인과 전액 환불 결과 확인 |
| `fake-pg` | 8084 | 외부 결제사(PG)의 거래와 응답 유실 재현 |
| `booking` | 8085 | 3·4단계의 대기·입장 준비와 정원 반환 |

로컬 실행에는 JDK 21을 준비한다. 저장소 루트의 PowerShell에서 다음 명령으로 빌드한다. 최초 실행 시 Gradle과 의존성을 내려받을 수 있어야 한다.

```powershell
.\ticket-availability\gradlew.bat -p ticket-availability clean build
.\payments\gradlew.bat -p payments clean build
.\fake-pg\gradlew.bat -p fake-pg clean build
.\ticket-availability\gradlew.bat -p booking clean build
```

저장소 루트에서 `docker compose up -d --wait`로 PostgreSQL·Redis·Kafka를 시작한다. 각 프로젝트는 별도 터미널에서 빌드 명령의 `clean build`를 `bootRun`으로 바꿔 실행한다. macOS와 Linux에서는 모듈의 `gradlew`를 `sh`로 실행한다. 기동 후 각 포트의 `/actuator/health`를 확인한다. 예를 들어 예매 서버는 `http://localhost:8081/actuator/health`다. [로컬 인프라 구성](compose.yaml)

분리 구성은 예매 서버의 `ticketing.admission.mode=split`과 Flyway V6가 적용된 같은 예매 서버를 사용한다. Booking과 예매 서버는 동일한 Redis와 Kafka에 연결한다. [실제 HTTP와 복구 검증](booking/verification/README.md) · [K3s 분리 실행](load-test/README.md#워크로드-실행)

재고 도메인만 확인하려면 저장소 루트의 PowerShell에서 다음 명령을 실행한다. Spring과 Docker는 필요 없다.

```powershell
.\ticket-availability\gradlew.bat -p ticket-availability test --tests 'com.example.ticketing.availability.inventory.domain.*'
```

1단계의 가예약·판매 분리 후 재고 테스트 101건이 통과했다. 실패·오류·건너뜀은 0건이다. 회차 38건은 별도 실행에서 확인했다. 설계상 인수 사례 78개는 실행한 테스트 수와 별개다.

06~15를 마친 뒤 대기·입장 17건, 예매 27건, 승인·환불 33건을 선별 실행했다. 총 77건이 통과했고 실패·오류·건너뜀은 0건이다. 각 모듈 폴더에서 아래와 같이 확인할 수 있다.

```powershell
# ticket-availability
.\gradlew.bat test --tests '*.admission.domain.model.*Test' --tests '*.reservation.domain.model.ReservationTest'
# payments
.\gradlew.bat test --tests '*PaymentTest*' --tests '*RefundTest*'
```
