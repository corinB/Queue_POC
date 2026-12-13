# 3단계 동일 컨테이너 진단

Docker Desktop의 Compose 네트워크에서 `nginx:8080`으로 요청을 보내는 3단계 진단 구성이다. Nginx와 두 booking JVM을 같은 Linux 컨테이너에서 실행한다. Nginx는 대기 신청과 순번 조회를 `127.0.0.1:18185`, `127.0.0.1:18186`으로 전달한다. 예매 라우팅은 기존 `host.docker.internal:18181`, `host.docker.internal:18182`를 사용한다. 호스트 초기 데이터 입력용 `127.0.0.1:18180`도 열어 둔다.

클러스터 내부 Traefik을 통한 예행과 60분 실험은 [3단계 K3s 확장 검증](../../README.md#3단계-k3s-확장-검증)에서 실행한다. 같은 PC의 Docker VM에서 K3s와 k6에 CPU를 따로 배정한 최신 실험은 [Booking Pod 한 개 용량 비교](../../README.md#booking-pod-한-개-용량-비교)에 기록했다.

저장소 루트에서 기존 3단계 Compose 파일 뒤에 진단 파일을 적용한다. 기존 3단계 빌드에서 만든 booking JAR을 읽기 전용으로 마운트한다. JAR이 없으면 [3단계 빌드](../../README.md#3단계-캐시-미적용-스모크와-예행)를 먼저 실행한다. 이미지 빌드에는 기존 `nginx:1.28-alpine`과 Eclipse Temurin 21.0.10+7 Alpine JRE를 쓴다.

```powershell
$composeFiles = @('-f', 'load-test/compose.yaml', '-f', 'load-test/compose.stage3.yaml', '-f', 'load-test/stage3/colocated/compose.yaml')
docker compose @composeFiles config --quiet
docker compose @composeFiles build nginx
```

실행 시 진단 전용 Compose 프로젝트에서 Redis와 Kafka를 먼저 준비하고, Windows에서 `ticket-availability` 두 대와 `payments`, `fake-pg`를 시작한다. 그다음 동일 프로젝트의 `nginx`를 시작한다. 각 booking JVM은 `-Xms64m -Xmx256m`과 결제 정원 10으로 실행되며, Compose의 `redis:6379`와 `kafka:19092`, Windows의 `http://host.docker.internal:18181`에 연결한다.

`Invoke-Workload.ps1`은 `smoke` 10명과 `pilot` 5,000명을 지원한다. PowerShell 7.5 이상에서 `-PrepareOnly`를 지정하면 생성한 k6 스크립트와 실행 오버레이의 해시를 확인할 수 있다. `-InspectOnly`는 로컬 `grafana/k6:2.0.0` 이미지로 네트워크 없이 워크로드 초기화를 확인한다. 실부하를 실행할 때는 `TICKETING_LOAD_COMPOSE_PROJECT`에 `ticketing-load-stage3-colocated-`로 시작하는 프로젝트 이름을, `TICKETING_PILOT_APPS_DIR`에 `processes.json`과 `runtime.json`이 있는 진단 전용 경로를 지정한다. 프로세스 기록에는 Windows JVM 네 개와 Docker JVM 두 개가 있어야 한다. [동일 컨테이너 실행기](Invoke-Workload.ps1)

Compose 헬스 체크는 두 booking JVM의 `/actuator/health`를 확인한다. Prometheus는 같은 Compose 네트워크에서 `nginx:18185`와 `nginx:18186`을 각각 수집한다. 실제 JVM 인수는 컨테이너 내 `/run/booking-18185.pid`, `/run/booking-18186.pid`로 확인할 수 있다. `docker compose logs nginx`에는 세 프로세스의 출력이 모인다. 세 프로세스 중 하나가 종료되면 런처가 나머지 프로세스를 종료하고 실패를 반환한다.
