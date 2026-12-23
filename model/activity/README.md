# PLUTO 전송 유형과 LTE 자원 할당 실험

[실측 자료와 라벨](https://github.com/minjinkun/RFHackertone/tree/c/rf-data/preprocessing/activity) · [검증 결과](results.json)

| 별도 모델 | 시험 표본 | 오탐 | 미탐 | ROC-AUC |
|---|---:|---:|---:|---:|
| [Wi-Fi 포함 전송](wifi.json) 대 Bluetooth 단독 | 60프레임 | 0/20 | 1/40 | 0.991 |
| [LTE 자원 블록 3개 이상](lte.json) 대 1–2개 | 32창, 4가지 배치 | 0/16 | 0/16 | 1.000 |

표준화와 로지스틱 회귀는 학습 분할에만 맞춘다. 개발 분할에서 오탐률과 미탐률 중 큰 값을 최소화한다. 표준화와 기준점을 계수에 반영해 내적에 bias를 더한 값이 0 이상이면 `ANOMALY`, 작으면 `NORMAL`을 출력한다. 같은 세션이나 장비에서 파생된 표본들이며 외부 환경 일반화가 확인되지 않았다. 두 자료 모두 전송 중이다. 이 수치는 학생의 휴대폰 사용이나 검색·ChatGPT 사용 탐지율로 해석할 수 없다.

```bash
D="$(mktemp -d)"
git fetch origin c/rf-data
git show FETCH_HEAD:preprocessing/activity/radio.zip > "$D/radio.zip"
python -m zipfile -e "$D/radio.zip" "$D/data"
python -m pip install -e '.[dev]'
python -m rfhackertone.model.activity "$D/data" --train "$D/model"
RF_ACTIVITY_DIR="$D/data" python -m pytest -q tests/test_activity.py
```

재생은 `python -m rfhackertone.model.activity model/activity/wifi.json`에 JSON 한 줄씩 전달한다. 선택한 프로필의 features 이름과 대응하는 숫자만 받는다. 메타데이터와 정답은 전달하지 않는다. 입력이 잘못되면 오류를 내고 판정 행을 생성하지 않는다.
