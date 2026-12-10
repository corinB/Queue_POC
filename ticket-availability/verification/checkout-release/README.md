# 3-3 정원 반환 등록 복구 검증

JDK 21, Node.js 22 이상, Docker Compose가 필요하다. `booking`, `ticket-availability`, `payments`, `fake-pg`의 `bootJar`를 만든 뒤 저장소 루트에서 실행한다.

```powershell
node ticket-availability/verification/checkout-release/verify.mjs --java 'C:/Program Files/Java/jdk-21.0.10/bin/java.exe'
```

검증은 별도 Compose 프로젝트의 PostgreSQL 17·Redis 8·Kafka와 전용 JVM 네 대를 사용한다. 루프백 포트 `25472`, `26409`, `29094`, `28381`~`28384`가 비어 있어야 한다. 지정 JAR을 검증하려면 `--ticket-availability-jar`, `--booking-jar`, `--payments-jar`, `--fake-pg-jar`를 사용한다.

- 2장 판매와 미판매 포기에서 PostgreSQL에 종료와 반환 작업이 저장됐고 Redis에 작업이 없음을 확인한 뒤 예매 JVM을 `SIGKILL`로 종료한다. 같은 저장소에서 새 PID로 시작하면 구매자 재요청 없이 같은 작업을 등록한다.
- Redis가 등록 명령을 적용한 뒤 프록시가 성공 응답을 차단한다. 같은 신청을 재시도해 기존 Redis 작업을 재사용하고 DB 등록 표시를 완료한다.
- 발급 저장을 PostgreSQL 트리거로 실패시킨다. 발급 0장인 동안 Redis에 반환 작업이 있고 판매는 2장이다. 트리거 제거 뒤 원래 판매에서 2장을 발급하며 승인과 판매는 한 번씩만 발생한다.

등록 시점의 상태를 관찰하기 위해 이 실행의 `booking`은 정원 반환 Kafka 소비를 끄고 Redis 반환 폴링 간격을 한 시간으로 설정한다. 회차 일정 소비는 계속한다. 모든 사례에서 반환 작업은 Redis 목록에 남고 원래 신청의 결제 정원은 한 자리를 유지한다. 검증이 끝나면 이 실행의 프로세스·컨테이너·볼륨을 정리하고, 임시 디렉터리에 증거 JSON과 JVM 로그를 남긴다.

등록된 작업으로 정원을 반환하고 Kafka 재전달을 처리하는 사례는 [Booking 정원 반환 검증](../../../booking/verification/checkout-return/README.md)에서 실행한다.
