# 3단계 TCP 캡처

관리자 PowerShell이 필요하다. 로컬에 캡처용 이미지가 없으면 사전 준비할 때만 빌드한다. Alpine 패키지 다운로드는 이 사전 빌드에서만 수행되며 실제 실행은 이미지를 가져오거나 패키지를 설치하지 않는다.

```powershell
docker build -t ticketing-tcp-observer:local load-test/stage3/tcp
```

이미 준비된 호환 이미지는 `TICKETING_STAGE3_PACKET_TRACE_IMAGE`로 지정할 수 있다. 이미지에는 `sh`, `timeout`, `tcpdump`와 `LINUX_SLL2` 지원이 있어야 한다. 캡처는 기존 Nginx 컨테이너의 네트워크 네임스페이스에서 시작한다.

- Windows `pktmon`은 IPv4 TCP의 SYN/RST 중 포트 18180, 18181, 18182, 18185, 18186을 패킷당 최대 54바이트로 수집한다. 루프백 연결은 패킷 파일에 나타나지 않을 수 있어 TCPIP와 Winsock-AFD의 연결·소켓 이벤트 메타데이터도 ETL에 저장한다. 양쪽 시각을 대조할 때 지정 포트의 이벤트만 추려 본다. `windows/windows.pcapng`·`windows/windows.etl`과 `windows/status.log`에 원자료를 남긴다.
- Docker 캡처는 같은 SYN/RST 조건에서 Nginx 내부 8080과 업스트림 18181, 18182, 18185, 18186을 기록한다. cooked v2 헤더를 사용하고 60바이트로 자른다. `docker-tcp.txt`는 Docker의 UTC 시각과 tcpdump의 Unix epoch 초를 포함한다.
- `status.json`은 시작·준비·종료 요청·정리 완료 시각과 대상 ID, 정리 오류를 기록한다. 두 캡처가 시작된 뒤에만 부하를 시작한다. 캡처가 종료 요청 전에 끝났다면 수집 범위가 불완전하다고 기록한다.
- 기존 Windows 캡처나 낯선 필터가 있으면 진행하지 않는다. 정리 시 생성한 세션과 필터만 확인하며, 소유권을 확인할 수 없으면 그대로 두고 오류를 기록한다.
