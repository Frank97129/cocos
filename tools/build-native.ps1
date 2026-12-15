param(
    [string]$WorkDir = 'D:\cocosSdk-build',
    [int]$Jobs = 8
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot\..").Path
$project = "$root\creator\native\engine\android"
$resources = "$root\creator\build\android"
$ndk = "$env:ANDROID_HOME\ndk\27.0.12077973"
$bin = "$env:ANDROID_HOME\cmake\3.22.1\bin"
$llvm = "$ndk\toolchains\llvm\prebuilt\windows-x86_64\bin"
$abi = 'arm64-v8a'
$build = Join-Path $WorkDir $abi
if (!(Test-Path "$resources\data\main.js") -or !(Test-Path "$resources\proj\cfg.cmake")) {
    throw 'Export Creator Android resources first'
}
if (Select-String -Path "$resources\proj\cfg.cmake" -Pattern 'CC_ENABLE_SWAPPY\s+ON') {
    throw 'Disable Swappy in Creator for NDK 27'
}
$options = @(
    '-G', 'Ninja', "-DCMAKE_MAKE_PROGRAM=$bin/ninja.exe",
    "-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake", "-DANDROID_ABI=$abi",
    '-DANDROID_PLATFORM=android-26', '-DANDROID_STL=c++_static', '-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON',
    '-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384', '-DCMAKE_BUILD_TYPE=Release',
    "-DCMAKE_PROJECT_CocosSdk_INCLUDE=$($PSScriptRoot.Replace('\','/'))/engine.cmake",
    '-DAPP_NAME=CocosSdk', '-DCC_ENABLE_SWAPPY=OFF', '-DHIDE_SYMBOLS=ON', "-DRES_DIR=$($resources.Replace('\','/'))"
)
& "$bin\cmake.exe" -S $project -B $build @options
if ($LASTEXITCODE) { throw 'CMake configure failed' }
& "$bin\cmake.exe" --build $build --target cocos --parallel $Jobs
if ($LASTEXITCODE) { throw 'Cocos native build failed' }
$destination = "$root\sdk\engine-libs\$abi"
New-Item -ItemType Directory -Force -Path $destination | Out-Null
$library = "$destination\libcocos.so"
& "$llvm\llvm-strip.exe" --strip-unneeded "$build\libcocos.so" -o $library
if ($LASTEXITCODE) { throw 'Strip failed' }
$segments = & "$llvm\llvm-readelf.exe" -lW $library | Select-String '^\s*LOAD'
$segments
if (!$segments -or ($segments | Where-Object { $_.Line -notmatch '0x4000\s*$' })) {
    throw 'Expected 16 KiB LOAD alignment'
}
$exports = & "$llvm\llvm-nm.exe" --dynamic --defined-only $library
foreach ($method in 'create','setRunning','setSurface','resize','touch','destroy') {
    if (!($exports -match " Java_com_cocos_lib_EmbeddedEngine_${method}$")) {
        throw "Missing embedded JNI method $method"
    }
}
