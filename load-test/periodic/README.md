# 주기적 환불 비교 실험

1단계 기준과 2단계 D의 실제 60분 본실험 JAR을 해시로 확인하고 같은 부하를 순차 실행한다. 각 실행에서 새 Compose 프로젝트의 PostgreSQL·Kafka·Redis를 사용한다. 기존 Grafana·Prometheus와 실험 저장소는 결과 조회용으로 보존한다.

이 실행기는 두 본실험의 로컬 `apps.json`과 그때 사용한 JAR이 필요하다. 경로는 `Compare.ps1`의 `$history`와 빌드 디렉터리에서 확인한다. 스모크는 2단계 D를 사용하며 본실험은 기본값으로 1단계와 2단계를 모두 실행한다. [1단계 기준 부하 실험](../README.md#1단계-기준-부하-실험) · [2단계 부하 비교](../stage2/README.md)

```powershell
$java = Join-Path $env:JAVA_HOME 'bin/java.exe'
./load-test/periodic/Compare.ps1 -Smoke -RunPrefix periodic-refunds-check -Java $java
./load-test/periodic/Compare.ps1 -RunPrefix periodic-refunds-30m -Java $java
```

각 본실험은 워밍업 3분, 혼합 부하 24분, 드레인 3분이다. 5,000명이 5초 간격으로 폴링하는 동안 일반 구매를 초당 3건 시작한다. 3분부터 26분까지 매분 6건의 환불을 동시에 요청한다. 15분에는 100건을 동시에 요청한다. 각 실행에 사용할 환불용 예매 238건·4,522장을 새 저장소에서 구매 API로 미리 발급한다. 24회에 필요한 예매가 전부 준비된 뒤 30분 측정을 시작한다. 스모크는 30초·45초·60초에 6건·12건·6건을 요청한다.

`load-test/.work/periodic/runs/<실행-ID>/`에 실행 설정, 앱 해시, 구매·환불 감사 로그, 구간 메트릭과 최종 저장소 대조를 저장한다. 비교 보고서는 `load-test/.work/periodic/<접두어>-report.json`에 저장한다. 각 환불 시점의 실제 발송 건수·시간 폭, 다음 요청 시점까지 남은 환불, 일반 구매의 제출→발급 p95·p99를 확인한다.

3단계의 K3s 10,000명·60분 반복 환불은 [K3s 확장 검증](../README.md#3단계-k3s-확장-검증)의 `endurance` 모드로 실행한다. 개선된 3단계 MVC와 4단계 WebFlux의 120초 안정 구간 결과는 [Booking Pod 한 개 용량 비교](../README.md#booking-pod-한-개-용량-비교)에서 확인한다.
