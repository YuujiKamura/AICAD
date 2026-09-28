@echo off
setlocal
set JAVA_EXE=C:\Program Files\Java\jdk-21\bin\java.exe
set CP_FILE=%~dp0..\build\viewer-classpath.txt
set WORK_DIR=%~dp0..

cd /d "%WORK_DIR%"
"%JAVA_EXE%" "@%CP_FILE%" -Dcompose.swing.render.on.graphics=true MainKt %*
