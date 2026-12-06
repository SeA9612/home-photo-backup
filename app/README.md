# 휴대폰 앱 (Android)

사진 백업 안드로이드 앱. PC 프로그램 코드는 [`../pc-program`](../pc-program)에 있다.

- Android 13 이상 (minSdk 33), Kotlin, Jetpack Compose
- 앱 ID: `com.homephotobackup.app` — 첫 배포 뒤에는 바꾸면 기존 앱 위에 업데이트할 수 없다.

## 폴더

| 위치 | 내용 |
|---|---|
| `src\main\java\...\net` | PC 검색(UDP), PC 통신(HTTPS), 인증서 지문 확인 |
| `src\main\java\...\data` | 등록한 PC 정보, 사진 목록, 권한, 백업할 폴더 설정 |
| `src\main\java\...\backup` | 전체·선택 백업, 백그라운드 전송, 메인 화면 백업 현황 |
| `src\main\java\...\update` | GitHub 릴리스에서 새 버전 확인·설치 |
| `src\main\java\...\ui` | 화면과 화면 상태 |

## 빌드와 설치

`app` 폴더에서 실행한다. JDK는 Android Studio에 들어 있는 것을 쓴다.

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
```

```powershell
.\gradlew.bat assembleDebug
```

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r build\outputs\apk\debug\PhotoBackupApp-debug.apk
```

## 배포용 APK 만들기

```powershell
.\gradlew.bat assembleRelease
```

결과: `build\outputs\apk\release\PhotoBackupApp-release.apk`
(서명 키 파일이 없으면 `PhotoBackupApp-release-unsigned.apk`가 만들어지는데, 이 파일은 설치되지 않으니 배포하지 않는다.)

- 서명 키는 저장소에 올리지 않는다. `%USERPROFILE%\.photobackup-signing\keystore.properties`(storeFile, storePassword, keyAlias, keyPassword)가 있으면 그 키로 서명한다.
- 이미 배포한 앱 위에 업데이트하려면 **같은 키**로 서명해야 한다. 키를 잃어버리면 앱을 지우고 새로 설치해야 하므로 따로 백업해 둔다.
- 버전은 `build.gradle.kts`의 `appVersion` 한 곳만 바꾼다(versionCode는 자동 계산).

## 가상 휴대폰에서 시험할 때

- 가상 휴대폰은 PC 안쪽의 별도 네트워크에 있어 **자동 검색이 되지 않는다.**
- 주소 직접 입력에 `10.0.2.2`를 넣으면 같은 PC의 PC 프로그램에 연결된다.
