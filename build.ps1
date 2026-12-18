param(
    [string]$JdkBin = "",
    [string]$AndroidJar = "",
    [string]$D8Jar = ""
)

$ErrorActionPreference = "Stop"

$Root = $PSScriptRoot

# Locate JDK (javac / java)
if (-not $JdkBin) {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) {
        $JdkBin = Join-Path $env:JAVA_HOME "bin"
    } else {
        $javacCmd = Get-Command javac -ErrorAction SilentlyContinue
        if ($javacCmd) {
            $JdkBin = Split-Path -Parent $javacCmd.Source
        } else {
            $msJdk = Get-ChildItem "C:\Program Files\Microsoft\jdk-*\bin" -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1
            if ($msJdk) { $JdkBin = $msJdk.FullName }
        }
    }
}
if (-not $JdkBin -or -not (Test-Path (Join-Path $JdkBin "javac.exe"))) {
    throw "JDK not found. Set JAVA_HOME or pass -JdkBin."
}

# Locate Android SDK android.jar and d8.jar
$SdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA "Android\Sdk" }
if (-not $AndroidJar -and (Test-Path (Join-Path $SdkRoot "platforms"))) {
    $foundJar = Get-ChildItem (Join-Path $SdkRoot "platforms\android-*\android.jar") -ErrorAction SilentlyContinue | Sort-Object FullName -Descending | Select-Object -First 1
    if ($foundJar) { $AndroidJar = $foundJar.FullName }
}
if (-not $D8Jar -and (Test-Path (Join-Path $SdkRoot "build-tools"))) {
    $foundD8 = Get-ChildItem (Join-Path $SdkRoot "build-tools\*\lib\d8.jar") -ErrorAction SilentlyContinue | Sort-Object FullName -Descending | Select-Object -First 1
    if ($foundD8) { $D8Jar = $foundD8.FullName }
}
if (-not $AndroidJar -or -not (Test-Path $AndroidJar)) {
    throw "android.jar not found. Set ANDROID_HOME or pass -AndroidJar."
}
if (-not $D8Jar -or -not (Test-Path $D8Jar)) {
    throw "d8.jar not found. Set ANDROID_HOME or pass -D8Jar."
}

# Use an ASCII staging directory to avoid any non-ASCII Windows path issues
$BuildDir = Join-Path $env:TEMP "LSPUpdater_build"
if (Test-Path $BuildDir) { Remove-Item -Recurse -Force $BuildDir }
$ClassesOut = Join-Path $BuildDir "classes"
$DexOut = Join-Path $BuildDir "dex"
$StageMod = Join-Path $BuildDir "module"
New-Item -ItemType Directory -Force -Path $ClassesOut, $DexOut, $StageMod | Out-Null

# 1. Compile Java sources against Android SDK android.jar (standard APIs + org.json)
$JavaFiles = Get-ChildItem -Recurse -Filter "*.java" (Join-Path $Root "src") | ForEach-Object { $_.FullName }
Write-Host "Compiling $($JavaFiles.Count) Java files..."
& "$JdkBin\javac.exe" --release 11 -encoding UTF-8 -cp $AndroidJar -d $ClassesOut $JavaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

# 2. Dex to classes.dex with D8 (min-api 29)
$ClassFiles = Get-ChildItem -Recurse -Filter "*.class" $ClassesOut | ForEach-Object { $_.FullName }
Write-Host "Dexing $($ClassFiles.Count) class files..."
& "$JdkBin\java.exe" -cp $D8Jar com.android.tools.r8.D8 --release --min-api 29 --lib $AndroidJar --output $DexOut $ClassFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

$DexFile = Join-Path $DexOut "classes.dex"
if (-not (Test-Path $DexFile)) { throw "classes.dex not produced" }

# 3. Copy compiled dex into source module/bin and staging directory
Copy-Item $DexFile (Join-Path $Root "module\bin\lspupdater.dex") -Force
Copy-Item -Recurse -Force (Join-Path $Root "module\*") $StageMod

# 4. Enforce LF line endings on all shell scripts and module.prop in staging
$LfTargets = @(
    "module.prop",
    "customize.sh",
    "service.sh",
    "action.sh",
    "uninstall.sh",
    "bin\lsp-updater",
    "bin\lsp-updaterd"
)
foreach ($rel in $LfTargets) {
    $fp = Join-Path $StageMod $rel
    if (Test-Path $fp) {
        $txt = [System.IO.File]::ReadAllText($fp, [System.Text.UTF8Encoding]::new($false))
        $txt = $txt.Replace("`r`n", "`n").Replace("`r", "`n")
        [System.IO.File]::WriteAllText($fp, $txt, [System.Text.UTF8Encoding]::new($false))
    }
}

# 5. Parse module.prop for canonical output ZIP filename
$PropLines = Get-Content (Join-Path $StageMod "module.prop")
$ModId = ($PropLines | Where-Object { $_ -match '^id=' } | Select-Object -First 1) -replace '^id=', ''
$ModVc = ($PropLines | Where-Object { $_ -match '^versionCode=' } | Select-Object -First 1) -replace '^versionCode=', ''
$ModVer = ($PropLines | Where-Object { $_ -match '^version=' } | Select-Object -First 1) -replace '^version=', ''
$OutZip = Join-Path $Root "$ModId-$ModVc-$ModVer.zip"
if (Test-Path $OutZip) { Remove-Item -Force $OutZip }

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$Zip = [System.IO.Compression.ZipFile]::Open($OutZip, [System.IO.Compression.ZipArchiveMode]::Create)
try {
    $AllFiles = Get-ChildItem -Recurse -File $StageMod
    foreach ($f in $AllFiles) {
        $entryName = $f.FullName.Substring($StageMod.Length + 1).Replace('\', '/')
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($Zip, $f.FullName, $entryName, [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
    }
} finally {
    $Zip.Dispose()
}

Write-Host "Built DEX: $(Join-Path $Root 'module\bin\lspupdater.dex') ($((Get-Item $DexFile).Length) bytes)"
Write-Host "Built KernelSU Module ZIP: $OutZip ($((Get-Item $OutZip).Length) bytes)"
