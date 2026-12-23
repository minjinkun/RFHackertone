# 감독관용 안드로이드 앱

교실 사진으로 책상 구조도를 만들고, 시험 중 확인할 곳을 구조도에 표시한다. 서버가 없어도 `contracts/examples/`를 재생해 볼 수 있다.

[B와 D의 역할 분담](../docs/ROOM_ROUTING.md)을 먼저 확인한다. B는 촬영부터 구조도와 감독관 동선 계산까지 맡는다. D는 카메라 화면, 구조도 수정과 경로 표시를 포함한 UI 전체를 맡는다. 인수 시점에는 `MainActivity.kt`가 `NoCamera`와 `NoRecognizer`를 사용한다. 실제 구현 연결과 동선 기능은 [작업 목록](../TASKS.md)에서 진행 상황을 확인한다.

## 빌드

JDK 17, Android SDK 36, Gradle 8.13이 필요하다. 저장소 루트에서 실행한다.

```bash
gradle -p app :mobile:testDebugUnitTest   # 시험. 화면 그림은 app/mobile/build/screens/에 생긴다
gradle -p app :mobile:installDebug        # 개발용
gradle -p app :mobile:installRelease      # 발표용. 화면이 더 부드럽다
```

책상을 찾는 모델은 변환본에 라이선스 표시가 없어 저장소에 넣지 않았다. [onnx-community/dfine_s_obj365-ONNX](https://huggingface.co/onnx-community/dfine_s_obj365-ONNX)의 `onnx/model.onnx`를 `app/mobile/src/main/assets/dfine_s_obj365.onnx`로 넣는다. 없으면 사진 인식만 안 되고, 줄과 칸을 직접 정해서 쓸 수 있다.

## 서버 연결

앱에서 서버 주소를 넣는다. 포트를 안 적으면 8000이다. `app/mobile/src/main/assets/server.txt`에 주소를 한 줄 적고 빌드하면 묻지 않고 바로 연결한다. 앱에서 직접 넣은 주소가 있으면 그 주소가 먼저다. 서버에 인증이 없으므로 이 파일은 저장소에 올리지 않는다.

- **USB:** `adb reverse tcp:8000 tcp:8000`을 실행하고 앱에 `localhost`를 넣는다. 서버를 밖에 열지 않아도 된다.
- **같은 와이파이:** 서버를 `--host 0.0.0.0`으로 켜고 PC의 주소를 넣는다. 인증이 없어서 같은 네트워크의 누구나 볼 수 있다.

서버에 연결하면 저장해 둔 교실 구조도를 다른 감독관과 나눠 쓴다. 서버를 `--demo` 없이 켜야 껐다 켜도 교실이 남는다. 서버가 없어도 이 휴대폰에는 저장된다.

실제 서버와 붙여 보는 시험은 서버를 `--demo`로 켜고 주소를 줄 때만 돈다.

```bash
RF_SERVER=localhost:8000 gradle -p app :mobile:testDebugUnitTest --tests '*TeamServerTest' --tests '*RoomSharingTest'
```

## 구조

| 폴더 (`mobile/src/main/kotlin/com/nyangi/proctor/`) | 내용 |
|---|---|
| `core/` | 화면과 데이터가 함께 쓰는 형식, 화면용 예시 |
| `data/` | 규격 1.0 읽기, 규격대로 합치기, 서버 연결, 예시 재생 |
| `place/` | 이벤트마다 구조도 어디를 표시할지 정하기 |
| `capture/`, `detect/`, `layout/` | 촬영, 책상 찾기, 줄과 칸으로 묶기 |
| `ui/` | 화면. 디자인 기준은 `DESIGN.md` |

## 위치 표시

E의 좌표를 구조도에 그리려면 교실 준비 화면에 두 책상의 가운데 위치(m)를 넣는다. A줄 첫 칸 책상과 맨 뒷줄 마지막 칸 책상이고, 센서 좌표를 잴 때 쓴 원점과 축을 그대로 쓴다. 넣지 않으면 `location_hint`의 구역만 표시한다.
