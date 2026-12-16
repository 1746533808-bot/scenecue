@echo off
setlocal enabledelayedexpansion
set "PROJECT_DIR=%~dp0.."
for %%I in ("%PROJECT_DIR%") do set "PROJECT_DIR=%%~fI"
set "GRADLE_ARGS=%*"
if "%GRADLE_ARGS%"=="" set "GRADLE_ARGS=:app:testDebugUnitTest :app:assembleDebug"
for %%D in (S T U V W X Y Z) do (
    if not exist "%%D:\" (
        subst %%D: "%PROJECT_DIR%"
        if errorlevel 1 (
            echo Failed to map %%D: to %PROJECT_DIR%
            exit /b 1
        )
        pushd %%D:\
        call gradlew.bat %GRADLE_ARGS%
        set "EXITCODE=%ERRORLEVEL%"
        popd
        subst %%D: /D >nul
        exit /b !EXITCODE!
    )
)
echo No free drive letter available for subst.
exit /b 1
