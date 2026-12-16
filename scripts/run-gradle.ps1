param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$GradleArgs = @(":app:testDebugUnitTest", ":app:assembleDebug")
)

$ErrorActionPreference = "Stop"
$projectDir = Split-Path -Parent $PSScriptRoot

if ($projectDir -notmatch '[^\x00-\x7F]') {
    Push-Location -LiteralPath $projectDir
    try {
        & .\gradlew.bat @GradleArgs
        exit $LASTEXITCODE
    } finally {
        Pop-Location
    }
}

$freeLetter = $null
foreach ($candidate in [char[]]"STUVWXYZ") {
    $drive = "${candidate}:"
    if (-not (Test-Path -LiteralPath "$drive\")) {
        $freeLetter = $candidate
        break
    }
}
if ($null -eq $freeLetter) {
    throw "No free drive letter available for subst."
}

$tempDrive = "${freeLetter}:"
& subst $tempDrive $projectDir
if ($LASTEXITCODE -ne 0) {
    throw "subst $tempDrive failed."
}

try {
    Push-Location -LiteralPath "$tempDrive\"
    try {
        & .\gradlew.bat @GradleArgs
        exit $LASTEXITCODE
    } finally {
        Pop-Location
    }
} finally {
    & subst $tempDrive /D | Out-Null
}
