$ErrorActionPreference = "Stop"
$PSNativeCommandUseErrorActionPreference = $true
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA/Android/Sdk" }
$jar = "$sdk/platforms/android-36/android.jar"
$src = $PSScriptRoot
$dest = Join-Path $src "../../build/clipboard-check"
New-Item -ItemType Directory -Force "$dest/classes" | Out-Null
Push-Location $dest
try {
    if (!(Test-Path check.jks)) {
        keytool -genkeypair -keystore check.jks -alias check -storepass android -keypass android -dname "CN=Local Observer" -keyalg RSA -keysize 2048 -validity 365
    }
    javac -encoding UTF-8 --release 11 -cp $jar -d classes "$src/MainActivity.java"
    jar cf classes.jar -C classes .
    & "$sdk/build-tools/36.0.0/d8.bat" --lib $jar --min-api 23 --output . classes.jar
    & "$sdk/build-tools/36.0.0/aapt.exe" package -f -M "$src/AndroidManifest.xml" -I $jar --min-sdk-version 23 --target-sdk-version 36 -F check.apk
    & "$sdk/build-tools/36.0.0/aapt.exe" add check.apk classes.dex
    & "$sdk/build-tools/36.0.0/apksigner.bat" sign --ks check.jks --ks-pass pass:android check.apk
    & "$sdk/build-tools/36.0.0/aapt.exe" dump permissions check.apk
} finally {
    Pop-Location
}
