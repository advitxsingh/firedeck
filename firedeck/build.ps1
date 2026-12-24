$ErrorActionPreference = 'Stop'

$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$Sdk = "$env:LOCALAPPDATA\Android\Sdk"
$BuildTools = "$Sdk\build-tools\34.0.0"
$AndroidJar = "$Sdk\platforms\android-28\android.jar"

$Aapt2 = "$BuildTools\aapt2.exe"
$D8 = "$BuildTools\d8.bat"
$ZipAlign = "$BuildTools\zipalign.exe"
$ApkSigner = "$BuildTools\apksigner.bat"

$Out = "$Root\build"
if (Test-Path $Out) { Remove-Item $Out -Recurse -Force }
New-Item -ItemType Directory -Path "$Out\res", "$Out\gen", "$Out\classes", "$Out\dex" | Out-Null

Write-Host "1/6 Compiling resources..."
& $Aapt2 compile --dir "$Root\res" -o "$Out\res\compiled.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "2/6 Linking APK & generating R.java..."
& $Aapt2 link `
  -I $AndroidJar `
  --manifest "$Root\AndroidManifest.xml" `
  -A "$Root\assets" `
  --java "$Out\gen" `
  --auto-add-overlay `
  -o "$Out\unaligned.apk" `
  "$Out\res\compiled.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "3/6 Compiling Java sources..."
$JavaFiles = @(Get-ChildItem "$Root\src" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$JavaFiles += @(Get-ChildItem "$Out\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
& javac -source 1.8 -target 1.8 -encoding UTF-8 -classpath $AndroidJar -d "$Out\classes" $JavaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "4/6 Converting bytecode to DEX..."
$ClassFiles = @(Get-ChildItem "$Out\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName })
& $D8 --lib $AndroidJar --min-api 22 --output "$Out\dex" $ClassFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "5/6 Adding classes.dex and aligning..."
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$Out\unaligned.apk", 'Update')
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$Out\dex\classes.dex", "classes.dex") | Out-Null
$zip.Dispose()

& $ZipAlign -f 4 "$Out\unaligned.apk" "$Out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "6/6 Signing APK..."
$Keystore = "$Root\firedeck-debug.keystore"
if (-not (Test-Path $Keystore)) {
  & keytool -genkeypair -v -keystore $Keystore -storepass android -alias firedeck -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=FireDeck,O=Local,C=IN" | Out-Null
}
& $ApkSigner sign --ks $Keystore --ks-pass pass:android --key-pass pass:android --ks-key-alias firedeck --out "$Out\FireDeck.apk" "$Out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

$info = Get-Item "$Out\FireDeck.apk"
Write-Host "SUCCESS: $($info.FullName) ($($info.Length) bytes)"
