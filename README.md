# 사진 백업

집 안의 와이파이로 휴대폰 사진·동영상을 PC에 백업하는 프로그램입니다.
인터넷(클라우드)을 거치지 않고, 같은 공유기에 연결된 휴대폰에서 PC로 바로 보냅니다.

| 폴더 | 내용 |
|---|---|
| [`app`](app) | 휴대폰 앱 (Android 13 이상) |
| [`pc-program`](pc-program) | PC 프로그램 (Windows 10/11, 64비트) |

## 이렇게 동작합니다

- **원본은 절대 건드리지 않습니다.** 앱과 PC 프로그램 모두 휴대폰의 사진과 PC의 백업 파일을 지우거나 바꾸지 않습니다. 전송이 중간에 끊겨 남은 미완성 임시 파일만 정리합니다.
- **전체 백업**: 휴대폰의 사진·동영상 중 PC에 없는 것만 보냅니다. PC에서 지운 파일은 다시 보내지 않습니다.
- **선택 백업**: 사진을 골라서 보냅니다.
- PC에는 `저장 위치 › 기기 이름 › 연도 › 월` 폴더로 저장됩니다. 여러 휴대폰을 한 PC에 등록할 수 있습니다.
- 휴대폰과 PC는 암호화된 연결(HTTPS)로 통신하며, 처음 한 번 PC에 표시되는 6자리 숫자(PIN)로 등록합니다.
- 화면을 끄거나 다른 앱을 써도 백업은 계속되고, 끊기면 다음 백업 때 이어서 보냅니다.

## 설치

[Releases](https://github.com/SeA9612/home-photo-backup/releases/latest)에서 최신 파일을 받습니다.

### PC 프로그램

1. `PhotoBackupPC-버전.exe`를 받아 원하는 폴더(예: `문서\사진 백업`)에 두고 실행합니다. 설치 과정은 없습니다.
   - 코드 서명이 없어 처음 실행할 때 Windows가 경고(SmartScreen)를 띄울 수 있습니다. '추가 정보 › 실행'을 누르세요.
   - Windows 방화벽이 묻으면 '개인 네트워크' 접근을 허용하세요.
2. '저장 위치'를 정합니다.
3. 창을 닫아도 트레이에서 계속 실행됩니다. 윈도우를 켤 때 자동으로 실행됩니다(설정에서 끌 수 있음).

### 휴대폰 앱

1. 휴대폰에서 `PhotoBackup-버전.apk`를 받아 설치합니다.
   - 스토어 밖에서 설치하므로 '출처를 알 수 없는 앱 설치'를 허용해야 합니다.
   - 갤럭시는 '설정 › 보안 및 개인정보 보호 › 자동 차단'이 켜져 있으면 설치가 막힙니다. 설치할 때만 잠시 끄세요.
2. 앱을 열면 같은 공유기의 PC를 찾습니다. 찾지 못하면 PC 프로그램 창에 보이는 주소를 직접 입력하세요.
3. PC 프로그램에서 '기기 추가'를 누르고, 표시된 6자리 숫자를 앱에 입력합니다.

## 업데이트

앱은 '설정 › 앱 업데이트', PC 프로그램은 '설정 › 프로그램 업데이트'에서 **최신 정보 가져오기**를 누르면 새 버전이 있는지 확인합니다.
누를 때만 GitHub에 접속하며, 새 버전이 있을 때만 **업데이트** 버튼이 켜집니다.
업데이트해도 백업 파일, 저장 위치, 등록 정보는 그대로 남습니다.

앱과 PC 프로그램의 통신 방식이 서로 맞지 않으면 어느 쪽을 업데이트해야 하는지 앱 화면에 안내합니다.

## 직접 빌드하기

- 휴대폰 앱: [app/README.md](app/README.md)
- PC 프로그램: [pc-program/README.md](pc-program/README.md)

### 새 버전 배포 순서

1. 버전을 올립니다: `app/build.gradle.kts`의 `appVersion`, `pc-program/Directory.Build.props`의 `Version` (둘을 같은 값으로).
2. 앱 배포 파일: `app` 폴더에서 `.\gradlew.bat assembleRelease` → `app/build/outputs/apk/release/PhotoBackupApp-release.apk`
   - 서명 키 파일이 없으면 `-unsigned.apk`가 나오며 이 파일은 설치되지 않습니다.
   - 서명 키는 저장소에 올리지 않고 `%USERPROFILE%\.photobackup-signing`에 따로 둡니다. **키를 잃어버리면 기존 앱 위에 업데이트할 수 없으니 따로 백업해 두세요.**
3. PC 배포 파일: `pc-program` 폴더에서 한 파일짜리 실행 파일을 만듭니다(아래 명령, [pc-program/README.md](pc-program/README.md) 참고).
4. GitHub에 `v버전` 태그로 릴리스를 만들고 두 파일을 `PhotoBackup-버전.apk`, `PhotoBackupPC-버전.exe` 이름으로 올립니다.
   앱과 PC 프로그램은 최신 릴리스에서 이 이름으로 파일을 찾습니다.

## 사용한 것

- 글꼴: [나눔스퀘어라운드](https://hangeul.naver.com) (NAVER, SIL Open Font License 1.1) — `app/FONT-LICENSE.txt`, `pc-program/src/PhotoBackup.Pc/Fonts/OFL.txt`
- 아이콘 모양: Material Symbols (Google, Apache License 2.0)
