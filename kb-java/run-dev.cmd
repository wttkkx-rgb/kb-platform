@echo off
chcp 65001 >nul
setlocal

REM ============================================================
REM  kb-java dev launcher
REM
REM  Why this file exists:
REM  1) Calling mvn from Git Bash on this machine throws
REM     ClassNotFoundException (the path gets eaten); use mvn.cmd.
REM  2) Some sandbox sessions inject SERVER__PORT, which overrides
REM     application.yml and moves the port away from 8081.
REM     KbApplication already has a system-property fallback, so
REM     no --server.port is needed here.
REM     To change the port on purpose, append it:
REM         run-dev.cmd --server.port=9000
REM
REM  ASCII ONLY. cmd.exe loses its read offset when a .cmd changes
REM  the code page and then contains non-ASCII text: the Chinese
REM  REM lines below used to be executed as commands after chcp.
REM  Measured on this machine (2026-10-26), keep this file ASCII.
REM ============================================================

set "JAVA_HOME=C:\Program Files\Java\jdk-25.0.2"
set "MAVEN_HOME=D:\develop\apache-maven-3.9.16"
set "PROJECT_POM=%~dp0pom.xml"

"%MAVEN_HOME%\bin\mvn.cmd" -B -f "%PROJECT_POM%" spring-boot:run %*

endlocal
