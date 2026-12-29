@echo off
cd /d "%~dp0"

REM Load database settings from env.bat (copy env.bat.example -> env.bat and fill it in).
if not exist "env.bat" (
    echo [ERROR] env.bat not found.
    echo Copy env.bat.example to env.bat and fill in your database credentials.
    pause
    exit /b 1
)
call "env.bat"

if not exist "mysql-connector-j-8.0.33.jar" (
    echo [ERROR] mysql-connector-j-8.0.33.jar not found in this folder.
    echo Put the JDBC driver jar next to AuthServer.java and try again.
    pause
    exit /b 1
)

if not exist "AuthServer.class" (
    echo Compiling AuthServer.java ...
    javac -encoding UTF-8 AuthServer.java
    if errorlevel 1 (
        echo [ERROR] javac failed.
        pause
        exit /b 1
    )
)

echo Starting novoline auth server on port 8080 ...
java -cp ".;mysql-connector-j-8.0.33.jar" AuthServer
pause
