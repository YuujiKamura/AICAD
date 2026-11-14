@echo off
"C:\Program Files\Java\jdk-21\bin\java.exe" "@%~dp0desktop\build\viewer-classpath.txt" -Dcompose.swing.render.on.graphics=true MainKt %*
