# 고정 HackRF Pro 1대의 정상·비정상 판정

시험용 핫스팟이 실내에서 켜진 구간을 `ANOMALY`, 꺼진 구간과 복도에서 켜진 구간을 `NORMAL`로 정의했다. 실측 조건은 2.4 GHz, LNA 16 dB, VGA 16 dB다. 이 실험으로 특정 기기, 학생의 행동, 앱 사용 또는 신호 발신 위치를 확인할 수 없다.

## 실행

저장소 루트에서 Python 3.11 이상과 프로젝트 의존성을 사용한다. 첫 번째 명령으로 판정하고, 나머지 명령으로 [실측 자료](measured-v1/)와 [구간별 결과](binary-sdr-v1.csv)를 검증한다.

```bash
python3 -m model.hotspot.binary_sdr model/hotspot/measured-v1/corner-01.zip
(cd model/hotspot/measured-v1 && sha256sum -c SHA256SUMS)
PYTHONPATH=src python3 -m model.hotspot.replay_binary artifacts/hackrf-binary
diff model/hotspot/binary-sdr-v1.csv artifacts/hackrf-binary/binary-sdr-v1.csv
PYTHONPATH=src python3 -m unittest discover -s model/hotspot
```

입력은 ZIP 내부 또는 단독 `spectrum.jsonl`이다. 출력 JSONL의 `end_index`는 마지막으로 읽은 10초 구간의 0부터 시작하는 번호다. 각 행에 무차원 `score`와 `decision`이 있다. 준비 중에는 판정을 내보내지 않는다. 손상된 입력은 오류로 처리한다.

## 전처리와 판정

1. [C 전처리](../../preprocessing/hackrf.py)는 1 MHz 단위 84개 빈에서 평균 상대 전력과 ‘평균 − 최대’ 두 값을 만든다. 처음 180초 동안 각 값의 중앙값을 구하고 이후 관측에서 뺀 뒤 `max(1 dB, 1.4826 × MAD)`로 나눈다. 기준선은 해당 세션 동안 고정한다.
2. [A 판정](binary_sdr.py)은 두 정규화 값의 합을 사용한다. 2,412~2,472 MHz에서 5 MHz 간격으로 13개 중심을 모두 살핀다. 10초마다 중심 ±5 MHz 안의 10개 값에서 75백분위수를 구한다. 같은 대역의 최근 세 값 중 둘 이상이 임계값 이상이면 경보를 낸다. 점수는 이 13개 시간 중앙값 중 최댓값이다.
3. 판정에는 직전 30초의 연속 관측이 필요하다. 수집이 끊기면 이력만 비운다. 세션·시각은 연속성 검사에만 쓴다. 실험 단계, 정답 위치, AP 기록, ESP32, 강의실 구조도는 입력에서 제외한다. 기존 2초 단위 9개 특징 계약은 그대로 유지한다.

## 이번 자료에서 확인한 범위

[재생 코드](replay_binary.py)는 원래 `train` 3회의 OFF·ON과 `calibrate_normal_only` 1회의 OFF만 사용해 임계값 **4.107178**을 정한다. 음성·양성 구간별 최대 점수에 기존 `binary_threshold`를 적용한다. 복도와 실내 구석의 ON 기록은 임계값 산정에서 빠진다. **점수 계산법은 7회 자료를 보며 선택했다.** 아래 수치는 개발 자료 재생 결과다.

| 정답 | 측정 구간 중 경보 발생 | 10초마다 갱신한 판정 중 경보 |
|---|---:|---:|
| 정상 · OFF, 기준선 이후 2분씩 | 0 / 7 | 0 / 70 |
| 정상 · 복도 ON 1분 | 0 / 1 | 0 / 4 |
| 비정상 · 실내 ON 1분씩 | 6 / 6 | 15 / 24 |

ON 기록 시작 후 첫 경보는 3회가 30초, 3회가 60초였다. 구석·중앙·뒷자리는 마지막 판정에서만 잡혔다. 서로 겹치는 30초 판정 98개를 독립 표본으로 세지 않는다. OFF 구간의 첫 3분은 기준선 전용이다. ON 직전에는 모든 세션에 수집 공백이 있었다.

- `other_six_decision`은 한 세션의 OFF와 ON을 함께 빼고 나머지 6회로 임계값만 다시 계산한 결과다. 14구간 모두 일치했다. 시간 중앙값을 먼저 구한 뒤 대역 평균을 쓰던 `mean_other_six_decision`은 복도 ON에서 오탐했다.
- `alerts_in_18_omissions`는 임계값을 고정하고 기준선 18개 중 하나씩 제외했을 때 경보가 난 횟수다. 구석 ON은 4/18만 탐지했고 구석 OFF는 8/18, 복도 ON은 4/18 오탐했다. 구석 ON 최고점 4.149와 복도 ON 최고점 4.010이 가까워 기준선 변화에 민감하다. 이 18번은 같은 기록의 민감도 검사다.
- 새로운 실험에서는 점수식과 임계값을 먼저 고정하고, 같은 폰·채널·문 상태로 실내 구석과 문 안팎을 반복 측정한다. 이번에는 복도 사례가 1회뿐이라 외부 신호 차단 성능을 추정하기 어렵다.
