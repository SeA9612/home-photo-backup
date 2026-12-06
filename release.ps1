<#
.SYNOPSIS
새 버전을 배포한다: 버전 올리기 → 휴대폰 앱·PC 프로그램 빌드 → RELEASE_NOTES.md 갱신(최신 버전 교체 + 버전별 기록 추가)
→ 커밋·푸시 → GitHub 릴리스(설치 파일 두 개 첨부).

.DESCRIPTION
- 저장소 최상위에서 실행한다. Windows PowerShell 5.1 이상.
- 필요한 것: git, gh(GitHub CLI, 로그인됨), .NET 10 SDK, Android Studio(JDK), 서명 키(%USERPROFILE%\.photobackup-signing\keystore.properties).
- 휴대폰 앱과 PC 프로그램은 항상 같은 버전 번호로 함께 배포한다.
- 실패하면 바꾼 파일(버전 번호, RELEASE_NOTES.md)을 원래대로 되돌린다. 커밋·푸시한 뒤에 실패하면 되돌리지 않고 남은 단계를 알려 준다.

.PARAMETER Version
새 버전(예: 0.1.5). 지금 버전보다 커야 한다.

.PARAMETER NotesFile
이번 버전의 릴리스 노트(마크다운). 제목 없이 본문만 쓰고, 항목 제목은 '### '로 쓴다. 예:
    통신 버전: 1

    ### 휴대폰 앱 — 수정
    - ...

    ### PC 프로그램
    - 바뀐 기능이 없습니다. 휴대폰 앱과 버전 번호를 맞추기 위한 버전 패치입니다.
시험하려고 만든 버전이면 본문에 '테스트를 위한 버전 패치'라고 적는다.

.PARAMETER DryRun
빌드와 릴리스 노트 미리 보기까지만 하고, 바꾼 파일은 되돌린다(커밋·푸시·릴리스 없음).

.PARAMETER CommitTrailer
커밋 메시지 끝에 붙일 줄(선택. 예: Co-Authored-By: ...).

.EXAMPLE
.\release.ps1 -Version 0.1.5 -NotesFile ..\notes-0.1.5.md -DryRun

.EXAMPLE
.\release.ps1 -Version 0.1.5 -NotesFile ..\notes-0.1.5.md
#>
param(
    [Parameter(Mandatory = $true)][string]$Version,
    [Parameter(Mandatory = $true)][string]$NotesFile,
    [switch]$DryRun,
    [string]$CommitTrailer = ''
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$Repo = 'SeA9612/home-photo-backup'
$Root = $PSScriptRoot
$Utf8 = New-Object System.Text.UTF8Encoding($false)   # BOM 없는 UTF-8

$GradleFile = Join-Path $Root 'app\build.gradle.kts'
$PropsFile = Join-Path $Root 'pc-program\Directory.Build.props'
$NotesDoc = Join-Path $Root 'RELEASE_NOTES.md'
$ApkOut = Join-Path $Root 'app\build\outputs\apk\release\PhotoBackupApp-release.apk'
$SigningProps = Join-Path $env:USERPROFILE '.photobackup-signing\keystore.properties'
$LatestStart = '<!-- LATEST:START -->'
$LatestEnd = '<!-- LATEST:END -->'
$HistoryStart = '<!-- HISTORY:START -->'

function Read-Text([string]$Path) { [IO.File]::ReadAllText($Path, $Utf8) }
function Write-Text([string]$Path, [string]$Text) { [IO.File]::WriteAllText($Path, $Text, $Utf8) }
function Stop-Release([string]$Message) { throw "중단: $Message" }
function Write-Step([string]$Message) { Write-Host ""; Write-Host "== $Message" -ForegroundColor Cyan }

# 외부 명령을 실행하고, 실패(종료 코드 0이 아님)하면 멈춘다.
# (외부 명령이 경고를 오류 출력으로 내보내도 멈추지 않도록, 실행하는 동안만 오류 처리를 느슨하게 한다.)
function Invoke-Checked([string]$What, [scriptblock]$Command) {
    $saved = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { & $Command }
    finally { $ErrorActionPreference = $saved }
    if ($LASTEXITCODE -ne 0) { Stop-Release "$What 실패 (종료 코드 $LASTEXITCODE)" }
}

function Get-Match([string]$Text, [string]$Pattern, [string]$What) {
    $m = [regex]::Match($Text, $Pattern)
    if (-not $m.Success) { Stop-Release "$What 을(를) 찾지 못했습니다." }
    return $m
}

# 문자열 안의 한 구간을 바꾼다($ 같은 특수 문자가 들어 있어도 그대로).
function Set-Section([string]$Text, [string]$Start, [string]$End, [string]$NewInner) {
    $i = $Text.IndexOf($Start)
    $j = $Text.IndexOf($End)
    if ($i -lt 0 -or $j -lt $i) { Stop-Release "RELEASE_NOTES.md에서 '$Start' ~ '$End' 구간을 찾지 못했습니다." }
    return $Text.Substring(0, $i + $Start.Length) + "`n" + $NewInner + "`n" + $Text.Substring($j)
}

# 코드 블록(```) 밖의 마크다운 제목 줄에 함수를 적용한다.
function Get-HeadingLines([string]$Text) {
    $inFence = $false
    $result = @()
    $lines = $Text -split "`n"
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match '^\s*```') { $inFence = -not $inFence; continue }
        if (-not $inFence -and $lines[$i] -match '^(#{1,6}) ') { $result += $i }
    }
    return ,$result
}

$originals = @{}
$committed = $false
$pushed = $false
$released = $false
$failed = $false
$outDir = Join-Path ([IO.Path]::GetTempPath()) "photobackup-release-$Version"
$apkAsset = $null; $exeAsset = $null; $releaseNotes = $null; $commit = $null

# 노트 파일 경로는 저장소로 옮겨 가기 전에(부른 곳 기준으로) 확정한다.
if (Test-Path -LiteralPath $NotesFile) { $NotesFile = (Resolve-Path -LiteralPath $NotesFile).Path }
Push-Location $Root

try {
    # ---------- 1. 확인 ----------
    Write-Step "1/7 확인"
    if ($Version -notmatch '^(\d+)\.(\d+)\.(\d+)$') { Stop-Release "버전은 0.1.5 같은 형식이어야 합니다: $Version" }
    # 앱의 versionCode는 a*10000 + b*100 + c 라서 둘째·셋째 자리는 99까지만 쓸 수 있다.
    if ([int]$Matches[2] -gt 99 -or [int]$Matches[3] -gt 99) { Stop-Release "버전의 둘째·셋째 숫자는 99 이하여야 합니다: $Version" }
    if (-not (Test-Path -LiteralPath $NotesFile)) { Stop-Release "릴리스 노트 파일이 없습니다: $NotesFile" }
    # 메모장 등에서 쓴 줄 끝(CRLF)을 LF로 맞춘다.
    $notesBody = ((Read-Text $NotesFile) -replace "`r`n?", "`n").Trim()
    if ($notesBody.Length -eq 0) { Stop-Release "릴리스 노트 파일이 비어 있습니다." }
    if ($notesBody.Contains([string][char]0xFFFD)) { Stop-Release "릴리스 노트 파일을 UTF-8로 읽지 못했습니다(글자 깨짐). UTF-8로 저장해 주세요." }
    $noteLines = $notesBody -split "`n"
    foreach ($i in (Get-HeadingLines $notesBody)) {
        if ($noteLines[$i] -match '^#{1,2} ') { Stop-Release "릴리스 노트의 항목 제목은 '### '로 써 주세요(제목 '#', '##'은 스크립트가 붙입니다): $($noteLines[$i])" }
    }

    foreach ($tool in 'git', 'gh', 'dotnet') {
        if (-not (Get-Command $tool -ErrorAction SilentlyContinue)) { Stop-Release "$tool 명령을 찾지 못했습니다." }
    }
    if (-not (Test-Path $SigningProps)) { Stop-Release "서명 키 설정이 없습니다: $SigningProps (없으면 설치할 수 없는 APK가 만들어집니다)" }

    $gradle = Read-Text $GradleFile
    $props = Read-Text $PropsFile
    $notesText = Read-Text $NotesDoc
    $appVersion = (Get-Match $gradle 'val appVersion = "([^"]+)"' 'app/build.gradle.kts의 appVersion').Groups[1].Value
    $pcVersion = (Get-Match $props '<Version>([^<]+)</Version>' 'Directory.Build.props의 Version').Groups[1].Value
    if ($appVersion -ne $pcVersion) { Stop-Release "앱($appVersion)과 PC 프로그램($pcVersion)의 버전이 다릅니다. 먼저 맞춰 주세요." }
    if ([version]$Version -le [version]$appVersion) { Stop-Release "새 버전($Version)이 지금 버전($appVersion)보다 커야 합니다." }
    foreach ($marker in $LatestStart, $LatestEnd, $HistoryStart) {
        if (-not $notesText.Contains($marker)) { Stop-Release "RELEASE_NOTES.md에 '$marker' 표시가 없습니다." }
    }

    $branch = (git rev-parse --abbrev-ref HEAD).Trim()
    if ($branch -ne 'main') { Stop-Release "main 브랜치에서 실행해 주세요(지금: $branch)." }
    if (git tag -l "v$Version") { Stop-Release "태그 v$Version 이(가) 이미 있습니다." }
    $dirty = git status --porcelain
    if ($dirty) {
        if ($DryRun) { Write-Host "경고: 커밋하지 않은 변경이 있습니다(미리 보기라 계속합니다)." -ForegroundColor Yellow }
        else { Stop-Release "커밋하지 않은 변경이 있습니다. 먼저 커밋해 주세요.`n$($dirty -join "`n")" }
    }
    if (-not $DryRun) {
        Invoke-Checked "GitHub 로그인 확인(gh auth status)" { gh auth status *> $null }
        Invoke-Checked "원격 저장소 최신 내용 받기" { git fetch -q origin main }
        $behind = (git rev-list --count HEAD..origin/main).Trim()
        if ($behind -ne '0') { Stop-Release "원격 main에 받지 않은 커밋이 $behind 개 있습니다. 먼저 git pull 해 주세요." }
    }
    Write-Host "지금 버전 $appVersion → 새 버전 $Version$(if ($DryRun) { ' (미리 보기)' })"

    # ---------- 2. 버전 올리기 ----------
    Write-Step "2/7 버전 올리기"
    $originals[$GradleFile] = $gradle
    $originals[$PropsFile] = $props
    $originals[$NotesDoc] = $notesText
    Write-Text $GradleFile ($gradle.Replace("val appVersion = `"$appVersion`"", "val appVersion = `"$Version`""))
    Write-Text $PropsFile ($props.Replace("<Version>$appVersion</Version>", "<Version>$Version</Version>"))

    # ---------- 3. 휴대폰 앱 빌드 ----------
    Write-Step "3/7 휴대폰 앱 빌드 (assembleRelease)"
    if (-not $env:JAVA_HOME) {
        $jbr = 'C:\Program Files\Android\Android Studio\jbr'
        if (-not (Test-Path $jbr)) { Stop-Release "JAVA_HOME이 없고 Android Studio JDK($jbr)도 찾지 못했습니다." }
        $env:JAVA_HOME = $jbr
    }
    # 지난 빌드 결과를 지워, 같은 버전을 다시 만들 때도(미리 보기 뒤 등) 새로 만들게 한다.
    $apkDir = Split-Path $ApkOut
    foreach ($old in $ApkOut, (Join-Path $apkDir 'PhotoBackupApp-release-unsigned.apk'), (Join-Path $apkDir 'output-metadata.json')) {
        if (Test-Path $old) { Remove-Item -Force $old }
    }
    Push-Location (Join-Path $Root 'app')
    try { Invoke-Checked "휴대폰 앱 빌드" { .\gradlew.bat assembleRelease -q } }
    finally { Pop-Location }
    if (-not (Test-Path $ApkOut)) {
        if (Test-Path (Join-Path $apkDir 'PhotoBackupApp-release-unsigned.apk')) { Stop-Release "서명되지 않은 APK만 만들어졌습니다. 서명 키 설정($SigningProps)을 확인해 주세요." }
        Stop-Release "APK가 만들어지지 않았습니다($ApkOut)."
    }
    $meta = Join-Path $apkDir 'output-metadata.json'
    if (Test-Path $meta) {
        $apkVersion = ((Read-Text $meta) | ConvertFrom-Json).elements[0].versionName
        if ($apkVersion -ne $Version) { Stop-Release "만든 APK의 버전($apkVersion)이 $Version 과(와) 다릅니다." }
    }

    # ---------- 4. PC 프로그램 빌드 ----------
    Write-Step "4/7 PC 프로그램 빌드 (한 파일짜리 실행 파일)"
    if (Test-Path $outDir) { Remove-Item -Recurse -Force $outDir }
    $publishDir = Join-Path $outDir 'publish'
    Invoke-Checked "PC 프로그램 빌드" {
        dotnet publish (Join-Path $Root 'pc-program\src\PhotoBackup.Pc') -c Release -r win-x64 --self-contained `
            -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -p:EnableCompressionInSingleFile=true `
            -p:DebugType=None -o $publishDir -v quiet -nologo
    }
    $exe = Join-Path $publishDir 'PhotoBackupPC.exe'
    if (-not (Test-Path $exe)) { Stop-Release "PhotoBackupPC.exe가 만들어지지 않았습니다." }
    $exeVersion = (Get-Item $exe).VersionInfo.ProductVersion
    if ($exeVersion -ne $Version) { Stop-Release "만든 PC 프로그램의 버전($exeVersion)이 $Version 과(와) 다릅니다." }

    $assetDir = Join-Path $outDir 'assets'
    New-Item -ItemType Directory -Force $assetDir | Out-Null
    $apkAsset = Join-Path $assetDir "PhotoBackup-$Version.apk"
    $exeAsset = Join-Path $assetDir "PhotoBackupPC-$Version.exe"
    Copy-Item $ApkOut $apkAsset
    Copy-Item $exe $exeAsset

    # ---------- 5. 릴리스 노트 갱신 ----------
    Write-Step "5/7 RELEASE_NOTES.md 갱신 (최신 버전 교체, 버전별 기록 추가)"
    $date = Get-Date -Format 'yyyy-MM-dd'
    $latest = "## 최신 버전: $Version ($date)`n`n$notesBody`n`n[이 버전 받기](https://github.com/$Repo/releases/tag/v$Version)"
    # 버전별 기록에서는 항목 제목을 한 단계 낮춘다(### → ####). 코드 블록 안의 줄은 그대로 둔다.
    foreach ($i in (Get-HeadingLines $notesBody)) { $noteLines[$i] = '#' + $noteLines[$i] }
    $historyBody = $noteLines -join "`n"
    $doc = Set-Section $notesText $LatestStart $LatestEnd $latest
    $h = $doc.IndexOf($HistoryStart) + $HistoryStart.Length
    $doc = $doc.Substring(0, $h) + "`n`n### $Version ($date)`n`n$historyBody" + $doc.Substring($h)
    Write-Text $NotesDoc $doc

    $releaseNotes = Join-Path $outDir 'github-release-notes.md'
    Write-Text $releaseNotes "## 사진 백업 $Version`n`n$notesBody`n"

    if ($DryRun) {
        Copy-Item $NotesDoc (Join-Path $outDir 'RELEASE_NOTES.preview.md')
        Write-Step "미리 보기 끝 (커밋·푸시·릴리스는 하지 않았습니다)"
        Write-Host "설치 파일:        $assetDir"
        Write-Host "릴리스 노트 미리 보기: $(Join-Path $outDir 'RELEASE_NOTES.preview.md')"
        Write-Host "GitHub 노트 미리 보기: $releaseNotes"
        return
    }

    # ---------- 6. 커밋·푸시 ----------
    Write-Step "6/7 커밋·푸시"
    $message = "$Version 배포`n`n버전 번호 올림(앱·PC 프로그램), RELEASE_NOTES.md의 최신 버전을 $Version 으로 바꾸고 기록 추가."
    if ($CommitTrailer) { $message += "`n`n$CommitTrailer" }
    $msgFile = Join-Path $outDir 'commit-message.txt'
    Write-Text $msgFile $message
    # 세 파일만 바로 커밋한다(스테이징을 따로 하지 않아, 실패해도 인덱스에 남지 않는다).
    Invoke-Checked "git commit" { git commit -q -F $msgFile -- $GradleFile $PropsFile $NotesDoc }
    $committed = $true
    $commit = (git rev-parse HEAD).Trim()
    Invoke-Checked "git push" { git push -q origin main }
    $pushed = $true

    # ---------- 7. GitHub 릴리스 ----------
    Write-Step "7/7 GitHub 릴리스 v$Version 만들기"
    Invoke-Checked "GitHub 릴리스 만들기" {
        gh release create "v$Version" $apkAsset $exeAsset --repo $Repo --target $commit --title $Version --notes-file $releaseNotes --latest
    }
    $released = $true
    Invoke-Checked "태그 받기" { git fetch -q --tags origin }

    # 올라간 파일이 만든 파일과 같은지(GitHub가 알려 주는 지문), 최신 릴리스로 표시됐는지 확인한다.
    $problems = @()
    $assets = gh api "repos/$Repo/releases/tags/v$Version" --jq '.assets[] | [.name, .digest] | @tsv'
    foreach ($file in $apkAsset, $exeAsset) {
        $name = Split-Path $file -Leaf
        $hash = (Get-FileHash $file -Algorithm SHA256).Hash.ToLower()
        if (-not ($assets | Where-Object { $_ -eq "$name`tsha256:$hash" })) { $problems += "$name 의 GitHub 지문이 만든 파일과 다르거나 없습니다." }
    }
    $latestTag = gh api "repos/$Repo/releases/latest" --jq '.tag_name'
    if ($latestTag -ne "v$Version") { $problems += "GitHub의 최신 릴리스가 v$Version 이 아니라 $latestTag 입니다." }
    if ($problems.Count -gt 0) { Stop-Release ("릴리스는 만들었지만 확인에 실패했습니다. 릴리스 페이지에서 확인해 주세요:`n" + ($problems -join "`n")) }

    Write-Step "배포 완료: https://github.com/$Repo/releases/tag/v$Version"
}
catch {
    Write-Host ""
    Write-Host $_.Exception.Message -ForegroundColor Red
    $failed = $true
    if ($committed -and -not $released) {
        # 커밋한 뒤에 멈췄으면 되돌리지 않고, 남은 단계를 그대로 실행할 수 있게 알려 준다.
        Write-Host ""
        Write-Host "커밋($commit)은 이미 만들었으므로 되돌리지 않았습니다. 남은 단계를 저장소 폴더에서 실행해 주세요:" -ForegroundColor Yellow
        if (-not $pushed) { Write-Host "  git push origin main" }
        Write-Host "  gh release create v$Version `"$apkAsset`" `"$exeAsset`" --repo $Repo --target $commit --title $Version --notes-file `"$releaseNotes`" --latest"
        Write-Host "(올리다 끊겨 초안(Draft) 릴리스가 남았다면 GitHub 릴리스 페이지에서 먼저 지워 주세요.)"
    }
}
finally {
    # 미리 보기였거나, 커밋 전에 실패했으면 바꾼 파일을 원래대로 돌려놓는다.
    if (-not $committed) {
        foreach ($path in $originals.Keys) { Write-Text $path $originals[$path] }
        if ($originals.Count -gt 0) { Write-Host "바꾼 파일(버전 번호, RELEASE_NOTES.md)을 원래대로 되돌렸습니다." }
    }
    Pop-Location
}
if ($failed) { exit 1 }
