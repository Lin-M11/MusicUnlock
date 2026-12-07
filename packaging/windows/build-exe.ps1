param(
    [string]$Proxy = "",
    [string]$SevenZip = "",
    [switch]$RunTests
)

$ErrorActionPreference = "Stop"
chcp 65001 > $null

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
Set-Location $repoRoot

function Find-Jdk17 {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $candidates += @(
        "C:\Program Files\Java\jdk-17",
        "C:\Program Files\Java\jdk-21"
    )
    foreach ($base in @("C:\Program Files\Eclipse Adoptium", "C:\Program Files\Microsoft", "$env:USERPROFILE\.jdks")) {
        if (Test-Path $base) {
            $candidates += (Get-ChildItem $base -Directory -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '17|21' } | Select-Object -ExpandProperty FullName)
        }
    }
    foreach ($dir in $candidates) {
        $javaExe = Join-Path $dir "bin\java.exe"
        if (Test-Path $javaExe) {
            return $dir
        }
    }
    return $null
}

function Find-GradleExecutable {
    $wrapper811Ok = Get-ChildItem "$env:USERPROFILE\.gradle\wrapper\dists\gradle-8.11.1-bin" -Filter "*.ok" -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($wrapper811Ok) {
        return (Join-Path $repoRoot "gradlew.bat")
    }
    $cached813 = Get-ChildItem "$env:USERPROFILE\.gradle\wrapper\dists\gradle-8.13-bin" -Filter "gradle.bat" -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($cached813) {
        return $cached813.FullName
    }
    return (Join-Path $repoRoot "gradlew.bat")
}

function Find-SevenZip {
    param([string]$Preferred)
    $candidates = @()
    if ($Preferred) { $candidates += $Preferred }
    $candidates += @(
        "D:\7-Zip\7z.exe",
        "D:\7z\7z.exe",
        "$env:ProgramFiles\7-Zip\7z.exe",
        "${env:ProgramFiles(x86)}\7-Zip\7z.exe"
    )
    $cmd = Get-Command "7z.exe" -ErrorAction SilentlyContinue
    if ($cmd) { $candidates += $cmd.Source }

    foreach ($path in $candidates) {
        if ($path -and (Test-Path $path)) { return $path }
    }
    return $null
}

function Test-ProxyPort {
    param([string]$ProxyHost, [int]$Port)
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $iar = $client.BeginConnect($ProxyHost, $Port, $null, $null)
        if ($iar.AsyncWaitHandle.WaitOne(250, $false)) {
            $client.EndConnect($iar)
            return $true
        }
        return $false
    } catch {
        return $false
    } finally {
        $client.Dispose()
    }
}

$jdk = Find-Jdk17
if (-not $jdk) {
    throw "未找到 JDK 17/21（系统默认 JDK 25 不兼容当前 Gradle），请先安装 JDK 17 或设置 JAVA_HOME。"
}
$env:JAVA_HOME = $jdk
$env:PATH = "$jdk\bin;$env:PATH"
Write-Host "[1/4] 使用 JDK: $jdk"

$sevenZipExe = Find-SevenZip -Preferred $SevenZip
if (-not $sevenZipExe) {
    throw "未找到 7z.exe，请安装 7-Zip（例如 D:\7-Zip）或通过 -SevenZip 指定路径。"
}
Write-Host "[2/4] 使用 7-Zip: $sevenZipExe"

$proxyUri = $null
if ($Proxy) {
    $proxyUri = [Uri]$Proxy
} elseif ($env:HTTPS_PROXY) {
    $proxyUri = [Uri]$env:HTTPS_PROXY
} elseif ($env:HTTP_PROXY) {
    $proxyUri = [Uri]$env:HTTP_PROXY
} elseif (Test-ProxyPort -ProxyHost "127.0.0.1" -Port 10808) {
    $proxyUri = [Uri]"http://127.0.0.1:10808"
}
if ($proxyUri) {
    $proxyArgs = "-Dhttp.proxyHost=$($proxyUri.Host) -Dhttp.proxyPort=$($proxyUri.Port) -Dhttps.proxyHost=$($proxyUri.Host) -Dhttps.proxyPort=$($proxyUri.Port)"
    $env:JAVA_TOOL_OPTIONS = if ($env:JAVA_TOOL_OPTIONS) { "$env:JAVA_TOOL_OPTIONS $proxyArgs" } else { $proxyArgs }
    Write-Host "      使用代理: $($proxyUri.AbsoluteUri)"
}

$running = Get-Process -Name "MusicUnlock" -ErrorAction SilentlyContinue | Where-Object { $_.Path -and $_.Path.StartsWith($repoRoot, [System.StringComparison]::OrdinalIgnoreCase) }
if ($running) {
    throw "检测到正在运行的 MusicUnlock.exe（PID: $((($running | Select-Object -ExpandProperty Id) -join ', '))），请先关闭程序后再重新执行打包。"
}

$gradleExe = Find-GradleExecutable
Write-Host "[3/4] 调用 Gradle 编译 Windows 应用目录: $gradleExe"
[string[]]$gradleTasks = if ($RunTests) { @("test", "createDistributable") } else { @("createDistributable") }
& $gradleExe $gradleTasks
if ($LASTEXITCODE -ne 0) {
    throw "Gradle 构建失败（退出码 $LASTEXITCODE）"
}

$appDir = Join-Path $repoRoot "build\compose\binaries\main\app\MusicUnlock"
$rawExe = Join-Path $appDir "MusicUnlock.exe"
if (-not (Test-Path $rawExe)) {
    throw "未生成目录版 exe：$rawExe"
}

$versionMatch = Select-String -Path (Join-Path $repoRoot "build.gradle.kts") -Pattern '^version\s*=\s*"([^"]+)"' | Select-Object -First 1
$version = if ($versionMatch) { $versionMatch.Matches[0].Groups[1].Value } else { "dev" }

$archivePath = Join-Path $repoRoot "build\MusicUnlock.7z"
if (Test-Path $archivePath) { Remove-Item $archivePath -Force }

Write-Host "[4/4] 使用 7-Zip 封装单文件绿色版 exe..."
Push-Location $appDir
try {
    & $sevenZipExe a -t7z -mx=7 -y $archivePath "*"
    if ($LASTEXITCODE -ne 0) {
        throw "7-Zip 压缩失败（退出码 $LASTEXITCODE）"
    }
} finally {
    Pop-Location
}

$sfxPath = Join-Path $PSScriptRoot "7zsd_All_x64.sfx"
$cfgPath = Join-Path $PSScriptRoot "sfx-config.txt"
$outExe = Join-Path $repoRoot "build\MusicUnlock-$version-windows.exe"
if (Test-Path $outExe) { Remove-Item $outExe -Force }

$outStream = [System.IO.File]::Create($outExe)
try {
    foreach ($part in @($sfxPath, $cfgPath, $archivePath)) {
        $inStream = [System.IO.File]::OpenRead($part)
        try {
            $inStream.CopyTo($outStream)
        } finally {
            $inStream.Dispose()
        }
    }
} finally {
    $outStream.Dispose()
}

$sizeMb = [math]::Round(((Get-Item $outExe).Length / 1MB), 2)
Write-Host ""
Write-Host "打包完成！"
Write-Host "  单文件绿色版（可直接发给朋友）：$outExe ($sizeMb MB)"
Write-Host "  解压目录版：$rawExe"
