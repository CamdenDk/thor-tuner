# Builds ThorTuner.apk with no Android SDK (aapt2, javac + D8, jarsigner) and copies it into the thor_tuner module.
# Run: .\build.ps1   -> tuner-app\out\ThorTuner.apk
$ErrorActionPreference = "Stop"
$app   = $PSScriptRoot
$tools = Join-Path (Split-Path $app) "tools"
$jdk   = (Get-ChildItem "$tools\jdk*" -Directory | Select-Object -First 1).FullName
$aapt2 = "$tools\aapt2\aapt2.exe"
$out   = "$app\out"
if (Test-Path $out) { Remove-Item $out -Recurse -Force }
New-Item -ItemType Directory "$out\classes", "$out\dex" | Out-Null

# 0. Bundle the module into the APK so the app can self-install without Magisk (no-Magisk path): payload.tar is
#    extracted to /data/thor_tuner on first launch. Exclude the app's own APK (already installed) and logs.
$mod = Join-Path (Split-Path $app) "magisk_modules\thor_tuner"
$payload = "$app\assets\payload.tar"
if (Test-Path $payload) { Remove-Item $payload -Force }
& "$env:SystemRoot\System32\tar.exe" --format=ustar -cf $payload -C $mod --exclude="ThorTuner.apk" --exclude="./logs" --exclude="*.log" .
if ($LASTEXITCODE) { throw "payload.tar failed" }
Copy-Item "$mod\module.prop" "$app\assets\payload.prop" -Force   # bundled versionCode: the app updates /data/thor_tuner when it is newer

# 1. Resources + manifest (linked against the Thor's own framework-res.apk)
& $aapt2 compile --dir "$app\res" -o "$out\res.zip"
& $aapt2 link -o "$out\unsigned.apk" -I "$tools\framework-res.apk" --manifest "$app\AndroidManifest.xml" -A "$app\assets" "$out\res.zip"
if ($LASTEXITCODE) { throw "aapt2 link failed" }

# 2. Code: compile against the stubs, then dex only the app's own classes
$src = Get-ChildItem "$app\src", "$app\stubs" -Recurse -Filter *.java | ForEach-Object FullName
& "$jdk\bin\javac.exe" -Xlint:-options --release 8 -d "$out\classes" @src
if ($LASTEXITCODE) { throw "javac failed" }
$appClasses = Get-ChildItem "$out\classes\dev" -Recurse -Filter *.class | ForEach-Object FullName
& "$jdk\bin\java.exe" -cp "$tools\r8.jar" com.android.tools.r8.D8 --release --min-api 26 --output "$out\dex" @appClasses
if ($LASTEXITCODE) { throw "D8 failed" }

# 3. Put classes.dex into the APK
Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::Open("$out\unsigned.apk", "Update")
[IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$out\dex\classes.dex", "classes.dex") | Out-Null
$zip.Dispose()

# 4. Sign (v1 is enough for targetSdk 29). The key is created once and kept next to this script.
$ks = "$app\thor-tuner.keystore"
$pw = (Get-Content "$app\keystore.pass" -ErrorAction Stop).Trim()   # local only, gitignored
if (-not (Test-Path $ks)) {
    $ErrorActionPreference = "Continue"   # keytool prints progress on stderr
    & "$jdk\bin\keytool.exe" -genkeypair -keystore $ks -storepass $pw -keypass $pw -alias tuner `
        -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Thor Tuner" 2>&1 | Out-Null
}
Copy-Item "$out\unsigned.apk" "$out\ThorTuner.apk"
& "$jdk\bin\jarsigner.exe" -keystore $ks -storepass $pw -sigalg SHA256withRSA -digestalg SHA-256 "$out\ThorTuner.apk" tuner | Out-Null
if ($LASTEXITCODE) { throw "jarsigner failed" }
"Built $out\ThorTuner.apk ($([math]::Round((Get-Item "$out\ThorTuner.apk").Length/1KB)) KB)"
Copy-Item "$out\ThorTuner.apk" (Join-Path (Split-Path $app) "magisk_modules\thor_tuner\ThorTuner.apk")
