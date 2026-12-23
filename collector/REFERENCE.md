# KoriyoSCAN 이슈·PR 검토 기록

2026-12-23 UTC에 [참고 저장소](https://github.com/reform-dev-team/exam-rf-guard)의 공개 목록을 열린 항목과 닫힌 항목 모두 조회했다. 기준은 [main 2524db0](https://github.com/reform-dev-team/exam-rf-guard/tree/2524db0f43c51a3606b596e9ff058e8abba600a0)이다. [수집 계획](PLAN.md)에 반영한 판단을 오른쪽 열에 적었다.

- 이슈 21건 중 20건 열림, 1건 닫힘. PR 57건 중 37건 열림(초안 2건 포함), 14건 병합, 6건 미병합 종료.
- 본문과 일반 댓글 53건, 공개 리뷰를 확인했다. PR 57건의 head와 Git 변경 파일을 대조하고 관련 수집·그룹화 코드와 현장 보고를 검토했다. 과거 댓글과 최신 수정본이 다를 수 있다. 외부 PR을 각각 빌드하거나 실기기로 재현하지 않았다.
- [준비 조건](https://github.com/reform-dev-team/exam-rf-guard/blob/2524db0/app/src/main/java/com/classroom/rfdetector/ui/GuardScreen.kt#L78-L80)은 통상 120초와 Wi-Fi 완료 2회이며 180초에는 시간으로 대체한다. 저장에는 수집된 기기가 있어야 한다. 저장 기록을 다시 쓸 수도 있다.
- [그룹별 기준](https://github.com/reform-dev-team/exam-rf-guard/blob/2524db0/app/src/main/java/com/classroom/rfdetector/core/SignalGroups.kt#L45-L51)은 저장 순간 이력만 남은 묶음도 최소 1개로 센다. [감시](https://github.com/reform-dev-team/exam-rf-guard/blob/2524db0/app/src/main/java/com/classroom/rfdetector/core/SignalGroups.kt#L100-L135)는 기존 BLE 묶음과 비교할 때 최근 수신 구간의 30초 지속을 확인한다. [BLE 이력 전환](https://github.com/reform-dev-team/exam-rf-guard/blob/2524db0/app/src/main/java/com/classroom/rfdetector/core/ObservationPeriods.kt#L5)은 15초다.
- [Wi-Fi 중복 제거](https://github.com/reform-dev-team/exam-rf-guard/blob/2524db0/app/src/main/java/com/classroom/rfdetector/scanner/WifiScanner.kt#L50-L64)와 [BLE 관측 시각 검사](https://github.com/reform-dev-team/exam-rf-guard/blob/2524db0/app/src/main/java/com/classroom/rfdetector/scanner/BleScanner.kt#L50-L74)는 기존 구현에도 있다. 우리 비교 실험의 초점은 기준선의 오염·공백을 계량하고 보류 이유를 재생하는 데 둔다.

## 전체 목록

| 번호 | 종류 | 상태 | 주제 | 팀에서의 처리 |
|---|---|---|---|---|
| [#1](https://github.com/reform-dev-team/exam-rf-guard/pull/1) | PR | 초안 | 스캐너 수신 상태와 경고 우선순위 | 관측 공백과 정상 상태를 분리. 초기 댓글의 주소 정책과 현재 수정본의 범위를 구분 |
| [#2](https://github.com/reform-dev-team/exam-rf-guard/pull/2) | PR | 병합 | 기여 안내·CI·템플릿 | 수집 모듈 빌드와 재생 검증을 분리 |
| [#3](https://github.com/reform-dev-team/exam-rf-guard/pull/3) | PR | 초안 | 다섯 지점 세기 비교 | 고정 수집 중 폰을 이동시키지 않음 |
| [#4](https://github.com/reform-dev-team/exam-rf-guard/pull/4) | PR | 닫힘 | CI 중복 제안 | #2와 중복. 별도 CI 복제 불필요 |
| [#5](https://github.com/reform-dev-team/exam-rf-guard/issues/5) | 이슈 | 닫힘 | 비행기 모드와 개발·진단 | 현장과 재생의 모드를 기록 |
| [#6](https://github.com/reform-dev-team/exam-rf-guard/pull/6) | PR | 병합 | 기여 문서 연결 | 테스트 절차 링크 제공 |
| [#7](https://github.com/reform-dev-team/exam-rf-guard/issues/7) | 이슈 | 열림 | 주소별 관측·약한 신호·준비 기준 | 수신 품질과 관측량으로 준비 여부 결정. 주소를 실물로 간주하지 않음 |
| [#8](https://github.com/reform-dev-team/exam-rf-guard/pull/8) | PR | 병합 | 디버그에서 비행기 모드 단계 생략 | 실측 때 네트워크와 디버그 설정 기록 |
| [#9](https://github.com/reform-dev-team/exam-rf-guard/issues/9) | 이슈 | 열림 | 관측 원본과 보관 이력 | 단조 시각, 공백, 해시만 필요한 범위에서 기록. 증거 능력 주장 금지 |
| [#10](https://github.com/reform-dev-team/exam-rf-guard/pull/10) | PR | 병합 | 숨김 Wi-Fi 묶음 누락 수정 | 숨김 네트워크를 한 기기로 병합하지 않음 |
| [#11](https://github.com/reform-dev-team/exam-rf-guard/pull/11) | PR | 열림 | 강제 종료 뒤 무음 복원 | C는 무음 설정을 변경하지 않음 |
| [#12](https://github.com/reform-dev-team/exam-rf-guard/pull/12) | PR | 열림 | 일반 Bluetooth·Wi-Fi Direct 추가 | 탐색 간섭·부분 결과가 있어 MVP 제외. 리뷰에서도 대상 식별 한계 |
| [#13](https://github.com/reform-dev-team/exam-rf-guard/pull/13) | PR | 열림 | Bluetooth 재활성화 후 수신 복구 | 토글 시 새 구간을 열고 첫 유효 콜백까지 복구 대기 |
| [#14](https://github.com/reform-dev-team/exam-rf-guard/pull/14) | PR | 열림 | 방해 금지 복구 대안 | 시스템 설정 변경 제외 |
| [#15](https://github.com/reform-dev-team/exam-rf-guard/pull/15) | PR | 열림 | OWE 및 6 GHz 채널 표시 | 부가 보안 분류 제외. 주파수는 Android 보고값 사용 |
| [#16](https://github.com/reform-dev-team/exam-rf-guard/issues/16) | 이슈 | 열림 | 교실 설비와 Wi-Fi 이름 | 설비 가동 상태를 기록. 이름만으로 허용하지 않음 |
| [#17](https://github.com/reform-dev-team/exam-rf-guard/pull/17) | PR | 병합 | 실제 테스트 결과 요청 | 재생·합성·폰 실측을 구분 |
| [#18](https://github.com/reform-dev-team/exam-rf-guard/pull/18) | PR | 병합 | IEEE·Bluetooth 회사 목록 갱신 | 제조사 DB 의존성 제외 |
| [#19](https://github.com/reform-dev-team/exam-rf-guard/issues/19) | 이슈 | 열림 | 약해진 뒤 새 신호 수 변동 | 관측 시점의 변화와 과거 최고치를 구분 |
| [#20](https://github.com/reform-dev-team/exam-rf-guard/pull/20) | PR | 열림 | 과거 최고치로 분류 | 일회성 피크가 남는 반례를 회귀 테스트에 포함 |
| [#21](https://github.com/reform-dev-team/exam-rf-guard/pull/21) | PR | 병합 | 뒤로 가기 종료 확인 | 중단 시 마지막 유효 시각과 원인 기록 |
| [#22](https://github.com/reform-dev-team/exam-rf-guard/pull/22) | PR | 열림 | 표시 가독성 | UI는 D2 담당 |
| [#23](https://github.com/reform-dev-team/exam-rf-guard/pull/23) | PR | 열림 | 회사 ID 기반 안경·헤드셋 후보 | 제품 종류를 정답으로 사용하지 않음 |
| [#24](https://github.com/reform-dev-team/exam-rf-guard/pull/24) | PR | 열림 | 같은 기본 핫스팟 이름 | Wi-Fi에서는 동일 이름을 필터로 쓰지 않음 |
| [#25](https://github.com/reform-dev-team/exam-rf-guard/pull/25) | PR | 열림 | 저장 직전 BLE 주소 교체 | 마지막 5~15초 주소 중첩 재생. 저장 순간 개수로 기준을 고정하지 않음 |
| [#26](https://github.com/reform-dev-team/exam-rf-guard/pull/26) | PR | 닫힘 | 뒤로 가기 중단 방지 | #21과 같은 사례를 한 번만 시험 |
| [#27](https://github.com/reform-dev-team/exam-rf-guard/pull/27) | PR | 열림 | 오래된 기준 기록 날짜 | 같은 시험·폰·위치·설정 유효성 검사 |
| [#28](https://github.com/reform-dev-team/exam-rf-guard/issues/28) | 이슈 | 열림 | 15초 이상 간헐 수신 누락 | 14·16·40초 간격을 비교. 무수신 구간과 재등장 분리 |
| [#29](https://github.com/reform-dev-team/exam-rf-guard/pull/29) | PR | 열림 | 교실 설비 확인 가이드 | 시험 때 쓰는 설비를 켠 상태로 대조 실험 |
| [#30](https://github.com/reform-dev-team/exam-rf-guard/pull/30) | PR | 열림 | 기종별 설정 화면 부재 | 권한·기능 미지원도 수집 실패 사유로 기록 |
| [#31](https://github.com/reform-dev-team/exam-rf-guard/pull/31) | PR | 병합 | 1.0.1 배포 | 관측 보고서에 버전 고정 |
| [#32](https://github.com/reform-dev-team/exam-rf-guard/issues/32) | 이슈 | 열림 | AI 안경 대응 논의 | 연결 후 광고가 사라지는 대상을 감지한다고 주장하지 않음 |
| [#33](https://github.com/reform-dev-team/exam-rf-guard/pull/33) | PR | 닫힘 | 중단 세션 복원 | 재시작 시 다른 세션을 자동 연결하지 않음 |
| [#34](https://github.com/reform-dev-team/exam-rf-guard/pull/34) | PR | 열림 | 마지막 갱신과 무음 해제 경합 | 종료 후 도착한 이전 콜백 차단 테스트 |
| [#35](https://github.com/reform-dev-team/exam-rf-guard/pull/35) | PR | 열림 | 백그라운드 시간을 기준선에서 제외 | 벽시계와 유효 수신 시간을 별도 집계 |
| [#36](https://github.com/reform-dev-team/exam-rf-guard/pull/36) | PR | 열림 | 초기화 확인 | 취소된 세션을 정상 학습에서 제외 |
| [#37](https://github.com/reform-dev-team/exam-rf-guard/issues/37) | 이슈 | 열림 | Wi-Fi와 BLE 거리 기준 혼용 | 거리 환산과 실내외 확정 제외 |
| [#38](https://github.com/reform-dev-team/exam-rf-guard/issues/38) | 이슈 | 열림 | 실측 결과 양식 | 기종, 장소 유형, 반복 수, 지연, 누락 기록 |
| [#39](https://github.com/reform-dev-team/exam-rf-guard/pull/39) | PR | 열림 | 진동 취소 경합 | 진동은 C 범위 밖 |
| [#40](https://github.com/reform-dev-team/exam-rf-guard/pull/40) | PR | 열림 | 화면 갱신 최적화 | UI 갱신 주기와 수집 시계 분리 |
| [#41](https://github.com/reform-dev-team/exam-rf-guard/pull/41) | PR | 병합 | 수신 중단을 기준에 있던 신호로 오표시 | 미관측과 기존 관측을 구분 |
| [#42](https://github.com/reform-dev-team/exam-rf-guard/pull/42) | PR | 열림 | 동일 이름·다른 제조사 Wi-Fi | 제조사만으로 동일 AP를 결정하지 않음 |
| [#43](https://github.com/reform-dev-team/exam-rf-guard/issues/43) | 이슈 | 열림 | 별도 프로토타입의 최소 저장 | 데이터 최소화. 서버에는 집계만 전달 |
| [#44](https://github.com/reform-dev-team/exam-rf-guard/pull/44) | PR | 열림 | BLE 주소 저장 제거 | 평문 주소 저장 제외 |
| [#45](https://github.com/reform-dev-team/exam-rf-guard/pull/45) | PR | 병합 | 동일 이름·임의 주소 Wi-Fi 보완 | 참고 앱에 이미 반영된 기능. 신규 차별점에서 제외 |
| [#46](https://github.com/reform-dev-team/exam-rf-guard/issues/46) | 이슈 | 열림 | 카드 제목의 기기 추정 문제 | 관측 방식과 수치를 근거로 전달 |
| [#47](https://github.com/reform-dev-team/exam-rf-guard/pull/47) | PR | 열림 | 전파 방식 중심 카드 | 설명의 단위는 신호와 관측 시간 |
| [#48](https://github.com/reform-dev-team/exam-rf-guard/issues/48) | 이슈 | 열림 | 기관 기기 고정 배치 | 센서 위치·높이·방향을 고정하고 기록 |
| [#49](https://github.com/reform-dev-team/exam-rf-guard/pull/49) | PR | 열림 | 현장 시험 절차 | 조건별 반복, 미검출 포함, 무주입 대조군 구성 |
| [#50](https://github.com/reform-dev-team/exam-rf-guard/issues/50) | 이슈 | 열림 | Wi-Fi AP 탐색의 범위 | 연결 트래픽 관찰·통신 차단 제외 |
| [#51](https://github.com/reform-dev-team/exam-rf-guard/issues/51) | 이슈 | 열림 | 실기기 확인 대기 목록 | PR별 실측 여부와 제한 명시 |
| [#52](https://github.com/reform-dev-team/exam-rf-guard/issues/52) | 이슈 | 열림 | BLE RSSI 127 관측 | 평활 전 범위 검사 |
| [#53](https://github.com/reform-dev-team/exam-rf-guard/issues/53) | 이슈 | 열림 | 비행기 모드 운영 문제 | 앱에서 비행기 모드 강제 전환 제외 |
| [#54](https://github.com/reform-dev-team/exam-rf-guard/pull/54) | PR | 열림 | RSSI 127 제외 | 복구 직후 첫 표본도 동일 검사 |
| [#55](https://github.com/reform-dev-team/exam-rf-guard/pull/55) | PR | 열림 | 비행기 모드 경고 | 기기 운영 안내는 D2와 협의 |
| [#56](https://github.com/reform-dev-team/exam-rf-guard/pull/56) | PR | 열림 | Wi-Fi 거리 보정 분리 | 미보정 RSSI를 미터로 표시하지 않음 |
| [#57](https://github.com/reform-dev-team/exam-rf-guard/issues/57) | 이슈 | 열림 | 배터리·충전 상태 | 수집 전후 배터리와 전원 상태 기록 |
| [#58](https://github.com/reform-dev-team/exam-rf-guard/pull/58) | PR | 열림 | 배터리 안내 | 장시간 테스트에 전원 분리 포함 |
| [#59](https://github.com/reform-dev-team/exam-rf-guard/pull/59) | PR | 열림 | Lint 정리 | 빌드 검사와 RF 검증을 분리 |
| [#60](https://github.com/reform-dev-team/exam-rf-guard/pull/60) | PR | 닫힘 | 시나리오 시뮬레이터 | 간격·손실·세기 변화를 고정한 재생 대조. 본선 미병합 |
| [#61](https://github.com/reform-dev-team/exam-rf-guard/pull/61) | PR | 열림 | 핫스팟 이름 오탐 | SSID 규칙 확장 보류 |
| [#62](https://github.com/reform-dev-team/exam-rf-guard/pull/62) | PR | 병합 | 아이콘 출처 | 자산 재사용 제외 |
| [#63](https://github.com/reform-dev-team/exam-rf-guard/issues/63) | 이슈 | 열림 | 무작위 BLE 주소의 회사명 오인 | OUI를 분류·라벨 근거에서 제외 |
| [#64](https://github.com/reform-dev-team/exam-rf-guard/pull/64) | PR | 병합 | 개인정보 방침 | 참고 앱의 로컬 저장과 팀의 서버 전송 차이를 명시 |
| [#65](https://github.com/reform-dev-team/exam-rf-guard/pull/65) | PR | 닫힘 | 1.0.2 릴리스 제안 | 닫힘. 버전 변경은 #68에 포함 |
| [#66](https://github.com/reform-dev-team/exam-rf-guard/pull/66) | PR | 열림 | 동일 이름 Wi-Fi 확인을 주소별로 분리 | 감독관 리뷰를 수집 필터나 학습 라벨로 사용하지 않음 |
| [#67](https://github.com/reform-dev-team/exam-rf-guard/pull/67) | PR | 병합 | Android 16 대상 SDK | 테스트 기종별 API 수준과 target SDK 기록 |
| [#68](https://github.com/reform-dev-team/exam-rf-guard/pull/68) | PR | 병합 | Play 앱 ID·1.0.2 | 별도 앱 ID 사용. 참고 버전 구분 |
| [#69](https://github.com/reform-dev-team/exam-rf-guard/pull/69) | PR | 열림 | 공개 BLE 주소만 등록부 조회 | 주소 유형 미확인 시 신원 추론 금지 |
| [#70](https://github.com/reform-dev-team/exam-rf-guard/pull/70) | PR | 열림 | 자기장·무선 탐색 개선 | 자기장과 개발자 옵션 변경은 제외. BLE 지원 차이만 기록 |
| [#71](https://github.com/reform-dev-team/exam-rf-guard/pull/71) | PR | 열림 | 재측정 때 과거 기준 삭제 | 리셋 후 이전 기준 재사용을 막는 테스트 |
| [#72](https://github.com/reform-dev-team/exam-rf-guard/pull/72) | PR | 열림 | 숨김 SSID 자리표시자 | 표시 문자열로 AP를 묶지 않음 |
| [#73](https://github.com/reform-dev-team/exam-rf-guard/pull/73) | PR | 열림 | 순회 BLE 위치 추정 | 이동 중 세기 변화가 섞이므로 고정 수집부터 검증 |
| [#74](https://github.com/reform-dev-team/exam-rf-guard/pull/74) | PR | 닫힘 | 같은 SSID 누락 특성화 테스트 | 동일 이름 대조군으로 재현 |
| [#75](https://github.com/reform-dev-team/exam-rf-guard/issues/75) | 이슈 | 열림 | 같은 이름의 신규 BSSID 참고 표시 | 추가 관측과 경고 결정을 분리 |
| [#76](https://github.com/reform-dev-team/exam-rf-guard/pull/76) | PR | 열림 | 동일 SSID 확인 목록 | Wi-Fi를 보조 맥락으로 유지 |
| [#77](https://github.com/reform-dev-team/exam-rf-guard/issues/77) | 이슈 | 열림 | 주소 한 바이트 차이 그룹 오류 | 부분 주소 일치로 자동 병합하지 않음 |
| [#78](https://github.com/reform-dev-team/exam-rf-guard/issues/78) | 이슈 | 열림 | 학교 태블릿 개조판 경험 | 설비 상태·위치·중단 기록. 이동 측정의 수치를 고정폰 성능으로 인용하지 않음 |
