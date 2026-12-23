# C · 공개 실측 RF 재생

공개 전력 행렬에서 2초 창을 1초씩 옮기며 특징을 계산한다. `measurements.jsonl`은 정답 필드가 없는 C 내부 측정 캐시다. 학습·평가·모델 재생에 직접 사용하지 않는다. B에는 [검토를 거친 지속 송신 정답 1,127개](../ground_truth/README.md)만 내보낸다.

## 입력과 결과

| 측정 원본 | 실제 수집 내용 | 입력 행 | 2초 창 | 목적 |
|---|---|---:|---:|---|
| `public-wss24-replay` | 선전대학교 연구실과 선전 공항 T3의 B·D·E·G·라운지. 2.4 GHz, Ellisys BV1, 100 μs 간격 | 6 × 150,000 | 84 | 실내 RF 활동 비교와 단일 세션 재생 |
| `public-nist-lte-replay` | NASA Langley에서 단말 상향 전송을 실측한 100 kb/s와 20,000 kb/s 파일. 1,745 MHz 중심 | 2 × 30,000 | 2 | LTE 전력이 다른 두 조건의 특징 확인 |
| `public-logatec-replay` | 유럽 도시 옥상의 868 MHz 대역에서 24시간 측정한 192 kHz 폭, 1,024개 열, 초당 약 5개 관측 | 426,328 | 80,231 | 장시간 처리·공백·DB 일괄 저장 검사 |

9개 세션의 유효 측정 창은 총 80,317개다. LOG-a-TEC 후보 86,399개 중 긴 공백 5,074개, 지나치게 짧은 간격 1,083개, 비어 있는 전반 또는 후반 11개를 제외했다.

### 자료별 해석과 출처

- **Wireless Signal Strength on 2.4GHz dataset (WSS24)** © Shenzhen University 2021. [제공자 지정 출처](https://github.com/postman511/Wireless-Signal-Strength-on-2.4GHz-WSS24-dataset) · [사용한 공개 CSV와 이용 조건](https://github.com/ttwang-szu/Wireless-Signal-Strength-on-2.4GHz-WSS24-dataset/tree/e455cf1711ad8da036b7a75729a505cfe8dff586). 공개된 small batch 6개는 각각 15초다. 설명의 전체 대역 2401–2483 MHz를 명목상 범위로만 사용한다. 파일은 `Time` 외에 0~78의 79열이므로 83열로 확장하지 않는다. 정확한 열별 중심 주파수와 송신 기술은 추정하지 않는다. 연구실 파일의 `active_bin_ratio`는 14개 창 모두 1이었다. 이 특징 하나만으로는 연구실 기록의 변화를 구분할 수 없다.
- **NIST, [In-Situ Captures of AWS-1 LTE](https://doi.org/10.18434/mds2-2413)** · [자료 명세](https://data.nist.gov/od/id/mds2-2413) · [NIST 이용 조건](https://www.nist.gov/open/license). `SingleUE/S100a.zip`과 `S20000a.zip`의 설정과 dBm 단위 `_periodogram.csv`를 사용한다. ADC 원시값의 임의 보정은 없다. 3,072열 중 수집 폭 36 MHz 안의 15 kHz 열 2,400개를 선택했다. 실제 시간 열은 1초에 15,000행으로 설정의 2초와 일치한다. 두 기록이 각각 2초라서 각 1개 창만 나온다. LTE 속도를 시험 이상 라벨로 쓰지 않는다.
- **[LOG-a-TEC](https://log-a-tec.eu/datasets.html)** © SensorLab, Jožef Stefan Institute 2019. Gale 외, *Automatic Detection of Wireless Transmissions*, IEEE Access 2020. [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/). 이 자료에서 변환한 특징에도 같은 조건을 적용한다. 대역 표기는 유럽 SRD 863–870 MHz 범위를 쓴다. 실제 관측 폭은 192 kHz이며 공개 자료에서 정확한 중심 주파수를 확인할 수 없었다. 전송 발생 라벨을 부정행위로 해석하지 않는다. 약 200 ms 시간 해상도로 짧은 패킷의 길이를 확정할 수 없다.
- [추가 BLE 로그 2종](../studies/README.md)은 관측 공백과 RSSI 변동 검사에 쓴다. 시간·주파수 전력 행렬이 없어 B의 9개 특징 데이터셋에 넣지 않았다. [NIST의 2.4·5 GHz Wi-Fi·Bluetooth](https://doi.org/10.18434/mds2-2731)는 개별 기록이 1초여서 독립 파일을 이어 붙이지 않았다.

## 실행

C 루트에서 실행한다. 원본은 Git 외부에 둔다. SHA-256을 검사하며 캐시가 있으면 `--fetch`를 생략한다.

```bash
D="$(mktemp -d)"
mkdir -p "$D/a"
git fetch origin c/rf-model
git archive FETCH_HEAD | tar -xf - -C "$D/a"
python3 -m venv "$D/venv"
source "$D/venv/bin/activate"
python -m pip install -r preprocessing/public_rf/requirements.txt
python -m preprocessing.public_rf build all --fetch --raw "$D/raw" --out "$D/out" \
    --schema "$D/a/contracts/model.feature-window.schema.json"
PUBLIC_RF_RAW="$D/raw" PUBLIC_RF_OUT="$D/out" python -m unittest preprocessing.public_rf.test_public_rf
```

`publish`는 별도로 검토한 이진 라벨이 있는 입력만 허용하며 캐시 파일 자체를 업로드하지 않는다. LOG-a-TEC은 [B 학습 DB 빌드](../ground_truth/ADAPTIVE.md)를 사용한다.

## 9개 특징 계산

입력은 측정된 dBm 셀이다. 각 파일의 첫 유효 2초 창에서 전체 셀 중앙값에 15 dB를 더한 점유 기준을 정해 해당 파일 내에서 고정한다. 이는 C의 재생용 설정이다. 첫 구간 오염과 센서별 차이에 민감하므로 파일 간 점유율을 절대적인 활동량처럼 비교하지 않는다.

| 이름 | 계산 |
|---|---|
| `mean_rssi_dbm`, `max_rssi_dbm` | 선형 mW로 바꿔 평균한 뒤 dBm으로 환산한 값과 관측 최댓값 |
| `noise_floor_dbm` | 해당 창의 전체 셀 10백분위 추정치 |
| `occupancy_ratio`, `active_bin_ratio` | 기준을 넘은 셀 비율과 한 번이라도 넘은 주파수 열 비율 |
| `spectral_entropy` | 주파수별 평균 선형 전력을 확률화한 Shannon 엔트로피를 log(열 수)로 나눈 값 |
| `burst_count` | 한 열 이상이 기준을 넘으면 활성으로 두고, 창 안에서 실제로 관측한 비활성→활성 전환만 계산 |
| `mean_burst_ms` | 활성 표본부터 다음 관측까지의 시간 합을 창 안의 활성 구간 수로 나눈 값. 양끝은 잘라서 포함한다. 관측이 정상이고 활성 구간이 전혀 없을 때만 0이다. |
| `rssi_delta_db` | 뒤 1초 평균 전력과 앞 1초 평균 전력의 dB 차이 |

규칙적인 CSV는 원본 시간축과 기대 간격을 대조한다. LOG-a-TEC은 각 1초에 실측이 있어야 하며, 연속 간격이 명목 주기의 절반보다 짧거나 경계를 포함한 공백이 1.5배를 넘으면 그 창을 버린다. 스펙트럼에서 추정한 활성 시간은 개별 단말의 패킷 길이나 검색 행동을 뜻하지 않는다.
