# 영화 티켓 예매 POC

**인기 회차의 대기 순번 조회가 몰리면 이미 입장한 구매자의 예매 확정도 늦어질까?**

이 POC는 영화 티켓의 대기·입장부터 결제·발급, 전액 환불과 재고 복구까지 재현하는 백엔드 실험이다. 대기열 처리 방식을 먼저 개선하고, 이어서 대기·입장을 전담 서버로 옮겨 요청 경로와 자원 경쟁이 어떻게 달라지는지 살펴본다.

각 단계는 선착순 입장, 회차별 동시 결제 정원, 재고 보존, 중복 발급 방지 규칙을 공유한다. 한 사람이 티켓 3장을 사면 입장할 때 결제 정원 한 자리를 사용하고, 수량을 확정할 때 재고 3장을 함께 확보한다.

## 1~3단계 부하테스트 결과

1·2단계 수치는 Nginx, 예매 JVM 2대, 5초 고정 폴링을 유지한 공통 60분 실험의 5,000명 정상 구간에서 측정했다. 3단계는 K3s·Traefik, Booking Pod 4개, 캐시 OFF, k6 적응형 폴링으로 10,000명을 별도 검증했다. 세 단계 모두 Redis 한 대를 사용했다.

| 단계별 보고서 | 대기 인원 | 순번 조회 처리량 · p95 | 예매 확정 p95 | 핵심 결과 |
| --- | ---: | ---: | ---: | --- |
| [1단계 · 기준 구현](https://github.com/corinB/Queue_POC/blob/stage-1-baseline/doc/load-test-results.md) | 5,000명 | 999.86건/초 · 51.64ms | 1.608초 | 2,500명 대비 예매 확정 p95가 44ms 늘었다. 7,500명 예행에서 Windows TCP 수신 대기열 포화 직후 연결 거절이 발생했다. |
| [2단계 · 대기열 최적화](https://github.com/corinB/Queue_POC/blob/stage-2-queue-optimization/doc/load-test-results.md) | 5,000명 | 999.80건/초 · 52.71ms | 1.625초 | Redis `ZRANK`가 초당 2,013회에서 1,010회로 줄었다. 결제 자리 10개 집중 반환 실험에서 열 번째 입장까지 걸린 시간이 39.926초에서 24.936초로 줄었다. |
| [3단계 · Booking 분리](https://github.com/corinB/Queue_POC/blob/stage-3-booking-split/doc/load-test-results.md) | 10,000명 | 1,018.77건/초 · 35.34ms | 77ms | 5,000명 예행에서 적응형 폴링 발송이 47.9% 줄었다. 10,000명 60분 실험에서 전액 환불 454건과 최종 정산을 완료했다. |

3단계는 배포 환경과 폴링 정책을 함께 바꾼 구성의 결과다. 같은 인프라와 5초 고정 폴링으로 2·3단계를 비교하는 본실험은 남아 있다. [전체 실험 조건과 판정 기준](https://github.com/corinB/Queue_POC/blob/stage-3-booking-split/doc/design/06-load-test.md)

## 3·4단계 Booking Pod 한 개 비교

대기 가입을 Redis에서 직접 확인하도록 개선한 3단계 MVC와 4단계 WebFlux를 같은 조건으로 측정했다. Booking Pod 한 개·HPA OFF·힙 32/128MiB, K3s CPU 6개·k6 CPU 2개, 공유 Redis 한 대, 두 회차 7:3과 k6 적응형 폴링을 사용했다.

| Booking 구현 | 재현된 미달 아래 마지막 통과 | 두 번 미달 | 10,000명 조회 p95 / p99 | 10,000명 확정 p95 / p99 |
| --- | ---: | ---: | ---: | ---: |
| 개선된 3단계 MVC | 18,500명 | 19,000명 | 42.5 / 73.3ms | 112.4 / 326.2ms |
| 4단계 WebFlux | 10,000명 | 10,500명 | 35.0 / 53.6ms | 101.0 / 174.1ms |

10,000명에서 두 버전은 순번 조회 2xx 약 1,026건/초를 처리했다. WebFlux의 Booking CPU 시간은 약 23%, 최대 힙은 약 44% 줄었다. 이 실험의 반복 미달 아래 통과 인원은 MVC가 더 높았다. 몇몇 상위 인원에서 통과와 미달이 섞였고, 최초 지연 구성요소는 확정되지 않았다. [단일 Pod 측정과 판정](https://github.com/corinB/Queue_POC/blob/stage-4-booking-webflux/doc/design/06-load-test.md#booking-pod-한-개-용량-비교)

## 브랜치별 역할

`main`은 프로젝트 소개와 단계별 안내를 담는다. 각 단계의 구현과 실행 방법은 해당 브랜치에서 확인할 수 있다.

| 브랜치 | 역할 | 이전 단계에서 달라지는 점 |
| --- | --- | --- |
| `stage-1-baseline` | 기준 구현 | `ticket-availability`가 회차·재고·대기·입장·예매를 맡는다. `payments`와 모의 결제사 `fake-pg`를 연결해 순번 조회와 예매 확정이 같은 서버에서 처리되는 기준을 만든다. |
| `stage-2-queue-optimization` | 대기열 처리 최적화 | 1단계 배치를 유지하면서 일반 폴링의 중복 순번 조회(`ZRANK`)를 제거한다. 입장 후보를 회차별·서버별로 최대 5ms 동안 모아 Redis에서 실제 선두부터 정원 안에서 입장을 확정한다. |
| `stage-3-booking-split` | 대기·입장 서버 분리 | 2단계 대기열 개선을 유지하고 대기·입장을 `booking`으로 옮긴다. 회차·재고·예매는 `ticket-availability`에 남는다. 정상 승인 결과는 결제 요청의 HTTP 응답에서 확인하고, 판매 확정 후 Redis에 등록한 반환 대상을 `booking`이 처리한다. |
| `stage-4-booking-webflux` | Booking 요청 경로 WebFlux 전환 | 3단계 분리 구조와 Redis 직접 대기 가입을 사용한다. Booking HTTP·Redis·내부 HTTP와 요청에서 사용하는 입장 창·복구를 비동기로 처리한다. |
