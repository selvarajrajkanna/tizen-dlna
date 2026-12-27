$ErrorActionPreference = "Stop"

$SdkRoot = "D:\code\android-sdk"
$JdkHome = "$SdkRoot\openjdk\jdk-27.0.1.1"
$SdkManager = "$SdkRoot\cli-tools\bin\sdkmanager.bat"

$env:ANDROID_HOME = $SdkRoot
$env:ANDROID_SDK_ROOT = $SdkRoot
$env:JAVA_HOME = $JdkHome
$env:PATH = "$JdkHome\bin;$SdkRoot\platform;$SdkRoot\cli-tools\bin;$env:PATH"

if (-not (Test-Path "$SdkRoot\platforms\android-37") -and -not (Test-Path "$SdkRoot\platforms\android-37.0")) {
    Write-Host "Installing Android 17 (API 37.0) platform and build-tools..."
    & $SdkManager --sdk_root=$SdkRoot "platforms;android-37.0" "build-tools;37.0.0"
}
if ((Test-Path "$SdkRoot\platforms\android-37.0") -and -not (Test-Path "$SdkRoot\platforms\android-37")) {
    New-Item -ItemType Junction -Path "$SdkRoot\platforms\android-37" -Target "$SdkRoot\platforms\android-37.0" | Out-Null
}

$NdkVersion = "27.2.12479018"
$NdkHome = "$SdkRoot\ndk\$NdkVersion"
if (Get-Command cargo -ErrorAction SilentlyContinue) {
    if (-not (Test-Path $NdkHome)) {
        Write-Host "Installing Android NDK $NdkVersion for Rust zero-stat folder scanner..."
        & $SdkManager --sdk_root=$SdkRoot "ndk;$NdkVersion"
    }
    $ClangLinker = "$NdkHome\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android29-clang.cmd"
    if (Test-Path $ClangLinker) {
        Write-Host "Building Rust native folder scanner (arm64-v8a)..."
        $env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = $ClangLinker
        & rustup target add aarch64-linux-android
        & cargo build --release --target aarch64-linux-android --manifest-path "$PSScriptRoot\..\rust\native_fs\Cargo.toml"
        $JniOut = "$PSScriptRoot\..\app\src\main\jniLibs\arm64-v8a"
        New-Item -ItemType Directory -Force -Path $JniOut | Out-Null
        Copy-Item -Force "$PSScriptRoot\..\rust\native_fs\target\aarch64-linux-android\release\libtizendlna_fs.so" "$JniOut\libtizendlna_fs.so"
    }
} else {
    Write-Host "Cargo not found on PATH; building without Rust scanner (Java fallback will be used)."
}

Set-Content -Path "$PSScriptRoot\..\local.properties" -Value "sdk.dir=$($SdkRoot -replace '\\','\\')" -Encoding ASCII

if (Get-Command gradle -ErrorAction SilentlyContinue) {
    Push-Location "$PSScriptRoot\.."
    try {
        gradle assembleRelease --no-daemon
    } finally {
        Pop-Location
    }
} else {
    Write-Host "Gradle is not on PATH. Install Gradle 8.13+ or push to GitHub to build via .github/workflows/ci.yml."
}
