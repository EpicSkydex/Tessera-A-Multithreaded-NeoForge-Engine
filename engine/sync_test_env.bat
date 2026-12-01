@echo off
REM ============================================================================================
REM  Sync a fresh Tessera build into the isolated ATM10 sandbox.
REM
REM  Canonical location: the fork root, next to gradlew, because everything it copies is produced
REM  by this repo's build. TESSERA_TEST_ENV\sync.bat is a one-line launcher for this file.
REM
REM    sync_test_env.bat           sync the newest build
REM    sync_test_env.bat --run     sync, then start the server
REM
REM  ------------------------------------------------------------------------------------------
REM  WHAT MAY BE DELETED, AND WHAT MAY NOT
REM
REM  libraries/ is NOT ours. It holds vanilla Minecraft, the ModLauncher, FML and every third
REM  party library the installer downloaded - roughly 130 MB that has nothing to do with this
REM  build. An earlier version of this script removed the whole tree "to avoid stale artifacts"
REM  and took Minecraft with it; the server then failed at mod sorting with
REM
REM      Mod ID: 'minecraft' ... Actual version: '[MISSING]'
REM
REM  which reads like a mod conflict and is not one. The only thing here that can go stale is our
REM  own engine, and it lives in exactly one place:
REM
REM      libraries\net\neoforged\neoforge\<version>-server-engine-stage-0\
REM
REM  So: install the new version, verify it landed, and only then remove OTHER versions of ours.
REM  Nothing outside that directory is ever touched.
REM ============================================================================================
setlocal enabledelayedexpansion

set "FORK=%~dp0"
set "TESSERA_TEST_ENV=C:\Users\Admin\Desktop\TESSERA_TEST_ENV"
REM  The worktree holding the companion mod. It moves every slice, and pointing this at a stale one
REM  is how half a change silently misses a test run - that has now happened twice.
REM  2026-08-06: tessera-phase-3-onboarding-158143 -> tessera-poimanager-multiplayer-82fb99.
set "TESSERA_COMPANION_DIR=C:\Users\Admin\IdeaProjects\Server Engine 1.21.1 Neoforge\.claude\worktrees\tessera-poimanager-multiplayer-82fb99"
set "TESSERA_JAVA=C:\Program Files\Eclipse Adoptium\jdk-21.0.9.10-hotspot\bin\java.exe"
set "ENGINE_DIR=%TESSERA_TEST_ENV%\libraries\net\neoforged\neoforge"

if not exist "%TESSERA_JAVA%" (
  echo [x] JDK 21 not found at "%TESSERA_JAVA%".
  exit /b 1
)
if not exist "%TESSERA_COMPANION_DIR%" (
  echo [x] Companion worktree not found:
  echo     %TESSERA_COMPANION_DIR%
  echo     The worktree was renamed or removed. Fix the path at the top of this file.
  exit /b 1
)

REM --- pick the artifacts -----------------------------------------------------------------------
REM Newest by date, never a fixed name. The version increments on every fork build.

set "INSTALLER="
for /f "delims=" %%F in ('dir /b /o-d "%FORK%projects\neoforge\build\libs\*installer.jar" 2^>nul') do (
  if not defined INSTALLER set "INSTALLER=%%F"
)
if not defined INSTALLER (
  echo [x] No installer jar. Build it first:  gradlew :neoforge:installerJar
  exit /b 1
)

set "VERSION=%INSTALLER:neoforge-=%"
set "VERSION=%VERSION:-installer.jar=%"

set "COMPANION_JAR="
for /f "delims=" %%F in ('dir /b /o-d "%TESSERA_COMPANION_DIR%\build\libs\*.jar" 2^>nul') do (
  if not defined COMPANION_JAR set "COMPANION_JAR=%%F"
)
if not defined COMPANION_JAR (
  echo [x] No companion mod jar in the phase-3 worktree. Build it first:
  echo     cd /d "%TESSERA_COMPANION_DIR%" ^&^& gradlew build
  exit /b 1
)

echo.
echo   Tessera %VERSION%  -^>  %TESSERA_TEST_ENV%
echo   engine     %INSTALLER%
echo   companion  %COMPANION_JAR%
echo              from %TESSERA_COMPANION_DIR%
echo.

REM --- record what vanilla looks like before we touch anything -----------------------------------
REM Counted, not assumed. If this number changes across the install, the installer did something
REM to the shared tree and the run that follows would be debugging the wrong thing.

set "VANILLA_BEFORE=0"
if exist "%TESSERA_TEST_ENV%\libraries\net\minecraft" (
  for /f %%C in ('dir /b /s "%TESSERA_TEST_ENV%\libraries\net\minecraft\*.jar" 2^>nul ^| find /c /v ""') do set "VANILLA_BEFORE=%%C"
)

REM --- install ----------------------------------------------------------------------------------
REM mods/, config/, world/, user_jvm_args.txt and every library that is not ours all survive.

if not exist "%TESSERA_TEST_ENV%\mods" mkdir "%TESSERA_TEST_ENV%\mods"
del /q "%TESSERA_TEST_ENV%\neoforge-*-installer.jar" 2>nul
del /q "%TESSERA_TEST_ENV%\neoforge-*-installer.jar.log" 2>nul

copy /y "%FORK%projects\neoforge\build\libs\%INSTALLER%" "%TESSERA_TEST_ENV%\" >nul

echo   --- installer output ---------------------------------------------------------------
pushd "%TESSERA_TEST_ENV%"
REM Output is NOT swallowed. The previous version sent this to nul, which is why a failed
REM install looked identical to a successful one until the server would not boot.
"%TESSERA_JAVA%" -jar "%INSTALLER%" --installServer
set "INSTALL_RC=!errorlevel!"
popd
echo   ------------------------------------------------------------------------------------
echo.

if not "%INSTALL_RC%"=="0" (
  echo [x] The installer exited with %INSTALL_RC%. Nothing was pruned, nothing was started.
  exit /b 1
)

REM --- verify before removing anything ----------------------------------------------------------

if not exist "%ENGINE_DIR%\%VERSION%\win_args.txt" (
  echo [x] The installer did not produce libraries\...\neoforge\%VERSION%\win_args.txt.
  echo     Nothing was pruned. The sandbox is unchanged apart from the installer jar.
  exit /b 1
)

set "VANILLA_AFTER=0"
if exist "%TESSERA_TEST_ENV%\libraries\net\minecraft" (
  for /f %%C in ('dir /b /s "%TESSERA_TEST_ENV%\libraries\net\minecraft\*.jar" 2^>nul ^| find /c /v ""') do set "VANILLA_AFTER=%%C"
)
if "%VANILLA_AFTER%"=="0" (
  echo [x] libraries\net\minecraft holds no jars. Vanilla Minecraft is missing and the server
  echo     will fail at mod sorting with "Mod ID: 'minecraft' ... [MISSING]".
  echo     Re-run the installer by hand in %TESSERA_TEST_ENV% before trying again.
  exit /b 1
)

REM --- now, and only now, remove OUR older versions ----------------------------------------------
REM Scoped to the engine directory. One engine version in the tree means a mis-pointed run.bat
REM cannot quietly launch last week's build.

for /d %%D in ("%ENGINE_DIR%\*") do (
  if /i not "%%~nxD"=="%VERSION%" (
    echo   pruning stale engine %%~nxD
    rmdir /s /q "%%D"
  )
)

REM One companion jar, always under the same name, so an old build cannot linger beside a new one.
del /q "%TESSERA_TEST_ENV%\mods\tessera-companion*.jar" 2>nul
copy /y "%TESSERA_COMPANION_DIR%\build\libs\%COMPANION_JAR%" "%TESSERA_TEST_ENV%\mods\tessera-companion.jar" >nul

REM ...and nothing else that is also the companion. Renaming on the way in only protects against an
REM old jar under OUR name; a copy dropped in under gradle's name sits happily beside it, and the
REM boot then verifies whichever one loaded. That cost a boot on 2026-08-06: the engine had the new
REM call sites, the stray jar expected the old ones, and the verifier stopped the server - correctly,
REM and pointing at something that looked like a broken patch instead of a duplicated mod.
for %%F in ("%TESSERA_TEST_ENV%\mods\server_engine*.jar") do (
  if exist "%%F" (
    echo   [x] a second companion jar is in mods\: %%~nxF
    echo       Delete it. Two jars with one mod id means the boot verifies whichever won,
    echo       and a stale one reports the engine's own call sites as missing.
    exit /b 1
  )
)

if not exist "%TESSERA_TEST_ENV%\user_jvm_args.txt" (
  > "%TESSERA_TEST_ENV%\user_jvm_args.txt" (
    echo -Xms6G
    echo -Xmx10G
    echo -Dneoforge.tessera.parallel=true
    echo # Ownership defaults to LOG, which inventories every violating path in one run.
    echo # STRICT throws on the first one and shows you exactly one per boot.
    echo # -Dneoforge.tessera.ownership=STRICT
    echo # Tracker shadow is OFF here on purpose. ATM10 is for finding mod conflicts; leave the
    echo # index comparison to a small pack where a crash means the index and not a mixin fight.
    echo # -Dneoforge.tessera.trackerShadow=true
  )
  echo   wrote a starting user_jvm_args.txt - read it before the first run
)
if not exist "%TESSERA_TEST_ENV%\eula.txt" echo eula=true> "%TESSERA_TEST_ENV%\eula.txt"

REM --- say what actually landed -----------------------------------------------------------------

echo.
echo   --- what is now in the sandbox ---
echo   [ok] engine %VERSION% installed
echo   [ok] vanilla jars under libraries\net\minecraft: %VANILLA_BEFORE% before, %VANILLA_AFTER% after
for %%F in ("%TESSERA_TEST_ENV%\mods\tessera-companion.jar") do (
  if exist "%%F" (
    echo   [ok] companion jar   %%~tF   %%~zF bytes
  ) else (
    echo   [x]  companion jar missing
  )
)
echo   [ok] engine versions present:
for /d %%D in ("%ENGINE_DIR%\*") do echo        %%~nxD
echo.
echo   Tessera flags in user_jvm_args.txt:
findstr /c:"neoforge.tessera" "%TESSERA_TEST_ENV%\user_jvm_args.txt" 2>nul || echo   (none - parallel ticking will be OFF)
echo.
echo   synced.
echo.

if "%~1"=="--run" (
  pushd "%TESSERA_TEST_ENV%"
  "%TESSERA_JAVA%" @user_jvm_args.txt @libraries\net\neoforged\neoforge\%VERSION%\win_args.txt --nogui
  popd
)
endlocal
