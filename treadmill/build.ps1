# Builds treadmill-test.apk with the Android SDK tools and a JDK. No Gradle, no downloads.
$ErrorActionPreference = 'Stop'

# Find the project folder, and stop before changing anything if it is not there
$root = @($PSScriptRoot, (Get-Location).Path) |
    Where-Object { $_ -and (Test-Path "$_\app\src\main\AndroidManifest.xml") } | Select-Object -First 1
if (-not $root) { throw "Project files not found. Unzip the whole of treadmill-app.zip, 'cd' into that folder, then run build.ps1." }
Set-Location $root
Write-Host "Project:  $root"

function Check($step) { if ($LASTEXITCODE -ne 0) { throw "$step failed (exit code $LASTEXITCODE)" } }
function Newest($dirs) { $dirs | Sort-Object { [version]($_.Name -replace '^android-', '' -replace '[^\d.].*$', '' -replace '^(\d+)$', '$1.0') } | Select-Object -Last 1 }

# Android SDK
$sdk = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, "$env:LOCALAPPDATA\Android\Sdk") |
    Where-Object { $_ -and (Test-Path "$_\build-tools") } | Select-Object -First 1
if (-not $sdk) { throw "Android SDK not found. ANDROID_HOME is '$env:ANDROID_HOME'; it should be the folder that contains 'build-tools'." }
$tools = (Newest (Get-ChildItem "$sdk\build-tools" -Directory | Where-Object { Test-Path "$($_.FullName)\aapt2.exe" })).FullName
if (-not $tools) { throw "No build-tools installed in $sdk" }
$platform = Newest (Get-ChildItem "$sdk\platforms" -Directory | Where-Object { $_.Name -match '^android-\d+' -and (Test-Path "$($_.FullName)\android.jar") })
if (-not $platform) { throw "No Android platform installed in $sdk\platforms" }
$androidJar = "$($platform.FullName)\android.jar"

# JDK
$onPath = Get-Command javac.exe -ErrorAction SilentlyContinue
$fromPath = if ($onPath) { Split-Path (Split-Path $onPath.Source) }
$jdk = @($env:JAVA_HOME, "$env:ProgramFiles\Android\Android Studio\jbr", $fromPath) |
    Where-Object { $_ -and (Test-Path "$_\bin\javac.exe") } | Select-Object -First 1
if (-not $jdk) { throw "JDK not found. Set JAVA_HOME to your JDK folder." }
$env:JAVA_HOME = $jdk

Write-Host "SDK:      $sdk"
Write-Host "Tools:    $tools"
Write-Host "Platform: $($platform.Name)"
Write-Host "JDK:      $jdk"

$out = "$root\build-out"
if (Test-Path $out) { Remove-Item $out -Recurse -Force }
New-Item -ItemType Directory "$out\classes", "$out\dex" | Out-Null
$src = "$root\app\src\main"

# aapt2 needs the package name in the manifest (Gradle normally adds it)
$manifest = [IO.File]::ReadAllText("$src\AndroidManifest.xml").Replace('<manifest ', '<manifest package="uk.local.treadmill" ')
[IO.File]::WriteAllText("$out\AndroidManifest.xml", $manifest)

& "$tools\aapt2.exe" compile --dir "$src\res" -o "$out\res.zip"
Check 'aapt2 compile'
& "$tools\aapt2.exe" link -o "$out\unaligned.apk" -I $androidJar --manifest "$out\AndroidManifest.xml" -A "$src\assets" --min-sdk-version 23 --target-sdk-version 34 --version-code 29 --version-name 0.29 "$out\res.zip"
Check 'aapt2'

$java = @(Get-ChildItem "$src\java" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
& "$jdk\bin\javac.exe" -encoding UTF-8 -source 8 -target 8 '-Xlint:-options' -classpath $androidJar -d "$out\classes" $java
Check 'javac'

& "$jdk\bin\jar.exe" cf "$out\classes.jar" -C "$out\classes" .
Check 'jar'
& "$tools\d8.bat" --min-api 23 --lib $androidJar --output "$out\dex" "$out\classes.jar"
Check 'd8'
& "$jdk\bin\jar.exe" uMf "$out\unaligned.apk" -C "$out\dex" classes.dex
Check 'adding classes.dex'

& "$tools\zipalign.exe" -f 4 "$out\unaligned.apk" "$out\aligned.apk"
Check 'zipalign'

# Kept outside 'build-out' so later versions can install over this one
$key = "$root\debug.keystore"
if (-not (Test-Path $key)) {
    & "$jdk\bin\keytool.exe" -genkeypair -keystore $key -storepass android -keypass android -alias debug -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=Treadmill Test'
    Check 'keytool'
}
$apk = "$root\treadmill-test.apk"
& "$tools\apksigner.bat" sign --ks $key --ks-pass pass:android --key-pass pass:android --out $apk "$out\aligned.apk"
Check 'apksigner'
& "$tools\apksigner.bat" verify $apk
Check 'signature check'

Write-Host "BUILD SUCCESSFUL: $apk" -ForegroundColor Green
