@echo off
rem Gradle wrapper launcher (Windows). بيشغل Gradle 8.7 المحدد بـ gradle\wrapper\gradle-wrapper.properties
rem اذا gradle-wrapper.jar ناقص، شغل اولاً:  powershell -ExecutionPolicy Bypass -File setup-wrapper.ps1
setlocal
chcp 65001 >nul
set "APP_HOME=%~dp0"
set "CLASSPATH=%APP_HOME%gradle\wrapper\gradle-wrapper.jar"

if not exist "%CLASSPATH%" (
  echo gradle-wrapper.jar is missing. Run: powershell -ExecutionPolicy Bypass -File setup-wrapper.ps1
  exit /b 1
)

set "JAVA_EXE="
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
if not defined JAVA_EXE if exist "%ProgramFiles%\Android\Android Studio\jbr\bin\java.exe" set "JAVA_EXE=%ProgramFiles%\Android\Android Studio\jbr\bin\java.exe"
if not defined JAVA_EXE (
  where java >nul 2>nul && set "JAVA_EXE=java"
)
if not defined JAVA_EXE (
  echo Java not found. Set JAVA_HOME to Android Studio's jbr folder.
  exit /b 1
)

"%JAVA_EXE%" -Xmx64m -Xms64m %JAVA_OPTS% %GRADLE_OPTS% "-Dorg.gradle.appname=gradlew" -classpath "%CLASSPATH%" org.gradle.wrapper.GradleWrapperMain %*
exit /b %ERRORLEVEL%
