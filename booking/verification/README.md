# 3-1 분리 인수 검증

JDK 21, Node.js 22 이상, Docker Compose가 필요하다. `booking`과 Flyway V6를 포함한 `ticket-availability`의 `bootJar`를 만든 뒤 저장소 루트에서 실행한다.

```powershell
node booking/verification/verify.mjs
```

다른 JAR이나 Java 실행 경로는 `--booking-jar`, `--availability-jar`, `--java`로 지정한다. 검증은 실행별 Compose 프로젝트에서 PostgreSQL 17, Redis 8, Kafka를 시작한다. JVM 세 대는 호스트에서 실행한다. 루프백 포트 `25432`, `26379`, `29092`, `28181`~`28183`이 비어 있어야 한다. 종료 시 이 실행의 컨테이너와 볼륨을 정리하고 임시 디렉터리에 `evidence.json`과 JVM 로그를 남긴다. 출력에 경로가 표시된다.

- S56~S57은 두 booking JVM에서 마지막 정원을 놓고 폴링한다. 선두가 폴링하지 않으면 뒤 순번은 대기하고 순번 조회는 Redis `ZRANK` 한 번으로 끝난다. 준비·확정 응답 유실 뒤 새 폴링 키로 같은 신청을 확인해 PostgreSQL의 원래 예매와 최초 구매 기한을 대조한다. 각 폴링 키의 재전송은 처음 반환된 결과를 재현한다. Kafka 일정 재전달 후에도 정원과 대기열을 유지한다.
- S58은 준비 요청을 지연시키고 취소와 회차 마감을 각각 검증한다. 종료 응답 유실 중에는 정원이 유지된다. 종료가 확인된 뒤에도 지연 요청으로 예매가 생성되지 않고 정원은 한 번 반환된다. Redis 재고와 PostgreSQL 판매도 비교한다. 마감 시나리오는 실제 시각을 사용한다.
- 입장 확정이 먼저 커밋됐지만 응답이 유실된 상태에서 다른 JVM으로 철회한다. 원래 예매에는 포기가 기록되고 이 검증에서 booking은 기존 입장 결과와 정원 한 자리를 유지한다. 정상 배치의 확정 후 반환은 [3-4 정원 반환 검증](checkout-return/README.md)에서 확인한다.
- 준비 표식이 있는 회차의 Redis 재고를 제거한 뒤 신규 접수의 `503 UNAVAILABLE`, 대기열과 결제 인원 보존, 준비 상태 HTTP 호출 0건을 확인한다.
- 같은 선두 신청으로 두 JVM의 단건·배치 경로가 마지막 자리에서 경합한다. 루프백의 JDK 디버거가 첫 번째 JVM의 배치 스레드만 일시 정지한다. 이후 단건 대체 경로와 두 번째 JVM의 배치 진입을 각각 확인하고 두 요청을 풀어 준다. 한 자리와 예매 한 건을 사용하고 뒤 순번은 대기 상태를 유지한다.

## 신규 대기 접수 HTTP 검증

```powershell
node booking/verification/verify.mjs --join-contract-only
```

이 모드는 ticket-availability JVM과 booking JVM을 한 대씩 시작한다. 등록되지 않은 회차에는 `404 NOT_FOUND`, 일정과 재고가 Redis에 있지만 준비 표식이 없는 회차에는 `503 UNAVAILABLE`을 반환하는지 확인한다. 거절된 요청은 대기표와 순번을 발급하지 않는다.

Kafka에 실제 일정 이벤트를 발행한 뒤 booking의 일정과 Redis의 `ticket:screening:<id>:booking-ready` 표식을 기다린다. 최초 접수는 `201`과 상대 `Location`을 반환한다. 같은 키로 재전송하면 `200`과 같은 대기표·토큰을 반환하고 순번은 한 번만 발급된다. `evidence.json`에 HTTP 응답과 프록시 트래픽을 남기며, booking에서 준비 상태 HTTP를 호출한 기록이 없어야 한다.

## booking 재시작 검증

```powershell
node booking/verification/verify.mjs --restart-only
```

이 모드는 booking JVM 한 대로 시작한다. PostgreSQL에 준비가 저장된 뒤 확정 요청이 전달되기 전과, 확정이 커밋됐지만 응답을 받기 전에 각각 `SIGKILL`로 전용 JVM을 종료한다. 이전 프로세스의 종료를 확인하고 같은 포트에 새 PID를 시작한다. 새 JVM의 예약 작업이 구매자 재요청 없이 입장을 복구하는지 확인한다.

실행 증거에는 종료 신호와 이전·새 PID, PostgreSQL 준비·예매 행, Redis 정원과 최초 입장 시각, 구매 기한, 재전송 응답을 기록한다. 하나의 예매와 한 자리만 남고 뒤 순번은 대기 상태를 유지해야 한다. 구매 기한은 최초 입장 시각의 5분 뒤와 회차 마감 중 이른 시각을 사용한다.

## 적응형 폴링 검증

```powershell
node booking/verification/verify.mjs --adaptive-poll-only
```

이 모드는 루프백 포트 `25454`, `26399`, `29093`, `28381`~`28383`을 사용한다. 격리된 booking JVM 두 대에서 폴링 권장을 켜고 결제 정원을 한 자리로 제한한다. 정원이 찬 상태에서 101위의 폴링을 다른 JVM으로 재전송해 동일한 대기 응답과 4,000~6,000ms 범위의 권장 간격을 확인한다. 앞선 100명이 실제 HTTP 요청으로 철회하면 101위가 유효한 토큰을 가진 선두가 된다. 기존 구매자가 예매를 포기해 정원이 반환된 뒤에도 뒤 순번은 선두를 추월할 수 없다.

선두는 최초 폴링 전송 시점부터 응답이 안내한 만큼 기다린 뒤 다시 폴링한다. Redis 시각을 약 50ms 간격으로 표본 추출해 정원 반환 영수증이 마지막으로 없었던 시점부터 입장 확정이 처음 관측된 시점까지 12.5초 이내인지 확인한다. PostgreSQL의 원래 예매와 최초 구매 기한이 재전송에서도 유지되고 Redis 결제 인원은 한 자리인지 대조한다. `evidence.json`에 폴링 응답, 철회한 신청, 관측 시각과 간격, 최종 예매 근거를 기록한다.

회차 정원 10에서 폴링 발송량과 100ms 단위 최대 발송을 비교하는 절차는 [3단계 K3s 예행](../../load-test/README.md#워크로드-실행)을 따른다.
