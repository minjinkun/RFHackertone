# 감독관 Android 1대와 ADALM-PLUTO

[실측 특징 ZIP](radio.zip) · [출처 및 변환](NOTICE.txt) · [A의 모델과 재생](https://github.com/minjinkun/RFHackertone/tree/c/rf-model/model/activity)

현장 목표는 **허용되지 않은 실내 송신**이다. 통제 실험에서 그 송신이 확인되면 `ANOMALY`, 없음을 확인하면 `NORMAL`이다. 정답이 불명확하거나 바뀌는 구간은 버린다. 모델 입력마다 판정은 하나다. 아직 학교 출석 비컨 등록과 현장 검증이 끝나지 않아 운영용 판정은 비활성화한다.

## 공개 실측으로 확인한 범위

각 실험의 두 라벨은 그 행의 대조 조건에서만 의미가 있다. 원본 IQ, 개인 식별자, 통신 내용은 저장소에 올리지 않는다.

| 출처 | NORMAL | ANOMALY | 분리 방법 |
|---|---|---|---|
| [PLUTO, 2.4 GHz, 1 MS/s](https://data.mendeley.com/datasets/cnpcymjysj/1) | Bluetooth 파일 전송 100프레임 | Wi-Fi 파일 전송 100, 동시 전송 100 | 원본 순서대로 조건별 60/20/20프레임. 6 ms 스펙트로그램 5장을 30 ms 단위로 묶어 통계 10개 추출 |
| [NIST, 휴대폰 LTE 상향 IQ](https://doi.org/10.18434/mds2-3177) | 자원 블록 1–2개 할당, 88창 | 3–6개 할당, 80창 | 1.4 MHz 설정의 5초짜리 원본 42개. 같은 시작·폭의 두 변조를 한 묶음으로 학습 13, 개발 4, 시험 4개 묶음 |

PLUTO 자료는 공개된 스펙트로그램만 있다. NIST 자료는 기지국 에뮬레이터에 유선으로 연결된 상용 폰의 실측이다. 1.92 MS/s IQ의 2초 창을 1초씩 옮긴다. 128점 FFT로 전력의 90% 폭, 유효 빈 비율, 엔트로피, 피크 대비와 1 ms 전력의 시간 통계 3개를 계산한다. 두 실험 모두 송신 중이므로 휴대폰 미사용이나 무송신 정답이 없다.

- [대학 시험 5회와 빈 강의실](https://doi.org/10.3390/data9040049)에서 빈 방에도 Bluetooth 기록이 2,827개 있었다. [익명 집계](classroom.json)만 남겼다. 시험 중이라는 이유로 이상으로 분류하지 않는다.
- [MIRAGE-GenAI](https://traffic-arclab.github.io/datasets/mirage-genai-2025.html)의 ChatGPT 81개와 다른 생성형 앱 155개는 파일 수다. [Open RAN](https://huggingface.co/datasets/subinak/Open_RAN_Performance_Measurement_Dataset_with_Traffic_and_Mobility_Labels)의 정지 조건에서 웹 탐색 23,580행, 동영상 32,815행이다. 같은 행의 상향 MAC 비트율은 양수 54,709개와 0인 1,686개다. 웹 탐색에서 검색을 구별할 수 없고, 상향 0도 하향 통신을 배제하지 않는다. 두 자료는 [정답 분포](reference.py)만 확인했다. 같은 시각의 외부 IQ가 없어 RF 학습에서는 제외한다.

## 재현

```bash
python -m pip install -r preprocessing/activity/requirements.txt pytest
D="$(mktemp -d)"
python -m zipfile -e preprocessing/activity/radio.zip "$D/data"
# 원본에서 SQLite와 ZIP도 재생성하려면 아래 명령을 사용한다.
python -m preprocessing.activity "$D/raw" "$D/out" --fetch
cmp "$D/out/radio.zip" preprocessing/activity/radio.zip
RF_ACTIVITY_RAW="$D/raw" python -m pytest -q preprocessing/activity
```

Python 3.12에서 확인했다. [원본 해시](sources.json)를 대조한다. 캐시가 있으면 `--fetch`를 생략한다. `activity.sqlite3`의 wifi와 lte 테이블은 두 라벨에만 쓰기를 허용한다. B의 9개 보정 특징을 충족하는 데이터는 [별도 B 저장소](../ground_truth/ADAPTIVE.md)를 사용한다.

## 동기화한 현장 실험

[PLUTO 사양](https://www.analog.com/en/resources/evaluation-hardware-and-software/evaluation-boards-kits/adalm-pluto.html)은 기본 수신 325 MHz–3.8 GHz, 순간 대역폭 최대 20 MHz다. 대역을 바꿀 때마다 새 파일을 시작한다. 5 GHz Wi-Fi, 모든 5G 채널의 동시 관측은 지원하지 않는다.

1. 동의받은 통제 실험에서 고정 이득으로 받은 연속 IQ를 little-endian int16 I,Q 순으로 저장한다. 아래 명령은 수신기가 저장한 파일을 읽는다. USB 드라이버와 실기기 동기화는 아직 검증하지 않았다.
2. [폰 수집 코드](../../collector/android/AndroidSignals.java)에 현재 [Wi-Fi](https://developer.android.com/reference/android/net/wifi/WifiInfo), 등록 셀의 [LTE](https://developer.android.com/reference/android/telephony/CellSignalStrengthLte)와 [NR](https://developer.android.com/reference/android/telephony/CellSignalStrengthNr), [사전 필터](../indoor/ADMISSION.md)를 통과한 BLE 건수를 넘긴다. [송수신 바이트](https://developer.android.com/reference/android/net/TrafficStats)는 감독관 폰 자체 활동이다. 1초 경계마다 단조 시각으로 읽고 경계 전 100 ms 안의 표본만 사용한다. 누락·카운터 초기화는 채우지 않는다.
3. 실험자가 실측과 같은 단조 시계로 시작·종료를 표시하고 검증한다. 세션·실험일 단위로 분할한다. 교실 구조도만으로 위치를 확정하거나 혼합 IQ에서 비컨만 지울 수 없다. 학교 등록 전에는 운영 데이터를 학습에 합치지 않는다.

`trial.json`의 필수 필드는 `equipment`(ADALM-PLUTO), `sample_rate`(1920000), `center_hz`, `session`, 첫 샘플의 `start_ms`, `continuous`와 `consent`(모두 true), `intervals` 배열이다. `phone`에는 같은 세션의 폰 관측 배열을 넣는다. 각 구간은 `session`, `start_ms`, `end_ms`(끝 제외), `verified`와 목표별 근거를 갖는다. 누락이나 중복이 있으면 해당 창은 생성하지 않는다.

| --task | 판정에 사용할 실험자 기록 |
|---|---|
| forbidden_tx | `unapproved_in_room_tx`의 참·거짓 |
| cellular | 별도 확인한 `confirmed_lte_nr_data`의 참·거짓 |
| phone_use | `activity`가 idle·background이면 정상, offline_use·other_use·search·chatgpt이면 이상 |
| search 또는 chatgpt | 해당 활동이면 이상, 위 목록의 나머지 활동이면 정상 |

```bash
python -m preprocessing.activity.field "$CAPTURE" "$TRIAL" --task forbidden_tx > "$D/trial.jsonl"
```

한 번에 목표 하나만 선택한다. 현장 파일은 실험 정답을 수집하는 용도다. 공개 두 모델로 개인의 앱 사용을 판정하지 않는다.
