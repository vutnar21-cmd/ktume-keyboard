<#
.SYNOPSIS
    Local one-command release automation for Kesje Tume / kTume (org.chuvash.ktume).

.DESCRIPTION
    Builds, verifies, tags, and publishes a signed APK release to GitHub Releases
    without ever uploading the private signing keystore (.jks) to cloud CI servers.
    Obtainium users get the update from GitHub Releases and verify the signing certificate.

.EXAMPLE
    .\tools\release.ps1 -DryRun
    Runs tests, lint, release build, APK signature checks, and previews release notes.

.EXAMPLE
    .\tools\release.ps1
    Pushes main, creates & pushes tag v<versionName>, and publishes ktume-<versionName>.apk via gh CLI.
#>
[CmdletBinding()]
param(
    [switch]$DryRun,
    [switch]$SkipChecks,
    [switch]$BuildBundle,
    [switch]$AllowNonMain,
    [string]$ExpectedCertSha256 = "3fd72afafa41e973b820e0c9ee1cd9e818f95a3431fbf4f9722ed9fc4b301312"
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

function Write-Step([string]$Message) {
    Write-Host "`n==> $Message" -ForegroundColor Cyan
}

function Write-Warn([string]$Message) {
    Write-Host "[WARN] $Message" -ForegroundColor Yellow
}

function Fail([string]$Message) {
    throw $Message
}

function Resolve-Jdk21Home {
    $userGradleProps = Join-Path $HOME ".gradle\gradle.properties"
    if (Test-Path $userGradleProps) {
        foreach ($line in [System.IO.File]::ReadAllLines($userGradleProps, [System.Text.Encoding]::UTF8)) {
            if ($line -match '^\s*org\.gradle\.java\.home\s*=\s*(.+)$') {
                $candidate = ($Matches[1].Trim() -replace '\\:', ':') -replace '\\\\', '\'
                if (Test-Path (Join-Path $candidate "bin\java.exe")) {
                    return $candidate
                }
            }
        }
    }

    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
        return $env:JAVA_HOME
    }

    $fallbackJdk = "C:/Program Files/COMSOL/COMSOL64/Multiphysics/java/win64/jre"
    if (Test-Path (Join-Path $fallbackJdk "bin\java.exe")) {
        return $fallbackJdk
    }

    Fail "JDK 21 not found. Set org.gradle.java.home in ~/.gradle/gradle.properties or JAVA_HOME."
}

function Resolve-Apksigner([string]$GradleRoot) {
    $sdkCandidates = New-Object System.Collections.Generic.List[string]

    $localProps = Join-Path $GradleRoot "local.properties"
    if (Test-Path $localProps) {
        foreach ($line in [System.IO.File]::ReadAllLines($localProps, [System.Text.Encoding]::UTF8)) {
            if ($line -match '^\s*sdk\.dir\s*=\s*(.+)$') {
                $sdkPath = ($Matches[1].Trim() -replace '\\:', ':') -replace '\\\\', '\'
                $sdkCandidates.Add($sdkPath)
            }
        }
    }
    if ($env:ANDROID_HOME) { $sdkCandidates.Add($env:ANDROID_HOME) }
    if ($env:ANDROID_SDK_ROOT) { $sdkCandidates.Add($env:ANDROID_SDK_ROOT) }
    if ($env:LOCALAPPDATA) { $sdkCandidates.Add((Join-Path $env:LOCALAPPDATA "Android\Sdk")) }

    foreach ($sdk in $sdkCandidates) {
        if (-not $sdk -or -not (Test-Path $sdk)) { continue }
        $buildToolsDir = Join-Path $sdk "build-tools"
        if (-not (Test-Path $buildToolsDir)) { continue }

        $tools = Get-ChildItem -Path $buildToolsDir -Directory |
            Sort-Object {
                $ver = $_.Name -replace '-.*$', ''
                try { [version]$ver } catch { [version]"0.0.0" }
            } -Descending

        foreach ($dir in $tools) {
            $bat = Join-Path $dir.FullName "apksigner.bat"
            if (Test-Path $bat) { return $bat }
        }
    }

    Fail "apksigner.bat not found in Android SDK build-tools."
}

function Resolve-GhCli {
    $cmd = Get-Command gh -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }

    $candidates = @(
        "C:\Program Files\GitHub CLI\gh.exe",
        (Join-Path $env:LOCALAPPDATA "Programs\GitHub CLI\gh.exe")
    )
    foreach ($path in $candidates) {
        if ($path -and (Test-Path $path)) { return $path }
    }
    return $null
}

$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$gradleRoot = Join-Path $projectRoot "src"
Push-Location $projectRoot
try {
    [Console]::OutputEncoding = [System.Text.Encoding]::UTF8

    # 1. Read versionCode & versionName from src/app/build.gradle.kts
    Write-Step "Reading version metadata from src/app/build.gradle.kts"
    $gradleBuildPath = Join-Path $gradleRoot "app\build.gradle.kts"
    $gradleContent = [System.IO.File]::ReadAllText($gradleBuildPath, [System.Text.Encoding]::UTF8)

    if ($gradleContent -notmatch 'versionCode\s*=\s*(\d+)') {
        Fail "Could not parse versionCode from src/app/build.gradle.kts"
    }
    $versionCode = [int]$Matches[1]

    if ($gradleContent -notmatch 'versionName\s*=\s*"([^"]+)"') {
        Fail "Could not parse versionName from src/app/build.gradle.kts"
    }
    $versionName = $Matches[1]
    $tagName = "v$versionName"
    $apkFileName = "ktume-$versionName.apk"

    # Pure-ASCII Unicode escapes keep this script safe in both Windows PowerShell 5.1 and PowerShell 7
    $appDisplayTitle = [regex]::Unescape("\u041a\u04d7\u0441\u044c\u0435 \u0422\u04f3\u043c\u0435 (kT\u00fcme)")
    $releaseTitle = "$appDisplayTitle $tagName"

    Write-Host "Version      : $versionName (versionCode = $versionCode)"
    Write-Host "Git Tag      : $tagName"
    Write-Host "Release Asset: $apkFileName"
    Write-Host "Mode         : $(if ($DryRun) { 'DRY-RUN (no git push / GitHub upload)' } else { 'LIVE RELEASE' })"

    # 2. Pre-flight checks: signing, Fastlane changelogs, Git cleanliness, tag, gh CLI
    Write-Step "Running pre-flight checks"

    $keystorePropsPath = Join-Path $gradleRoot "keystore.properties"
    if (-not (Test-Path $keystorePropsPath) -and -not $env:KESJE_KEYSTORE_PATH) {
        Fail "Missing src/keystore.properties (and KESJE_KEYSTORE_PATH is not set). Copy src/keystore.properties.example to src/keystore.properties and fill it in first."
    }

    $configuredStorePath = $null
    $storePathSource = $null
    if (Test-Path $keystorePropsPath) {
        foreach ($line in [System.IO.File]::ReadAllLines($keystorePropsPath, [System.Text.Encoding]::UTF8)) {
            if ($line -match '^\s*[#!]') { continue }
            if ($line -match '^\s*storeFile\s*=\s*(.+)$') {
                $val = ($Matches[1].Trim() -replace '\\:', ':') -replace '\\\\', '\'
                if ($val) {
                    $configuredStorePath = $val
                    $storePathSource = "storeFile in src/keystore.properties"
                }
                break
            }
        }
    }
    if (-not $configuredStorePath -and $env:KESJE_KEYSTORE_PATH) {
        $configuredStorePath = $env:KESJE_KEYSTORE_PATH.Trim()
        $storePathSource = "KESJE_KEYSTORE_PATH"
    }
    if (-not $configuredStorePath) {
        Fail "Missing non-empty storeFile in src/keystore.properties (and KESJE_KEYSTORE_PATH is not set)."
    }
    $resolvedKeystorePath = if ([System.IO.Path]::IsPathRooted($configuredStorePath)) {
        $configuredStorePath
    } else {
        Join-Path $gradleRoot $configuredStorePath
    }
    if (-not (Test-Path -LiteralPath $resolvedKeystorePath -PathType Leaf)) {
        Fail "Keystore (.jks) file not found at '$resolvedKeystorePath' (configured via $storePathSource)."
    }

    $ruChangelogPath = Join-Path $gradleRoot "fastlane\metadata\android\ru-RU\changelogs\$versionCode.txt"
    $enChangelogPath = Join-Path $gradleRoot "fastlane\metadata\android\en-US\changelogs\$versionCode.txt"

    if (-not (Test-Path $ruChangelogPath)) {
        Fail "Missing Fastlane changelog for versionCode ${versionCode}: src/fastlane/metadata/android/ru-RU/changelogs/$versionCode.txt"
    }
    $ruChangelog = [System.IO.File]::ReadAllText($ruChangelogPath, [System.Text.Encoding]::UTF8).Trim()
    $ruBytes = [System.Text.Encoding]::UTF8.GetByteCount($ruChangelog)
    if ($ruBytes -eq 0 -or $ruBytes -gt 500) {
        Fail "ru-RU changelog ($versionCode.txt) must be 1..500 UTF-8 bytes (current: $ruBytes bytes)."
    }

    $enChangelog = ""
    if (Test-Path $enChangelogPath) {
        $enChangelog = [System.IO.File]::ReadAllText($enChangelogPath, [System.Text.Encoding]::UTF8).Trim()
        $enBytes = [System.Text.Encoding]::UTF8.GetByteCount($enChangelog)
        if ($enBytes -gt 500) {
            Fail "en-US changelog ($versionCode.txt) exceeds 500 UTF-8 bytes (current: $enBytes bytes)."
        }
    } else {
        Write-Warn "Optional English changelog src/fastlane/metadata/android/en-US/changelogs/$versionCode.txt not found."
    }

    $gitStatus = (& git status --porcelain)
    if ($LASTEXITCODE -ne 0) { Fail "git status failed." }
    if ($gitStatus) {
        $msg = "Git working tree has uncommitted changes. Releases must be built from the exact committed tree."
        if ($DryRun) { Write-Warn "$msg (allowed in -DryRun)" } else { Fail $msg }
    }

    $currentBranch = (& git branch --show-current).Trim()
    if ($currentBranch -ne "main" -and -not $AllowNonMain) {
        $msg = "Current branch is '$currentBranch' (expected 'main'). Pass -AllowNonMain to override."
        if ($DryRun) { Write-Warn "$msg (allowed in -DryRun)" } else { Fail $msg }
    }

    $existingLocalTag = (& git tag -l $tagName)
    if ($existingLocalTag) {
        $msg = "Git tag '$tagName' already exists locally. Bump versionCode and versionName in src/app/build.gradle.kts before releasing."
        if ($DryRun) { Write-Warn "$msg (allowed in -DryRun)" } else { Fail $msg }
    }

    if (-not $DryRun) {
        $existingRemoteTag = (& git ls-remote --tags origin "refs/tags/$tagName")
        if ($LASTEXITCODE -ne 0) { Fail "Failed to query remote tags on 'origin'." }
        if ($existingRemoteTag) {
            Fail "Git tag '$tagName' already exists on origin. Bump versionCode and versionName in src/app/build.gradle.kts."
        }
    }

    $jdkHome = Resolve-Jdk21Home
    $env:JAVA_HOME = $jdkHome
    $apksignerExe = Resolve-Apksigner -GradleRoot $gradleRoot
    $ghExe = Resolve-GhCli

    Write-Host "JAVA_HOME    : $jdkHome"
    Write-Host "apksigner    : $apksignerExe"

    if (-not $ghExe) {
        $ghInstallHint = "GitHub CLI (gh) is not installed. Run once:`n  winget install --id GitHub.cli -e`n  gh auth login"
        if ($DryRun) {
            Write-Warn "$ghInstallHint"
        } else {
            Fail $ghInstallHint
        }
    } else {
        Write-Host "GitHub CLI   : $ghExe"
        if (-not $DryRun) {
            & $ghExe auth status *> $null
            if ($LASTEXITCODE -ne 0) {
                Fail "GitHub CLI is not authenticated. Run 'gh auth login' once in your terminal."
            }
        }
    }

    # 3. Clean build, unit tests, lint, and signed release APK
    $gradleTasks = New-Object System.Collections.Generic.List[string]
    $gradleTasks.Add("clean")
    if (-not $SkipChecks) {
        $gradleTasks.Add("testDebugUnitTest")
        $gradleTasks.Add("lintDebug")
        $gradleTasks.Add("lintRelease")
    }
    $gradleTasks.Add("assembleRelease")
    if ($BuildBundle) {
        $gradleTasks.Add("bundleRelease")
    }
    $gradleTasks.Add("--no-daemon")

    Write-Step "Running Gradle in src/: .\gradlew.bat $($gradleTasks -join ' ')"
    Push-Location $gradleRoot
    try {
        & (Join-Path $gradleRoot "gradlew.bat") @gradleTasks
        $gradleExit = $LASTEXITCODE
    } finally {
        Pop-Location
    }
    if ($gradleExit -ne 0) {
        Fail "Gradle build failed with exit code $gradleExit."
    }

    $builtApkPath = Join-Path $gradleRoot "app\build\outputs\apk\release\app-release.apk"
    if (-not (Test-Path $builtApkPath)) {
        Fail "Signed APK not found at $builtApkPath (check src/keystore.properties so Gradle does not emit an unsigned APK)."
    }

    if ($DryRun) {
        $targetApkPath = Join-Path $gradleRoot "app\build\outputs\apk\release\$apkFileName"
    } else {
        $releasesDir = Join-Path $projectRoot "releases"
        New-Item -ItemType Directory -Force -Path $releasesDir | Out-Null
        $targetApkPath = Join-Path $releasesDir $apkFileName
    }
    Copy-Item -Path $builtApkPath -Destination $targetApkPath -Force

    $targetBundlePath = $null
    if ($BuildBundle) {
        $builtBundlePath = Join-Path $gradleRoot "app\build\outputs\bundle\release\app-release.aab"
        if (-not (Test-Path $builtBundlePath)) {
            Fail "Signed AAB not found at $builtBundlePath."
        }
        $bundleFileName = "ktume-$versionName.aab"
        if ($DryRun) {
            $targetBundlePath = Join-Path $gradleRoot "app\build\outputs\bundle\release\$bundleFileName"
        } else {
            $targetBundlePath = Join-Path $releasesDir $bundleFileName
        }
        Copy-Item -Path $builtBundlePath -Destination $targetBundlePath -Force
    }

    # 4. Verify deterministic APK contents & APK signature
    Write-Step "Verifying APK contents and cryptographic signature"
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($targetApkPath)
    try {
        $vcsEntry = $zip.Entries | Where-Object { $_.FullName -eq "META-INF/version-control-info.textproto" }
        if ($vcsEntry) {
            Fail "APK contains META-INF/version-control-info.textproto! The release APK must not embed VCS metadata (vcsInfo.include = false)."
        }
    } finally {
        $zip.Dispose()
    }

    # Newer JDKs print warnings to stderr; Windows PowerShell 5.1 would turn them into terminating errors
    $previousErrorAction = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $certOutput = (& $apksignerExe verify --print-certs $targetApkPath 2>&1 | Out-String)
        $apksignerExitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousErrorAction
    }
    if ($apksignerExitCode -ne 0) {
        Fail "apksigner verification failed:`n$certOutput"
    }

    if ($certOutput -notmatch 'Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]{64})') {
        Fail "Could not extract Signer #1 SHA-256 certificate digest from apksigner output:`n$certOutput"
    }
    $actualCertSha256 = $Matches[1].ToLowerInvariant()

    if ($ExpectedCertSha256 -and ($actualCertSha256 -ne $ExpectedCertSha256.ToLowerInvariant())) {
        Fail "APK signing certificate mismatch!`n  Expected (README / Obtainium): $ExpectedCertSha256`n  Actual APK signer           : $actualCertSha256"
    }

    $apkSha256 = (Get-FileHash -Path $targetApkPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $apkSizeMb = ([math]::Round((Get-Item $targetApkPath).Length / 1MB, 2)).ToString([System.Globalization.CultureInfo]::InvariantCulture)

    # 5. Compose UTF-8 (no BOM) Release Notes from Fastlane changelogs
    $hChangesRu = [regex]::Unescape("### \u0427\u0442\u043e \u043d\u043e\u0432\u043e\u0433\u043e")
    $hVerify = [regex]::Unescape("### \u041f\u0440\u043e\u0432\u0435\u0440\u043a\u0430 \u043f\u043e\u0434\u043b\u0438\u043d\u043d\u043e\u0441\u0442\u0438 (`SHA-256`)")
    $lblFile = [regex]::Unescape("\u0424\u0430\u0439\u043b")
    $lblSize = [regex]::Unescape("\u041c\u0411")
    $lblCert = [regex]::Unescape("\u0421\u0435\u0440\u0442\u0438\u0444\u0438\u043a\u0430\u0442 \u043f\u043e\u0434\u043f\u0438\u0441\u0438 APK")

    $notesLines = New-Object System.Collections.Generic.List[string]
    $notesLines.Add($hChangesRu)
    $notesLines.Add($ruChangelog)
    if ($enChangelog) {
        $notesLines.Add("")
        $notesLines.Add("### What's New")
        $notesLines.Add($enChangelog)
    }
    $notesLines.Add("")
    $notesLines.Add($hVerify)
    $notesLines.Add("- $lblFile ``$apkFileName`` ($apkSizeMb $lblSize): ``$apkSha256``")
    $notesLines.Add("- ${lblCert}: ``$actualCertSha256``")

    $releaseNotes = ($notesLines -join "`n") + "`n"
    $notesPath = Join-Path $gradleRoot "app\build\outputs\apk\release\release-notes-$tagName.md"
    [System.IO.File]::WriteAllText($notesPath, $releaseNotes, [System.Text.UTF8Encoding]::new($false))

    Write-Host "APK Path     : $targetApkPath" -ForegroundColor Green
    Write-Host "APK Size     : $apkSizeMb MB" -ForegroundColor Green
    Write-Host "APK SHA-256  : $apkSha256" -ForegroundColor Green
    if ($targetBundlePath) {
        $bundleSha256 = (Get-FileHash -Path $targetBundlePath -Algorithm SHA256).Hash.ToLowerInvariant()
        $bundleSizeMb = ([math]::Round((Get-Item $targetBundlePath).Length / 1MB, 2)).ToString([System.Globalization.CultureInfo]::InvariantCulture)
        Write-Host "AAB Path     : $targetBundlePath" -ForegroundColor Green
        Write-Host "AAB Size     : $bundleSizeMb MB (ready for Google Play Console)" -ForegroundColor Green
        Write-Host "AAB SHA-256  : $bundleSha256" -ForegroundColor Green
    }
    Write-Host "Cert SHA-256 : $actualCertSha256 (matches the published certificate)" -ForegroundColor Green
    Write-Host "`n--- Release Notes ($notesPath) ---`n$releaseNotes-----------------------------------"

    if ($DryRun) {
        Write-Step "DRY-RUN complete. No Git tags pushed and no GitHub Release created."
        Write-Host "Commands that will run in live mode:"
        Write-Host "  git push origin HEAD"
        Write-Host "  git tag -a $tagName -m `"$releaseTitle`""
        Write-Host "  git push origin $tagName"
        Write-Host "  gh release create $tagName `"$apkFileName`" --verify-tag --title `"$releaseTitle`" --notes-file `"$notesPath`""
        return
    }

    # 6. Push branch, create & push annotated tag, publish GitHub Release
    Write-Step "Pushing commit and annotated tag '$tagName' to origin"
    & git push origin HEAD
    if ($LASTEXITCODE -ne 0) { Fail "git push origin HEAD failed." }

    & git tag -a $tagName -m $releaseTitle
    if ($LASTEXITCODE -ne 0) { Fail "git tag creation failed." }

    & git push origin $tagName
    if ($LASTEXITCODE -ne 0) { Fail "git push origin $tagName failed." }

    Write-Step "Publishing GitHub Release '$releaseTitle' with $apkFileName"
    & $ghExe release create $tagName $targetApkPath `
        --verify-tag `
        --title $releaseTitle `
        --notes-file $notesPath
    if ($LASTEXITCODE -ne 0) { Fail "gh release create failed." }

    Write-Step "Release $tagName published successfully!"
    Write-Host "Obtainium users will receive $tagName from GitHub Releases." -ForegroundColor Green
} finally {
    Pop-Location
}
