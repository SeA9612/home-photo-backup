# PC 프로그램

윈도우용 사진 백업 수신 프로그램. 휴대폰 앱 코드는 [`../app`](../app)에 있다.

- Windows 10/11 64비트, C# / .NET 10 / WPF
- 실행 파일 이름: `PhotoBackupPC.exe` (배포 파일은 `PhotoBackupPC-버전.exe`. 이름을 바꿔도 동작하고 업데이트된다)

## 폴더

| 폴더 | 내용 |
|---|---|
| `src\PhotoBackup.Core` | 핵심 기능: 설정, 기기 등록, PIN, 인증서, PC 검색 응답, 통신 서버, 백업 저장·기록 |
| `src\PhotoBackup.Pc` | 화면(WPF), 트레이, 자동 실행, 업데이트 |

## 빌드와 실행

`pc-program` 폴더에서 실행한다. [.NET 10 SDK](https://dotnet.microsoft.com/download)가 필요하다.

```powershell
dotnet build PhotoBackup.Pc.sln
```

```powershell
dotnet run --project src\PhotoBackup.Pc
```

## 배포 파일 만들기

.NET이 설치되지 않은 PC에서도 실행되도록 한 파일짜리 실행 파일을 만든다. 프로그램 안의 업데이트 기능도 이 형태일 때만 동작한다.

```powershell
dotnet publish src\PhotoBackup.Pc -c Release -r win-x64 --self-contained -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -p:EnableCompressionInSingleFile=true -o publish
```

`publish\PhotoBackupPC.exe`를 `PhotoBackupPC-버전.exe` 이름으로 GitHub 릴리스에 올린다.

## 데이터 위치

설정·등록 기기·인증서·백업 기록은 `%LOCALAPPDATA%\PhotoBackup`에 저장한다. 백업 저장 위치와는 별개라, 저장 위치를 바꾸거나 업데이트해도 유지된다.
시험할 때는 환경 변수 `PHOTOBACKUP_DATA_DIR`로 다른 폴더를 쓸 수 있다(이때는 윈도우 자동 실행 등록을 하지 않는다).
