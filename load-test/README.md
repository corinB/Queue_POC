# 티켓 예매 부하 실험

[실험 기준과 판정](../doc/design/06-load-test.md)에 따라 [1단계 기준](#1단계-기준-부하-실험), [2단계 대기열 비교](stage2/README.md), [3단계 K3s 확장 검증](#3단계-k3s-확장-검증), [Booking Pod 한 개 용량 비교](#booking-pod-한-개-용량-비교)의 조건과 결과를 확인한다. [1·2단계 주기적 환불 비교](periodic/README.md)와 초기 3단계의 Windows·Nginx 진단 절차도 제공한다.

## 1단계 기준 부하 실험

Docker Desktop의 `ticketing-load` 프로젝트에 저장소 한 세트와 Nginx, Prometheus, Grafana 및 exporter를 띄운다. Java 서버 네 프로세스와 k6는 Windows에서 실행한다.

## 준비와 실행

저장소 루트에서 PowerShell 7.5 이상, JDK 21, `node`, `k6` 및 Docker Compose를 사용한다. `JAVA_HOME`은 JDK 21을 가리키게 한다. PostgreSQL과 Grafana 암호는 필요할 때 환경 변수 `TICKETING_LOAD_POSTGRES_PASSWORD`와 `TICKETING_LOAD_GRAFANA_PASSWORD`로 제공한다.

```powershell
docker compose -f load-test/compose.yaml up -d --wait
./load-test/Build.ps1
./load-test/Apps.ps1 -Action Start
./load-test/checks/infra.ps1
./load-test/Run.ps1 -Mode smoke
./load-test/Pilots.ps1
```

`Build.ps1`은 기준 Gradle Wrapper로 세 모듈을 별도로 빌드한다. 실험용 초기화 스크립트가 Micrometer Prometheus 런타임 의존성을 추가한다. 예매 서버 두 대는 이 빌드에서 나온 동일 JAR을 사용한다. PostgreSQL 연결 풀 한도는 각 DB 사용 프로세스에서 10개다. 예매 JVM 두 대의 최대 힙은 각각 768 MiB이고, 결제와 모의 PG는 각각 512 MiB와 256 MiB다.

사전 점검은 일반 구매와 19장 전액 환불을 실행하고 드레인 뒤 유효 발급, 판매·가용·가예약과 정원을 대조한다. `Pilots.ps1`은 1,000명부터 단계별로 새 회차를 열고, 30초 워밍업과 안정 구간 120초, 35초 드레인을 실행한다. 폴링 발송률, HTTP 5xx 비율, 일반 결제 최초 제출 건수 또는 정합성 검사를 통과하지 못하면 다음 수준으로 올라가지 않는다. `load-test/.work/runs/`의 예행 결과에서 두 수준이 선택되었을 때 해당 값을 본실험에 전달한다.

```powershell
./load-test/Run.ps1 -Mode main -LowUsers 5000 -HighUsers 10000
./load-test/Capture.ps1 -RunId <실행-ID> -Snapshot
./load-test/Apps.ps1 -Action Stop
```

## 3단계 캐시 미적용 스모크와 예행

이 절은 초기 Windows·Nginx 구성이다. Linux의 한 컨테이너에 Nginx와 Booking 두 JVM을 배치한 실험은 [동일 컨테이너 진단](stage3/colocated/README.md)에, 클러스터 내부 Traefik 경로는 [3단계 K3s 확장 검증](#3단계-k3s-확장-검증)에 설명한다.

`ticketing-load-stage3` 프로젝트의 새 볼륨을 사용한다. 기본 환경과 호스트 포트가 같으므로, 기본 프로젝트에서 실행 중인 서비스는 상태를 기록한 뒤 중지하고 3단계 실험을 마친 뒤 복원한다. `Build.ps1 -Stage3`는 `booking`을 포함한 실행 JAR 네 개를 `.work/stage3/build/`에 만든다.

```powershell
docker compose -p ticketing-load-stage3 -f load-test/compose.yaml -f load-test/compose.stage3.yaml up -d --wait
./load-test/Build.ps1 -Stage3
./load-test/Apps.ps1 -Stage3 -Action Start
./load-test/Run.ps1 -Stage3 -Mode smoke -RunId stage3-smoke-01
./load-test/Capture.ps1 -Stage3 -RunId stage3-smoke-01
./load-test/Run.ps1 -Stage3 -Mode pilot -QueueUsers 2500 -RunId stage3-pilot-2500-01
./load-test/Capture.ps1 -Stage3 -RunId stage3-pilot-2500-01
```

2,500명 예행의 `assessment.json`에서 `valid`가 `true`이면 `-QueueUsers 5000`과 새 실행 ID로 5,000명 예행을 실행한다. `.work/stage3/runs/<실행-ID>/`에 실행·자원 매니페스트, k6 원자료, 저장소 정산, 안정 구간 카운터와 Prometheus 시계열을 저장한다. 완료 후 `Apps.ps1 -Stage3 -Action Stop`으로 실험 JVM을 종료하고 3단계 Compose 프로젝트를 중지한다.

### 3단계 진단 로그와 탐색 화면

비교 부하는 기본 옵션으로 실행한다. `-Trace`를 붙인 진단 실행은 k6 시작 전에 Nginx 표준 오류 스트림을 열고, k6에서 경로별 첫 연결 거절과 결제 전 정리 요청 결과를 기록한다. 진단 여부와 Nginx 스트림의 시간 범위는 `run.json`에 저장되며 판정 파일에도 진단 여부가 남는다. 추가 수집은 부하 드레인이 끝나면 종료한다.

```powershell
./load-test/Run.ps1 -Stage3 -Mode pilot -QueueUsers 5000 -RunId stage3-trace-5000-01 -Trace
```

Windows와 Docker의 `SYN`·`RST` 헤더를 함께 수집하려면 `-TracePackets`를 지정한다. 이 옵션은 로그 추적도 켜며, 관리자 셸과 미리 빌드한 로컬 캡처 이미지가 필요하다. [TCP 캡처 준비](stage3/tcp/README.md)

별도 터미널 또는 명령 프롬프트에서 Node.js 로그 탐색기를 연다. 실행 전부터 열어 둘 수 있고, 브라우저에서 Nginx·k6 로그를 시간과 내용으로 좁혀 볼 수 있다. 탐색기는 명령을 실행할 때만 시작한다. 비교 구간에서는 `Ctrl+C`로 종료한다.

```text
node load-test/stage3/WatchTrace.mjs stage3-trace-5000-01
```

[로컬 로그 탐색기](http://127.0.0.1:13201/)에서 본다. 다른 포트가 필요하면 `--port`로 지정한다.

## 3단계 K3s 확장 검증

k6 Pod가 클러스터 내부의 `http://traefik.kube-system.svc.cluster.local`로 공개 API를 호출한다. Traefik은 대기 신청·폴링을 `booking`, 회차·예매·결제·환불을 `ticket-availability`로 보낸다. 실행기는 호스트에서 초기 데이터를 만들고 저장소와 Prometheus를 관측할 때 포트 포워딩을 사용한다. [Traefik 라우팅](stage3/k3s/routes.yaml) · [실행기](stage3/k3s/Invoke-Workload.ps1)

### 실행 전 확인

- PowerShell 7.5 이상과 `kubectl`, `node`, `git`, 대상 클러스터의 기존 kubeconfig가 필요하다. 격리된 실험 네임스페이스에 [저장소](stage3/k3s/data.yaml), [앱](stage3/k3s/apps.yaml), [Traefik 경로](stage3/k3s/routes.yaml), [모니터링](stage3/k3s/monitoring.yaml)이 준비되어 있어야 한다. Traefik Service와 IngressRoute CRD는 K3s에 준비한다. 실행기는 해당 네임스페이스에 k6 Pod와 ConfigMap을 만들고 종료 시 정리한다.
- 매니페스트를 적용하기 전에 실험 네임스페이스에 `password` 키를 담은 `ticketing-db` Secret을 생성한다. Secret과 kubeconfig는 저장소 밖에 보관한다.
- 매니페스트가 참조하는 `ticketing-k3s-stage3:20261210` 이미지가 클러스터에 있어야 한다. 이미지를 새로 준비하는 경우 JDK 21로 `./load-test/Build.ps1 -Stage3`를 실행하고, 로컬에 `eclipse-temurin:21.0.10_7-jre-alpine` 이미지가 있는 상태에서 `./load-test/stage3/k3s/Build-Images.ps1`로 빌드한다. 생성한 이미지는 대상 노드에 가져온다. k3d에서는 `k3d image import ticketing-k3s-stage3:20261210 -c <클러스터명>`을 사용한다. 빌드 기록은 `load-test/.work/stage3/k3s/images.json`에 남는다.
- 통과한 5,000명 재예행과 10,000명 60분의 조건은 캐시 OFF, Redis 한 대, 회차당 결제 정원 10, Docker CPU 8개·메모리 16,496,431,104바이트, 전체 JVM 초기/최대 힙 512/2,304 MiB, DB 풀 합계 30개였다. 재현할 때는 시작 전에 Booking Pod 4개가 Ready이고 Service 대상에 등록됐는지 확인한다. [HPA 기본값](stage3/k3s/hpa.yaml)은 2~4개다. 임시로 최소·최대를 4개로 맞춘 경우 실험을 마치고 기존 설정을 복원한다.
- 기본 호스트 포트 `28180`, `28181`, `29090`은 비워 둔다. 충돌하면 각각 `-PublicPort`, `-OpsPort`, `-PrometheusPort`로 바꾼다. 네임스페이스와 저장소를 공유하는 부하는 순차 실행한다. 스모크와 예행을 별도 실험 네임스페이스에 배치했다면 실행별로 해당 네임스페이스를 전달한다.

### 워크로드 실행

저장소 루트에서 예시 kubeconfig 경로와 네임스페이스를 실제 값으로 바꾼다. 실행마다 새로운 `-RunId`를 사용한다.

```powershell
$target = @{ Kubeconfig = '<저장소 밖 kubeconfig 경로>'; Namespace = 'ticketing-load-stage3' }
$runner = './load-test/stage3/k3s/Invoke-Workload.ps1'
kubectl --kubeconfig $target.Kubeconfig -n kube-system get service traefik
kubectl --kubeconfig $target.Kubeconfig -n $target.Namespace get deployments,pods,endpointslices,hpa
& $runner @target -Mode smoke -RunId k3s-smoke-01
& $runner @target -Mode pilot -QueueUsers 5000 -RunId k3s-fixed-5000-01 -MeasurePollBurst
& $runner @target -Mode pilot -QueueUsers 5000 -RunId k3s-adaptive-5000-01 -AdaptivePolling -MeasurePollBurst
& $runner @target -Mode pilot -QueueUsers 10000 -RunId k3s-adaptive-10000-01 -AdaptivePolling
& $runner @target -Mode endurance -EnduranceSmoke -RunId k3s-endurance-smoke-01
& $runner @target -Mode endurance -RunId k3s-endurance-10000-01
```

| 모드 | 부하와 판정 |
| --- | --- |
| `smoke` | 대기 10명, 일반 구매와 19장 전액 환불·재고 복구를 점검한다. |
| `pilot` | 기본 5,000명이며 2,500·5,000·7,500·10,000명을 선택할 수 있다. 워밍업 30초, 안정 구간 120초, 드레인 35초를 사용한다. `assessment.json`의 `valid`와 `settled.json`을 확인한 뒤 다음 수준으로 진행한다. |
| `endurance -EnduranceSmoke` | 대기 10명과 6·12·6건의 환불을 사용해 사전 발급, 반복 환불과 드레인을 점검한다. |
| `endurance` | 3분 워밍업 뒤 10,000명을 60분 유지하고 35초 드레인한다. 안정 구간 매분 6건(1~59분)과 30분 10초의 대량 100건을 합해 454건·8,626장을 환불한다. 별도 환불 회차의 사전 발급과 정원 반환 확인까지 실행 시간에 포함된다. |

예행과 60분 모드는 대기를 두 회차에 7:3으로 나누고 일반 구매를 초당 3건 시작한다. 기본 예행은 5초 폴링이다. `-AdaptivePolling`은 100위 이내 5초, 101위부터 8~12초인 k6의 적응형 간격을 사용하며 60분 모드에도 자동 적용된다. `-MeasurePollBurst`는 예행의 안정 구간에서 100ms 단위 최대 폴링 발송 건수를 남긴다.

서버 힌트의 효과를 비교할 때는 Booking에 `--ticketing.admission.adaptive-poll-hint-enabled=true`를 적용한 같은 배치에서 기본 5초 예행과 다음 예행을 각각 새 실행 ID로 측정한다. `-ServerPollHints`와 `-AdaptivePolling`은 서로 다른 폴링 정책이다.

```powershell
& $runner @target -Mode pilot -QueueUsers 5000 -RunId k3s-hints-5000-01 -ServerPollHints -MeasurePollBurst
```

정원 반환부터 후속 입장까지 걸린 시간의 상한은 [Booking 인수 검증](../booking/verification/README.md#적응형-폴링-검증)에서 측정한다.

### 원자료와 판정

`load-test/.work/stage3/runs/<실행-ID>/`에서 `run.json`, `summary.json`, `audit.log`, `prometheus-ranges.json`, `settled.json`을 확인한다. 예행은 안정 구간 카운터와 `assessment.json`의 `valid`를 남긴다. 60분 실험은 사전 발급 정산 `prep-settled.json`, 드레인 시점의 Redis 스냅샷 `drain-35s.json`, 5분 단위 시계열 `prometheus-endurance-windows.json`도 남긴다. 60분 모드는 수용 기준 미달을 경고로 보고할 수 있으므로 종료 코드와 함께 `assessment.json`의 `passed` 및 `failures`를 확인한다.

5,000명 예행은 짧은 부하에서 폴링 방식과 배치 조건을 비교한다. 10,000명 60분은 고정 4개·캐시 OFF·기존 k6 적응형 폴링에서 확장성과 반복 환불을 확인한다. 공통 D 60분 비교와 5,000→10,000명 전환 실험은 별도 계획이다. [부하 실험 명세](../doc/design/06-load-test.md)

## Booking Pod 한 개 용량 비교

2026년 12월 12일에 Redis로 대기 가입을 처리하는 3단계 MVC와 4단계 WebFlux를 차례로 측정했다. 같은 PC의 Docker VM에서 K3s를 CPU `0–5`, 별도 k6 컨테이너를 CPU `6–7`에 배정했다. Booking은 Ready Pod 1개·HPA 없음·초기/최대 힙 32/128 MiB·CPU 요청 100m로 맞췄다. 두 버전은 Flyway V6를 적용한 동일 예매 서버 이미지와 Redis 한 대를 공유했다.

- 각 실행에 새 회차와 실행 ID를 사용했다. 부하 시작 전 Redis의 회차 등록·개설 확정 표식·초기 재고, Booking과 Prometheus 수집 대상의 준비 상태를 확인했다.
- 대기자를 두 회차에 7:3으로 분배했다. 회차당 대기 한도 14,000명, 결제 정원 10명, 일반 구매 초당 3건, 대기자 250명당 VU 한 개를 적용했다. k6 적응형 폴링을 사용했고 캐시·서버 폴링 힌트·TCP 캡처는 끄고 측정했다.
- 예행은 워밍업 30초, 안정 구간 120초, 드레인 35초다. 안정 구간의 폴링 발송률 95% 이상, 수신 HTTP 응답의 5xx 비율 1% 이하, 최초 결제 제출 324~396건과 드레인·정산 통과를 함께 확인했다. 실행 동안 같은 Booking Pod 하나가 Ready이고 EndpointSlice 대상에 남으며 재시작이 없어야 한다.
- 5,000명부터 증량하고 미달 인원을 재실행했다. 미달이 반복된 지점 아래의 통과 경계를 500명 단위로 확인했다. Grafana는 실행 ID별 발송률·5xx·처리량·지연과 Booking 자원 지표를 관측하는 데 사용했다.

| 구성 | 재현된 미달 아래 마지막 통과 | 두 차례 미달 | 더 높은 인원에서 판정이 갈린 실행 |
| --- | ---: | ---: | --- |
| 3단계 MVC | 18,500명 | 19,000명 | 20,000명 |
| 4단계 WebFlux | 10,000명 | 10,500명 | 11,000명, 12,500명 |

이 경계는 같은 PC에서 CPU를 나눠 측정한 짧은 예행에 해당한다. 4 Pod의 60분 실험 결과는 위 K3s 확장 검증에 기록했다. 상세 지연·처리량·자원 사용량과 경계의 관측 결과는 실측 표에서 확인한다. [Booking Pod 한 개 실측 비교](../doc/design/06-load-test.md#booking-pod-한-개-용량-비교)

이 비교에서 사용한 CPU 배정·배포·k6 실행 제어 스크립트와 실행별 원자료는 실험 환경에 보관했다. 공개 [K3s 실행기](stage3/k3s/Invoke-Workload.ps1)는 클러스터 내부 k6 경로를 사용하며, 해당 경로의 예행 인원과 명령은 [워크로드 실행](#워크로드-실행)에 있다.

## Nginx 경유와 직접 호출 비교

실험 서버를 켠 상태에서 같은 사용자 수의 예행을 실행마다 새 회차로 비교한다. 기본 경로는 Nginx다. `DIRECT_AVAILABILITY=true`를 설정하면 부하 요청을 Windows의 예매 서버 두 대에 번갈아 보내고 재시도는 같은 서버로 보낸다. 운영 조회와 모의 PG의 주소는 두 경로에서 같다.

```powershell
./load-test/Run.ps1 -Mode pilot -QueueUsers 7500 -RunId route-proxy
$env:DIRECT_AVAILABILITY = 'true'
try {
    ./load-test/Run.ps1 -Mode pilot -QueueUsers 7500 -RunId route-direct
} finally {
    Remove-Item Env:DIRECT_AVAILABILITY
}
```

Nginx 접근 로그는 예매 서버 연결 시간과 응답 헤더 도착 시간을 기록한다. `summary.json`의 `directAvailability`와 대상별 HTTP 응답·타임아웃 건수로 경로와 오류를 확인할 수 있다.

## 확인할 위치

- [Grafana 1단계 대시보드](http://127.0.0.1:13000/d/ticketing-load-stage1)에서 실행 ID와 UTC 시간 범위를 선택한다. `Capture.ps1`은 해당 실행의 시간 범위가 포함된 링크와 패널별 시계열을 출력한다.
- [Prometheus 수집 대상](http://127.0.0.1:19090/targets)에는 예매 인스턴스 2개, 결제·모의 PG, Redis와 PostgreSQL이 각각 표시된다. Nginx 응답 헤더 `X-Load-Upstream`에서 예매 서버를 확인할 수 있다.
- `.work/runs/<실행-ID>/`의 `run.json`과 `apps.json`은 코드·설정 해시, 시각, 프로세스 구성을 담는다. `summary.json`, `audit.log`, `settled.json`에 각각 구간별 k6 집계, 요청·응답 관측과 업무키, 최종 저장소 대조를 남긴다. `-Snapshot`은 해당 실행 디렉터리에 열 수 있는 Prometheus TSDB 복사본을 남긴다.

모니터링만 남길 경우 실험 애플리케이션 종료 후 `docker compose -f load-test/compose.yaml stop nginx postgres redis kafka postgres-exporter redis-exporter`를 실행한다. 전체 환경을 중지할 경우 `docker compose -f load-test/compose.yaml stop`을 사용한다. 보관한 Grafana와 Prometheus 볼륨을 다시 열 때는 `docker compose -f load-test/compose.yaml up -d grafana prometheus`를 사용한다.
