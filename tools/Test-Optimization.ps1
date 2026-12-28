param(
    [Parameter(Mandatory)][string]$Serial,
    [ValidateRange(1,100)][int]$Rounds = 1,
    [switch]$SmartOnly,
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
    $classes = 'gg.ogzkl.musehand.EvaluationDeviceTest,gg.ogzkl.musehand.ComplexCaptureDeviceTest,gg.ogzkl.musehand.OptimizationDeviceTest#paymentGuardScopesCashierWindows,gg.ogzkl.musehand.OptimizationDeviceTest#verifyP0DisplayCacheTreeReadAndConfig,gg.ogzkl.musehand.OptimizationDeviceTest#verifyMetricsEventFilteringAndInlineExpectOnRealDevice,gg.ogzkl.musehand.OptimizationDeviceTest#boundedCollectionAndControl,gg.ogzkl.musehand.OptimizationDeviceTest#phaseOneRefs,gg.ogzkl.musehand.OptimizationDeviceTest#verifyP2ActionObservationReuseDeltaCompactAndTier0Open'
    $expected = 8
    if ($SmartOnly) {
        $classes = 'gg.ogzkl.musehand.AdaptiveDeviceTest,gg.ogzkl.musehand.EvaluationDeviceTest'
        $expected = 2
    }
    $stamp = Get-Date -Format yyyyMMdd-HHmmss
    New-Item -ItemType Directory -Path build -Force | Out-Null
    foreach ($round in 1..$Rounds) {
        $path = "build/optimization-$stamp-$round.log"
        $output = adb -s $Serial shell am instrument -w -e class $classes gg.ogzkl.musehand.test/androidx.test.runner.AndroidJUnitRunner |
            Tee-Object -FilePath $path
        if ($LASTEXITCODE -or -not ($output -match "^OK \($expected tests\)")) { throw "Regression failed. See $path" }
        Write-Output "Round $round passed. See $path"
    }
} finally {
    Pop-Location
}
