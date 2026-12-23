# 실내 RF 실측 데이터와 송신원별 전처리 v1

[공개 라벨 ZIP](indoor-ccby-v1.zip) · [전체 집계](report.json) · [출석·외부 신호 필터](ADMISSION.md) · [A 학습·검증](https://github.com/minjinkun/RFHackertone/tree/c/rf-model/model/indoor)

**검증할 질문은 닫힌 공간 안에서 허용 목록에 없는 송신이 관측되는가이다.** 공개 자료에 시험실 출석 정책이 없으므로 실제 위치 정답과 실험용 허용 정책을 분리했다. 학교 출석 기기, 휴대폰 사용, AI 질의, 검색, 부정행위의 정답은 확보되지 않았다. 이 자료에는 합성 RF 신호가 없다.

## 전체 자료 재생

C 저장소 루트에서 Python 3.12로 확인했다. `a`는 팀원 브랜치를 변경하지 않고 A 실험을 담은 별도 작업 디렉터리다. 이미 해당 브랜치가 있으면 경로만 지정한다.

```bash
work=$(mktemp -d)
python3 -m venv "$work/venv"
. "$work/venv/bin/activate"
python -m pip install -r preprocessing/indoor/requirements.txt
python -m preprocessing.indoor "$work/raw" "$work/bundle" --download
python -m preprocessing.indoor.check_bundle "$work/bundle"
python -m preprocessing.indoor.public "$work/bundle" "$work/indoor-ccby-v1.zip"
git clone --depth 1 --branch c/rf-model https://github.com/minjinkun/RFHackertone.git "$work/a"
PYTHONPATH="$work/a/src" OMP_NUM_THREADS=2 python -m rfhackertone.model.indoor \
  "$work/bundle/shib.csv" "$work/results" --jaen "$work/bundle/jaen.csv"
```

[파일별 URL과 SHA-256](sources.json) 71개를 확인한다. 원본이 이미 있으면 `--download`를 생략한다. 재실행 시 새 출력 디렉터리를 쓴다. 두 번 빌드해 결과 25개 파일의 SHA-256이 같음을 확인했다. 원본 캐시와 전체 결과물은 저장소 밖에 둔다. 라이선스가 서로 다르므로 [공개 ZIP](indoor-ccby-v1.zip)에는 출처와 가공 내용을 적은 CC BY 4.0 자료 두 종만 실었다.

## 실측 자료 10종

실험별로 관측 단위가 다르다. 여러 수신기의 동시 수신이나 겹치는 창을 독립적인 사건으로 합산하지 않는다.

| 자료 | 직접 확인한 규모 | 결과 파일과 역할 |
|---|---:|---|
| [McConville 등, SHiB](https://pmc.ncbi.nlm.nih.gov/articles/PMC6356000/) · [원본](https://github.com/rymc/a-dataset-for-indoor-localization-using-a-smart-home-in-a-box) | 16개 세션, 93,507행 | `shib.csv`, `indoor.sqlite3`. 손목 송신기와 네 방의 고정 수신기. 위치 정답 기반의 주 학습 자료 |
| [López Ruiz·Espinilla, UJALoc-BLE-NLOS](https://doi.org/10.5281/zenodo.19076975) | 비컨 8개, 28지점, 31,978건 | `jaen.csv`. 도면에서 송신 비컨과 수신 지점의 방을 대조한 독립 시험 |
| [Aranda 등, University of Extremadura](https://doi.org/10.5281/zenodo.3927588) | 3개 배치, 유효 수신 1,728,736건 | `uex-*.npz`. 같은 비컨의 여러 송신 설정을 빠짐없이 등록하는 실험 |
| [Yuen 등, University of Victoria](https://doi.org/10.5281/zenodo.10862916) | BLE 4개 층, 원본 604,614행 | `uvic-*.npz`. 여러 AP의 RSSI로 송신 위치를 예측하고 사전 제외를 검증. [비영리 조건](https://creativecommons.org/licenses/by-nc/4.0/) 적용. 중복되는 Wi-Fi 결합본은 제외 |
| [ESIIAB 대학 건물](https://github.com/manwestc/ble-rssi-indoor-localization-dataset) | Xiaomi 폰 1대, 6비컨, 2개 층, 송신 전력 3종 | `albacete.csv`. 메타데이터로 층을 대조해 같은 층과 다른 층 각 25,200건. A·B층 파일과 합본의 일치를 검사하고 한 번만 집계 |
| [Kennedy 등, BBIL](https://github.com/co60ca/BBIL) | 사무실과 실험실 231회, 50,063시점 | `bbil-*.npz`. 원저자의 보간 송신 좌표와 학습·검증·시험 분할을 보존. 수신기 열 누락은 NaN으로 보존 |
| [Yoon 등, CampusRSSI](https://github.com/jinyi-yoon/CampusRSSI) | Wi-Fi 4개 환경, 608,223스캔 | `campus-*.npz`. 실측 AP·수신 좌표. HighObs의 x=8.4m 벽 양쪽을 도면상 y<6.3m에서만 표시. 반대편 475,933쌍. 같은 쪽도 다른 방일 수 있다 |
| [Sansano-Sansano, BLE room location](https://doi.org/10.5281/zenodo.4753189) | 주택 4곳 2,485,951건 | `fixed-house*.npz`. 상시 설치된 비컨을 허용하는 정책의 정상 후보 |
| [UCI 435 대학 도서관](https://archive.ics.uci.edu/dataset/435/ble+rssi+dataset+for+indoor+localization+and+navigation) | 유효 수신 14,509건 | `fixed-library-*.npz`. 위치 미기록분은 분리. 비정상 범위와 미수신 값 제외 |
| [UCI 586 출입구](https://doi.org/10.24432/C5B62T) | 중복 제거 후 10,742건 | `fixed-entrance.npz`. 동일한 두 RSSI 열을 한 번만 센다. 출입구 표시는 수신자 위치이므로 송신원의 안팎 정답에서 제외 |

고정 인프라 파일은 원자료 내 행 번호, 해당 파일에만 유효한 익명 번호, RSSI와 역할을 보관한다. 방별로 등록된 경우에만 정상으로 간주한다. UEx 원자료의 `code`는 배치, 폰, 지점, 비컨, 송신 설정 순이다. -200으로 기록한 미수신 204,040행은 버렸다. CampusRSSI의 벽 쪽 코드 -1은 미판정, 0은 같은 쪽, 1은 반대쪽이다. 수신 위치를 송신 좌표로 뒤집지 않았다.

## A가 사용할 실험 정답

SHiB는 실제 송신자가 머문 방을 기록했다. 이 실험에서는 해당 이동 송신기를 미허용으로 가정한다. 수신기가 있는 방과 같으면 `SAME_ROOM → ANOMALY`, 다르면 `OTHER_ROOM → NORMAL`이다. 두 초에 걸친 원본 정답이 일치하지 않으면 `UNKNOWN`이다. `10-3.csv`에 같은 수신기·시각·순번으로 두 방에 기록된 818건은 전파를 한 번만 세고 충돌하는 정답은 유지했다. 92,689개 고유 수신 기록을 사용했다.

| 분할 | 원본 기준 | 같은 방 | 다른 방 | 불명 | 실제 수신이 있고 정답도 있는 창 |
|---|---|---:|---:|---:|---:|
| train | 교정 참여자 1–7 | 4,292 | 12,876 | 0 | 11,047 |
| dev | 교정 참여자 8–10 | 2,695 | 8,085 | 364 | 7,297 |
| test | 별도 일상생활 기록 1개 | 5,457 | 16,371 | 0 | 12,364 |

`windows` 테이블에는 수신기가 놓친 구간도 포함한 50,140행이 있다. 같은 시각의 네 방이 네 행이다. 수신기 공백은 SQL NULL이며 정답은 그대로 둔다. `observed` 뷰는 유효한 실측과 정답을 모두 요구한다. 참가자 번호, 세션, 방 이름, 좌표, 시간, 라벨은 모델 입력에서 제외한다. 일상생활 기록과 교정 참여자의 신원이 다른지는 확인되지 않았다.

```sql
SELECT split, proxy_label, COUNT(*) AS windows, COUNT(median2) AS received
FROM windows GROUP BY split, proxy_label ORDER BY split, proxy_label;
```

Jaén 자료는 [도면](https://zenodo.org/records/19076975/files/plane.pdf?download=1)에서 수동 지정했다. 비컨 1–8에 대응하는 방별 측정점은 차례로 {16,17}, {23,24}, {26,27,28}, {5,6,7,8,9}, {21,22}, {18,19}, {3,4}, {13,14}다. 경계·통로 등 남은 8지점은 불명이다. 원문 공개 비컨별 표본 합계로 번호 매핑을 검사한다. 같은 방 2,038창, 다른 방 13,276창, 불명 6,204창이다. 고정 비컨의 방 구분 난이도를 보는 별도 시험으로만 쓴다.

## 전처리와 B 호환 범위

SHiB는 2초 폭을 1초씩 옮긴다. 같은 송신원에 대해 현재 2초와 최근 최대 8초의 RSSI 중앙값, 수신 횟수, 사분위 범위와 최댓값을 계산한다. 2초 연속 수신 공백 이전의 자료는 쓰지 않는다. 4대 비교만 다른 수신기의 최강 중앙값과 차이를 추가한다. 단일 수신기 실험에서 다른 수신기는 평가 구간과 정답 확인에만 관여한다.

B 1.0은 스펙트럼 특징 9개를 받는다. 이 SQLite는 C의 별도 오프라인 학습 파일이며 B 테이블에 쓰지 않는다. [승인 전 변경안](../../CONTRACT_CHANGE.md)을 참고한다. 기존 [LOG-a-TEC](../ground_truth/ADAPTIVE.md)의 전력 스펙트럼 처리와 BLE 실험을 합치지 않는다. 여러 송신원이 이미 섞인 전력 행렬에서는 개별 비컨을 지울 수 없다.
