# 2단계 대기열 비교 실험

저장소 루트에서 [공통 실험 환경](../README.md)을 시작하고 2단계 JAR을 빌드한다. 기준 실험 앱이 실행 중이면 먼저 종료한다. `JAVA_HOME`은 실제 JDK 21 설치 디렉터리로 지정한다.

```powershell
docker compose -f load-test/compose.yaml up -d --wait
./load-test/Build.ps1 -Stage2
$java = Join-Path $env:JAVA_HOME 'bin/java.exe'
./load-test/stage2/Matrix.ps1 -Action All -PlanOnly
./load-test/stage2/Matrix.ps1 -Action Check -RunPrefix stage2-check-01 -Java $java
./load-test/stage2/Matrix.ps1 -Action Pilot -RunPrefix stage2-pilot-01 -Java $java
./load-test/stage2/Matrix.ps1 -Action Burst -RunPrefix stage2-burst-01 -Java $java
```

`Check`는 50명에서 반환 요청 10건, Redis의 실제 반환과 후속 입장 10건을 확인한다. `Pilot`은 2,500명·5,000명에서 각 셀을 3회 순차 실행한다. `Burst`는 5,000명에서 셀마다 한 번씩 안정 구간 45초에 대기 회차 한 곳의 정원 10석을 동시에 반환한다. `All`은 이 순서로 실행한다.

중단한 매트릭스는 같은 `RunPrefix`와 `-Resume`으로 이어간다. 완료한 셀은 건너뛴다. 실패 원인을 확인하고 인프라 또는 실행기 오류를 해결한 뒤 `-Resume -RetryInfrastructure`를 사용하면 실패한 시도를 보관하고 새 실행 ID로 다시 시작한다. 확인된 정합성 위반은 결과에 남긴다.

- `.work/stage2/runs/<실행-ID>/`의 `run.json`, `summary.json`, `assessment.json`, `settled.json`에서 실행 시각과 플래그 실측, 구간별 결과, 최종 정합성을 확인한다.
- `metrics-stable-start.json` 및 `metrics-stable-end.json`은 k6 큐 시나리오의 안정 구간 경계와 실제 계측 시각을 기록한다. JVM별 카운터는 모든 예매 요청을 포함하며 Redis 명령 수는 인스턴스 전체 값이다. 각 스냅샷의 실제 요청 시각으로 경계 오차를 확인할 수 있다.
- `burst-requests.json`은 동시 포기 요청·응답 시각을, `burst-events.jsonl`은 Redis 전이 순번·시각을 기록한다. 첫 실제 반환 기준으로 30초 전, 이후 15초, 다음 30초를 집계한다.
- `.work/stage2/matrices/<접두어>/report.json`은 반복별 원자료 위치, 요인별 차이와 셀 내부 범위를 담는다. 예행 기준이나 정합성 판정을 통과한 실행끼리 차이를 비교한다.

## 공통 60분 본실험

D 셀을 기동하고 2,500명과 5,000명 예행에서 통과 근거를 확보한 뒤 실행한다. 1단계 시간표의 저부하·고부하와 환불 일정을 재사용한다. 두 JVM의 플래그는 실행 전에 확인하고, 저부하와 고부하 정상 구간의 시작·종료에서 JVM 및 Redis 카운터를 남긴다.

```powershell
./load-test/Run.ps1 -Mode main -Stage2Cell D -LowUsers 2500 -HighUsers 5000 -RunId stage2-d-main-01
$run = 'load-test/.work/stage2/runs/stage2-d-main-01'
node load-test/stage2/MainReport.mjs $run | Set-Content -LiteralPath "$run/comparison.json" -Encoding utf8
./load-test/Capture.ps1 -RunId stage2-d-main-01 -Stage2 -Snapshot
```

`comparison.json`은 정상 구간의 발송·완료 건수, 순번 조회와 예매 확정 p95, 구매 시작률, 환불 복구 시각과 최종 정합성을 집계한다. 기준 실험과 같은 구간끼리 비교한다.

## 두 JVM의 입장 재전송 검증

D 셀 앱을 띄운 상태에서 `./load-test/stage2/Verify-Admission.ps1 -Cell D`를 실행한다. 마지막 정원 경합, 대기 갱신, 소유권과 만료, 다른 JVM으로의 재전송을 확인한다.

Redis 응답 유실을 재현하려면 앱을 종료한 뒤 별도 터미널에서 `node load-test/stage2/redis-reply-drop.mjs`를 실행한다. `./load-test/Apps.ps1 -Action Start -Stage2Cell D -Stage2ReplyDrop -Java $java`로 첫 예매 JVM을 루프백 프록시에 연결한다. `./load-test/stage2/Verify-Admission.ps1 -Cell D -InjectRedisReplyLoss`는 Redis 확정 후 첫 JVM의 HTTP 503과 두 번째 JVM의 동일 결과 재전송을 검증한다. 검증 후 실험 앱과 프록시를 종료한다.

## Nginx 업스트림 연결 거절

Docker 로그 순환으로 안정 구간 초반이 누락될 수 있다. Windows에서 5,000명 비교 전에 별도 창에서 Nginx 오류 스트림을 시작한다. Docker Desktop의 Linux 엔진이 다른 이름을 사용하면 `docker context inspect`에서 현재 로컬 파이프를 확인한다.

```powershell
$pipe = '\\.\pipe\dockerDesktopLinuxEngine'
$errors = 'load-test/.work/stage2/nginx-pilot-burst-stderr.log'
node load-test/stage2/NginxStderr.mjs follow $pipe $errors
```

마지막 부하가 끝난 뒤 수집을 종료하고 안정 구간별 거절을 집계한다. `covered`는 수집 연결이 실행의 안정 구간 전체를 포함했는지 표시한다.

```powershell
node load-test/stage2/NginxStderr.mjs count $errors '<실행 산출물>/run.json'
```
