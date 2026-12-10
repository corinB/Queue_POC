# 3-2 승인 연동 인수 검증

JDK 21, Node.js 22 이상, Docker Compose가 필요하다. `booking`, `ticket-availability`, `payments`, `fake-pg`의 `bootJar`를 만든 뒤 저장소 루트에서 실행한다.

```powershell
node ticket-availability/verification/approval/verify.mjs --java 'C:/Program Files/Java/jdk-21.0.10/bin/java.exe'
```

검증은 새 Compose 프로젝트에서 PostgreSQL 17, Redis 8, Kafka를 띄우고 호스트에서 JVM 네 대를 실행한다. 루프백 포트 `25452`, `26389`, `29093`, `28281`~`28284`가 비어 있어야 한다. 검증 종료 시 해당 실행의 프로세스, 컨테이너와 볼륨을 정리한다. 임시 디렉터리에 JVM 로그와 `evidence.json`을 남긴다.

- 즉시 승인 시 구매자 POST가 `200 ISSUED`와 2장을 반환한다. 승인 PUT은 한 번이며 내부 승인 GET은 0회다.
- 실제 모의 결제사의 승인 응답을 지연하면 내부 승인 PUT과 구매자 POST가 각각 `202`와 원래 승인 시도의 상태 링크를 반환한다. 지연 중 Redis의 2장 가예약과 결제 정원, PostgreSQL 판매 0장을 확인한다. 같은 멱등 키로 재요청해 원래 승인 시도에서 2장을 발급받는다.
- 결제 서버가 DB에 승인 결과를 저장하고 내부 PUT에 `200`을 반환한 뒤 응답을 차단한다. 같은 주문·승인 시도의 내부 GET으로 대사해 2장을 발급한다.

각 사례에서 PG 승인 전송 한 번, 판매 행 하나와 2장, Redis 가용 8장과 가예약 0장을 확인한다. 이 검증에서는 발급 뒤 분리된 `booking`의 정원 한 자리를 유지한 상태를 확인한다. 종료에 따른 정원 반환은 [반환 등록 복구](../checkout-release/README.md)와 [Booking 반환 처리](../../../booking/verification/checkout-return/README.md)에서 검증한다. 상태 관찰 중 예약 복구 작업이 트래픽 집계에 끼어들 가능성을 줄이기 위해 검증 JVM의 예약 복구 주기는 30초로 설정한다.

`--normal-only`로 첫 사례만 실행한다. 특정 JAR을 검증하려면 `--ticket-availability-jar`, `--booking-jar`, `--payments-jar`, `--fake-pg-jar`를 사용한다.
