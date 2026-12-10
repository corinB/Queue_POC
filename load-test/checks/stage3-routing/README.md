# 3-4 분리 라우팅 스모크

Docker Compose, Node.js 22 이상, JDK 21이 필요하다. `booking`, `ticket-availability`, `payments`, `fake-pg`의 `bootJar`를 만든 뒤 저장소 루트에서 실행한다.

```powershell
node load-test/checks/stage3-routing/verify.mjs --java 'C:/Program Files/Java/jdk-21.0.10/bin/java.exe'
```

실제 Nginx와 예매·대기 JVM 각 두 대를 거쳐 검증한다. 루프백 포트 `25482`, `26429`, `29098`, `28480`~`28486`이 비어 있어야 한다. Nginx는 Docker Desktop의 `host.docker.internal`을 통해 호스트의 예매·대기 JVM에 연결한다. 모의 PG 인증은 직접 호출한다. 다른 JAR을 확인하려면 `--booking-jar`, `--ticket-availability-jar`, `--payments-jar`, `--fake-pg-jar`를 사용한다.

기본 Kafka 포트를 다른 실행에서 사용 중이면 `ROUTING_VERIFY_KAFKA_PORT` 환경 변수로 비어 있는 포트를 지정한다.

- 공개 경로의 업스트림을 확인한다. 마지막 결제 정원에서 다음 구매자는 대기하고, 선두가 2장을 발급받아 정원 한 자리를 반환하면 다음 구매자가 입장한다.
- 재고 3장에 대해 두 구매자가 동시에 각각 2장을 선점한다. 한 명만 2장을 확보하고 판매한다.
- 19장 발급 후 전액 환불한다. PostgreSQL의 발급 이력은 19장, 유효 티켓은 0장이고 재고가 복구된다. 원래 정원 반환 기록은 한 번만 남는다.
- PostgreSQL에서 발급 저장을 실패시킨다. 발급이 0장인 동안 대기 서버가 원래 결제 자리 한 개를 반환한다. 장애 제거 후 같은 승인 영수증과 판매에서 2장을 발급한다.
- 각 구매·종료에서 PostgreSQL 판매·반환 근거, 결제 승인·환불 영수증, Redis 재고·정원·반환 적용 기록을 대조한다.

종료할 때 전용 컨테이너·볼륨·프로세스만 정리한다. 스크립트가 출력하는 임시 폴더에 JVM 로그 및 `evidence.json`을 남긴다. `--routes-only`는 Nginx와 테스트 업스트림으로 허용·차단 경로와 헤더·`Location` 전달을 따로 확인한다.

## 3단계 실험용 Nginx 선택

기존 실험 환경에서 3단계 업스트림을 시작한 뒤 Nginx에만 덮어쓰기를 적용한다.

```powershell
docker compose -p ticketing-load -f load-test/compose.yaml -f load-test/compose.stage3.yaml up -d --no-deps nginx
```

예매 업스트림은 `18181`·`18182`, 대기 업스트림은 `18185`·`18186`이다. 이 명령은 JVM을 시작하지 않는다. 기존 라우팅을 사용할 때는 기본 파일만 지정한다.

```powershell
docker compose -p ticketing-load -f load-test/compose.yaml up -d --no-deps nginx
```
