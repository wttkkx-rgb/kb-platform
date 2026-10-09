@echo off
chcp 65001 >nul
setlocal

REM ============================================================
REM  kb-java 开发环境启动脚本
REM
REM  为什么要有这个脚本：
REM  1) 本机 Git Bash 里直接调 mvn 会报 ClassNotFoundException（路径被吃掉），
REM     必须走 Windows 的 mvn.cmd 入口。
REM  2) 某些沙箱/容器会话会临时注入环境变量 SERVER__PORT，而它的优先级高于
REM     application.yml，会把 8081 盖掉。KbApplication 里已做系统属性兜底，
REM     所以这里不用额外传 --server.port。
REM     如需临时换端口，把参数加在最后，例如： %* --server.port=9000
REM ============================================================

set "JAVA_HOME=C:\Program Files\Java\jdk-25.0.2"
set "MAVEN_HOME=D:\develop\apache-maven-3.9.16"
set "PROJECT_POM=%~dp0pom.xml"

"%MAVEN_HOME%\bin\mvn.cmd" -B -f "%PROJECT_POM%" spring-boot:run %*

endlocal
