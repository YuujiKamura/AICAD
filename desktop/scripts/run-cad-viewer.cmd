@echo off
setlocal
set JAVA_EXE=C:\Program Files\Java\jdk-21\bin\java.exe
set CP_FILE=C:\Users\yuuji\StudioProjects\trianglelist\desktop\build\viewer-classpath.txt
set WORK_DIR=C:\Users\yuuji\StudioProjects\trianglelist\desktop

cd /d "%WORK_DIR%"
"%JAVA_EXE%" "@%CP_FILE%" -Dcompose.swing.render.on.graphics=true MainKt %*
