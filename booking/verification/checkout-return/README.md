# 3-4 정원 반환과 Kafka 재전달 검증

Docker Compose, Node.js 22 이상, JDK 21이 필요하다. 루프백 포트 `26419`, `29096`, `28495`가 비어 있는 상태에서 저장소 루트에서 실행한다.

```powershell
.\ticket-availability\gradlew.bat -p booking bootJar
node booking/verification/checkout-return/verify.mjs --java 'C:/Program Files/Java/jdk-21.0.10/bin/java.exe'
```

격리 Redis와 Kafka에 입장한 신청과 3-3의 반환 작업을 준비한다. Kafka 반환 소비기를 끈 채 기본 1초 폴링으로 원래 신청이 `ENDED/PURCHASE_ENDED`가 되고 정원이 1에서 0으로 줄었는지 확인한다. `--poll-only`로 이 사례만 검증할 수 있다.

두 번째 사례에서는 JDI로 Redis 반영 직후 Kafka ACK 줄에서 실제 `booking` JVM을 정지한다. 오프셋이 확정되기 전에 `SIGKILL`하고, 같은 구매자의 다른 회차 신청을 만든 뒤 같은 소비자 그룹의 새 JVM을 시작한다. Kafka 재전달과 늦거나 잘못된 후속 알림을 처리한 뒤 Redis의 원래 반환 기록과 새 신청의 활성 소유권·정원을 대조한다. 중단점은 현재 소스의 ACK 줄 번호를 사용하므로 같은 소스로 빌드한 JAR을 사용한다.

마지막 사례에서는 Redis가 반환을 반영한 직후 프록시가 `RELEASED` 응답 연결을 끊는다. 같은 알림의 재시도에서 `ALREADY_RELEASED`를 관측하고 Kafka 오프셋, 신청 종료, 정원 0과 원래 반환 기록을 확인한다.

스크립트가 출력한 임시 폴더에 JVM 로그와 `evidence.json`을 남기고 전용 프로세스와 컨테이너를 정리한다. Windows·Nginx에서 PostgreSQL·결제를 포함하는 검증은 [분리 라우팅 스모크](../../../load-test/checks/stage3-routing/README.md)에서 실행한다. K3s의 종단 간 드레인 정산 절차는 [3단계 K3s 확장 검증](../../../load-test/README.md#3단계-k3s-확장-검증)을 따른다.
