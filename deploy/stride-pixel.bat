@echo off
setlocal EnableExtensions DisableDelayedExpansion
rem Usage: stride-pixel.bat [debug|release|apk] [serial]
rem Set STRIDE_NO_PAUSE=1 when calling from a terminal or automation.
pushd "%~dp0.." || exit /b 1
call :deploy %*
set "RC=%ERRORLEVEL%"
popd
if not defined STRIDE_NO_PAUSE pause
exit /b %RC%

:deploy
set "VARIANT=%~1"
if not defined VARIANT set "VARIANT=debug"
set "SERIAL=%~2"
if not defined SERIAL set "SERIAL=%ANDROID_SERIAL%"
if not defined ANDROID_HOME set "ANDROID_HOME=D:\ProgramData\AndroidStudioSDK"
set "ADB=%ANDROID_HOME%\platform-tools\adb.exe"
if not exist "%ADB%" set "ADB=adb.exe"
set "PACKAGE=dev.stride.reader"
set "APK=%CD%\Stride-debug.apk"
if /i "%VARIANT%"=="apk" goto install
if /i "%VARIANT%"=="debug" (
    set "VARIANT=debug"
    set "TASK=:app:assembleDebug"
) else if /i "%VARIANT%"=="release" (
    set "VARIANT=release"
    set "TASK=:app:assembleRelease"
) else (
    echo Usage: stride-pixel.bat [debug^|release^|apk] [serial]
    exit /b 2
)

if exist "D:\Program Files\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=D:\Program Files\Android Studio\jbr"
rem Use the signing key of the first Pixel installation for both variants.
set "ANDROID_USER_HOME=%CD%\.build\android"
if not exist "%ANDROID_USER_HOME%" mkdir "%ANDROID_USER_HOME%" || exit /b 1
set "GRADLE=%CD%\gradlew.bat"
if not defined GRADLE_USER_HOME set "GRADLE_USER_HOME=%USERPROFILE%\.gradle"
for /d %%G in ("%GRADLE_USER_HOME%\wrapper\dists\gradle-9.2.1-bin\*") do (
    if exist "%%G\gradle-9.2.1\bin\gradle.bat" set "GRADLE=%%G\gradle-9.2.1\bin\gradle.bat"
)
if exist "%GRADLE_USER_HOME%\caches\modules-2" set "GRADLE_RO_DEP_CACHE=%GRADLE_USER_HOME%\caches"
set "GRADLE_USER_HOME=%CD%\.build\gradle"
set "GRADLE_OPTS=%GRADLE_OPTS% "-Duser.home=%CD%\.build""
echo Building Stride %VARIANT% ...
call "%GRADLE%" %TASK% -PstrideLocalInstall --console=plain
if errorlevel 1 exit /b 1
set "APK=%CD%\Stride-%VARIANT%.apk"
copy /y "app\build\outputs\apk\%VARIANT%\app-%VARIANT%.apk" "%APK%" >nul || exit /b 1

:install
if not exist "%APK%" (
    echo [ERROR] Missing "%APK%". Run stride-pixel.bat debug first.
    exit /b 1
)
echo Installing "%APK%" ...
"%ADB%" version >nul 2>&1
if not "%ERRORLEVEL%"=="0" goto server
if defined SERIAL set "ANDROID_SERIAL=%SERIAL%"
"%ADB%" get-state >nul
if not "%ERRORLEVEL%"=="0" (
    echo [ERROR] Connect one authorized Android device or specify its serial.
    "%ADB%" devices -l
    exit /b 1
)
"%ADB%" install -r --user 0 "%APK%" || goto failed
"%ADB%" shell am start -W -n %PACKAGE%/.MainActivity || goto failed
goto done

:server
rem adb.exe can fail to initialize its Windows profile in a restricted shell.
echo Using the running local ADB server via Python.
python "%~dp0install_adb.py" "%APK%" "%SERIAL%" || goto failed
:done
echo Stride installed and launched.
exit /b 0

:failed
echo [ERROR] Install or launch failed. No automatic uninstall was attempted.
exit /b 1
