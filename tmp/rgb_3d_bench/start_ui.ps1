param(
    [string]$BindHost = "127.0.0.1",
    [int]$Port = 8765,
    [switch]$OpenBrowser
)

$ErrorActionPreference = "Stop"
$BenchDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$VenvPython = Join-Path $BenchDir ".venv\Scripts\python.exe"
$ServerPy = Join-Path $BenchDir "server.py"

if (-not (Test-Path $VenvPython)) {
    Write-Error "Virtual environment not found at $VenvPython. Run data-prep setup first."
    exit 1
}

$Url = "http://${BindHost}:${Port}"
Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host "  SceneCue 3D Benchmark & Live GT Evaluation Workbench" -ForegroundColor Cyan
Write-Host "  URL: $Url" -ForegroundColor Green
Write-Host "==========================================================" -ForegroundColor Cyan

if ($OpenBrowser) {
    Start-Job -ScriptBlock {
        param($u)
        Start-Sleep -Seconds 2
        Start-Process $u
    } -ArgumentList $Url | Out-Null
}

Push-Location $BenchDir
try {
    & $VenvPython $ServerPy --host $BindHost --port $Port
} finally {
    Pop-Location
}
