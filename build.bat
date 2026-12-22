@echo off
chcp 65001 >nul
rem ============================================================
rem  ServeBench build script (Windows)
rem  Requires only a JDK (17+).
rem
rem  Usage:
rem    build.bat        compile + run self-tests + package jar
rem    build.bat test   compile only
rem ============================================================
setlocal

set "ROOT=%~dp0"
set "OUT=%ROOT%build"
set "CLASSES=%OUT%\classes"
set "TEST_CLASSES=%OUT%\test-classes"
set "JAR=%OUT%\servebench.jar"

if defined JAVA_HOME (
  set "JAVAC=%JAVA_HOME%\bin\javac.exe"
  set "JAR_TOOL=%JAVA_HOME%\bin\jar.exe"
  set "JAVA=%JAVA_HOME%\bin\java.exe"
) else (
  set "JAVAC=javac"
  set "JAR_TOOL=jar"
  set "JAVA=java"
)

if not exist "%OUT%" mkdir "%OUT%"

echo ==^> Compiling main sources
if not exist "%CLASSES%" mkdir "%CLASSES%"
dir /s /b "%ROOT%src\main\java\*.java" > "%OUT%\sources.txt"
%JAVAC% -encoding UTF-8 -d "%CLASSES%" @"%OUT%\sources.txt"
if errorlevel 1 goto :err

echo ==^> Packaging jar
%JAR_TOOL% --create --file "%JAR%" --main-class io.github.servebench.cli.Cli -C "%CLASSES%" .
if errorlevel 1 goto :err
echo     %JAR%

if /I "%~1"=="test" goto :done

echo ==^> Compiling and running self-tests
if not exist "%TEST_CLASSES%" mkdir "%TEST_CLASSES%"
dir /s /b "%ROOT%src\test\java\*.java" > "%OUT%\test-sources.txt"
%JAVAC% -encoding UTF-8 -cp "%CLASSES%" -d "%TEST_CLASSES%" @"%OUT%\test-sources.txt"
if errorlevel 1 goto :err
%JAVA% "-Dfile.encoding=UTF-8" -cp "%CLASSES%;%TEST_CLASSES%" io.github.servebench.test.SelfTest
if errorlevel 1 goto :err

echo ==^> Running harness self-check
%JAVA% "-Dfile.encoding=UTF-8" -jar "%JAR%" harness
if errorlevel 1 goto :err

echo ==^> Done
echo     Run: java -jar "%JAR%" --help
goto :eof

:err
echo BUILD FAILED
exit /b 1

:done
exit /b 0
