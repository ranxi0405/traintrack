# 列车轨迹 App 构建脚本（不依赖 Gradle）
# 用法：powershell -ExecutionPolicy Bypass -File build.ps1

$ErrorActionPreference = 'Stop'

$JDK      = $env:JAVA_HOME
$SDK      = $env:ANDROID_HOME
$BT       = Join-Path $SDK 'build-tools\34.0.0'
$PLATFORM = Join-Path $SDK 'platforms\android-34\android.jar'
$ROOT     = $PSScriptRoot
$SRC      = Join-Path $ROOT 'app\src\main'
$OUT = Join-Path $ROOT ('build\' + [guid]::NewGuid().ToString())
$GEN      = Join-Path $OUT 'gen'
$CLS      = Join-Path $OUT 'classes'
$DEX      = Join-Path $OUT 'dex'
$DIST     = Join-Path $ROOT 'dist'
$KS       = Join-Path $ROOT 'keystore\traintrack.jks'
$APKNAME  = 'TrainTrack-1.11.6.apk'

$env:JAVA_HOME = $JDK
$env:PATH = (Join-Path $JDK 'bin') + ';' + $env:PATH

if (!$env:TT_SIGN_PASS) { throw 'Set TT_SIGN_PASS for local signing' }
New-Item -ItemType Directory -Force -Path $GEN, $CLS, $DEX, $DIST | Out-Null

Write-Host '== aapt2 compile =='
& (Join-Path $BT 'aapt2.exe') compile --dir (Join-Path $SRC 'res') -o (Join-Path $OUT 'res.zip')
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile 失败' }

Write-Host '== aapt2 link =='
& (Join-Path $BT 'aapt2.exe') link `
    -o (Join-Path $OUT 'base.apk') `
    -I $PLATFORM `
    --manifest (Join-Path $SRC 'AndroidManifest.xml') `
    --java $GEN `
    --min-sdk-version 26 `
    --target-sdk-version 34 `
    --version-code 111600 `
    --version-name '1.11.6' `
    -A (Join-Path $SRC 'assets') `
    (Join-Path $OUT 'res.zip')
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link 失败' }

Write-Host '== javac =='
$javaFiles = @(Get-ChildItem (Join-Path $SRC 'java') -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$rFiles = @(Get-ChildItem $GEN -Recurse -Filter R.java | ForEach-Object { $_.FullName })
if ($rFiles.Count -eq 0) { throw '未生成 R.java' }
$all = $javaFiles + $rFiles
& (Join-Path $JDK 'bin\javac.exe') -encoding UTF-8 -source 8 -target 8 -nowarn -Xlint:-options `
    -bootclasspath $PLATFORM -cp $PLATFORM -d $CLS $all
if ($LASTEXITCODE -ne 0) { throw 'javac 编译失败' }

Write-Host '== d8 =='
# 匿名类一多，逐个 .class 传参就会撞上 Windows 命令行长度上限，先打成 jar 再交给 d8
$clsJar = Join-Path $OUT 'classes.jar'
& (Join-Path $JDK 'bin\jar.exe') --create --file $clsJar -C $CLS .
if ($LASTEXITCODE -ne 0) { throw 'jar 打包 class 失败' }
& (Join-Path $BT 'd8.bat') --min-api 26 --lib $PLATFORM --output $DEX $clsJar
if ($LASTEXITCODE -ne 0) { throw 'd8 失败' }

Write-Host '== 打包 classes.dex =='
Add-Type -AssemblyName System.IO.Compression.FileSystem
$apkPath = Join-Path $OUT 'base.apk'
$zip = [System.IO.Compression.ZipFile]::Open($apkPath, 'Update')
try {
    $old = $zip.GetEntry('classes.dex')
    if ($old -ne $null) { $old.Delete() }
    [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
        $zip, (Join-Path $DEX 'classes.dex'), 'classes.dex', [System.IO.Compression.CompressionLevel]::Optimal)
} finally {
    $zip.Dispose()
}

Write-Host '== zipalign =='
$aligned = Join-Path $OUT 'aligned.apk'
& (Join-Path $BT 'zipalign.exe') -f 4 $apkPath $aligned
if ($LASTEXITCODE -ne 0) { throw 'zipalign 失败' }

if (!(Test-Path $KS)) {
    New-Item -ItemType Directory -Force -Path (Split-Path $KS) | Out-Null
    & (Join-Path $JDK 'bin/keytool.exe') -genkeypair -keystore $KS -alias traintrack -keyalg RSA -keysize 2048 -validity 10000 -storepass:env TT_SIGN_PASS -keypass:env TT_SIGN_PASS -dname 'CN=TrainTrack'
    if ($LASTEXITCODE) { throw 'keytool failed' }
}
$final = Join-Path $DIST $APKNAME
& (Join-Path $BT 'apksigner.bat') sign --ks $KS --ks-pass env:TT_SIGN_PASS --key-pass env:TT_SIGN_PASS --out $final $aligned
if ($LASTEXITCODE) { throw 'sign failed' }
& (Join-Path $BT 'apksigner.bat') verify $final
if ($LASTEXITCODE) { throw 'verify failed' }
Write-Host $final
