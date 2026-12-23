# 감독관용 안드로이드 앱

카메라로 교실을 비추면 책상을 찾아 구조도를 만들고, 시험 중 확인할 곳을 구조도에 표시한다. 서버가 없어도 `contracts/examples/`를 재생해 볼 수 있다.

[B와 D의 역할 분담](../docs/ROOM_ROUTING.md)을 먼저 확인한다. B는 촬영부터 구조도와 감독관 동선 계산까지 맡는다. D는 카메라 화면, 구조도 수정과 경로 표시를 포함한 UI 전체를 맡는다. 진행 상황은 [작업 목록](../TASKS.md)에서 확인한다. ESP32로 기기를 찾는 작업을 이어받으면 [넘기는 글](../docs/ALL_DEVICES_HANDOFF.md)부터 읽는다.

## 빌드

JDK 17, Android SDK 36, Gradle 8.13이 필요하다. 저장소 루트에서 실행한다.

```bash
gradle -p app :mobile:testDebugUnitTest   # 시험. 화면 그림은 app/mobile/build/screens/에 생긴다
gradle -p app :mobile:installDebug        # 개발용
gradle -p app :mobile:installRelease      # 발표용. 화면이 더 부드럽다
```

책상을 찾는 모델은 변환본에 라이선스 표시가 없어 저장소에 넣지 않았다. [onnx-community/dfine_s_obj365-ONNX](https://huggingface.co/onnx-community/dfine_s_obj365-ONNX)의 `onnx/model.onnx`를 `app/mobile/src/main/assets/dfine_s_obj365.onnx`로 넣는다. 실시간 스캔과 사진 인식 모두 이 파일이 필요하다. 파일이 없으면 줄과 칸을 직접 정한다.

## 실시간 책상 스캔

1. 강의실을 고르고 **실시간 책상 스캔**을 누른다. 이미 있는 구조도를 다시 만들 때는 위쪽의 카메라 그림을 누른다. 처음에는 카메라 권한을 허용하고, 안내가 뜨면 AR용 Google Play 서비스를 설치한다.
2. 교탁에서 휴대폰을 가로로 들고 앞줄을 비춘다. 화면의 안내대로 천천히 돌리고, 멀어서 안 보이는 줄은 걸어 들어가며 비춘다. 추적이 끊기면 잠시 멈추고 방금 본 곳을 다시 비춘다.
3. **구조도 만들기**를 누르면 편집 화면에 새 배치가 열린다. 빠진 책상과 통로를 확인한 뒤 저장한다. 새 배치에 센서 좌표를 표시하려면 두 기준점을 다시 입력한다.
4. AR을 쓸 수 없으면 사진 세 장으로 찾거나 줄과 칸을 직접 정한다.

휴대폰의 자리는 [ARCore가 장면마다 주는 카메라 위치와 방향](https://developers.google.com/ar/reference/java/com/google/ar/core/Camera)으로 잰다. 찾은 책상은 방 안의 자리(m)로 기억해 두었다가, 카메라 장면과 그 장면이 찍힌 순간의 위치로 함께 그린다. 그래서 걸어 다녀도 표시가 책상에서 밀리지 않는다. 인터넷과 유료 API는 쓰지 않고, 일반 앱은 스캔 화면을 녹화하지 않는다.

개발용으로 설치하면 앱 목록에 "실시간 인식 시험"이 따로 보인다. 켜 있는 동안 카메라 장면과 센서를 앱 전용 폴더의 `files/live/`에 모두 담고, 담은 것은 책상 앞에서 똑같이 다시 볼 수 있다. 얼굴이 나올 수 있으니 저장소에 올리지 말고, 다 쓰면 지운다.

```bash
adb shell am start -n com.nyangi.proctor/.debug.LiveTrialActivity --es play <scene.mp4의 경로>
```

실기기에서 비교할 때는 같은 교실과 휴대폰으로 제자리 회전과 옆걸음을 따로 시험한다. 앞줄과 뒷줄 책상 모서리에서 표시가 얼마나 어긋나는지, 멈춘 뒤 제자리로 돌아오는 데 얼마나 걸리는지, 같은 책상을 두 번 세는지 확인한다. `RoomProjectionTest`와 `LiveMapTest`는 가상의 책상으로 계산만 보므로 실제 추적 오차나 지연 시간은 재지 않는다.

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
| `live/` | 카메라를 비추는 동안 책상을 찾아 그 위에 칸을 깔고 구조도로 묶기 |
| `capture/`, `detect/`, `layout/` | 사진 촬영, 책상 찾기 모델, 사진에서 찾은 책상을 줄과 칸으로 묶기 |
| `ui/` | 화면. 디자인 기준은 `DESIGN.md` |

## 위치 표시

E의 좌표를 구조도에 그리려면 교실 준비 화면에 두 책상의 가운데 위치(m)를 넣는다. A줄 첫 칸 책상과 맨 뒷줄 마지막 칸 책상이고, 센서 좌표를 잴 때 쓴 원점과 축을 그대로 쓴다. 넣지 않으면 `location_hint`의 구역만 표시한다.
