param(
    [Parameter(Mandatory)][string]$Serial,
    [ValidateRange(1,100)][int]$Rounds = 1,
    [switch]$SkipBuild
)
$ErrorActionPreference = 'Stop'
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    if (-not $SkipBuild) {
        .\gradlew.bat :core:test :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
        if ($LASTEXITCODE) { throw 'Gradle failed' }
    }
    if ((adb -s $Serial get-state) -ne 'device') { throw 'Device unavailable' }
    foreach ($file in @('app/build/outputs/apk/debug/app-debug.apk',
        'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk')) {
        adb -s $Serial install -r -t $file
        if ($LASTEXITCODE) { throw "Install failed for $file" }
    }
    $classes = 'gg.neighbor.musedive.EvaluationDeviceTest,gg.neighbor.musedive.ComplexCaptureDeviceTest,gg.neighbor.musedive.OptimizationDeviceTest#paymentGuardScopesCashierWindows,gg.neighbor.musedive.OptimizationDeviceTest#verifyP0DisplayCacheTreeReadAndConfig,gg.neighbor.musedive.OptimizationDeviceTest#verifyMetricsEventFilteringAndInlineExpectOnRealDevice,gg.neighbor.musedive.OptimizationDeviceTest#boundedCollectionAndControl,gg.neighbor.musedive.OptimizationDeviceTest#phaseOneRefs,gg.neighbor.musedive.OptimizationDeviceTest#verifyP2ActionObservationReuseDeltaCompactAndTier0Open'
    $stamp = Get-Date -Format yyyyMMdd-HHmmss
    New-Item -ItemType Directory -Path build -Force | Out-Null
    foreach ($round in 1..$Rounds) {
        $path = "build/optimization-$stamp-$round.log"
        $output = adb -s $Serial shell am instrument -w -e class $classes gg.neighbor.musedive.cn.test/androidx.test.runner.AndroidJUnitRunner |
            Tee-Object -FilePath $path
        if ($LASTEXITCODE -or -not ($output -match '^OK \(8 tests\)')) { throw "Regression failed. See $path" }
        Write-Output "Round $round passed. See $path"
    }
} finally {
    Pop-Location
}
