@echo off
setlocal
set JAVA_EXE=C:\Program Files\Java\jdk-21\bin\java.exe
set CP_FILE=%~dp0desktop\build\viewer-classpath.txt
set WORK_DIR=%~dp0desktop

if not exist "%CP_FILE%" (
    echo [AICAD] Classpath not found. Building with Gradle...
    pushd "%~dp0"
    call .\gradlew.bat :desktop:compileKotlin :desktop:dumpRuntimeClasspath -q
    popd
)

cd /d "%WORK_DIR%"
"%JAVA_EXE%" "@%CP_FILE%" -Dcompose.swing.render.on.graphics=true MainKt %*
