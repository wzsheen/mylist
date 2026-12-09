@echo off
chcp 936 >nul
cd /d "%~dp0"
title MyList 本地服务
set PORT=8765
set PYCMD=

echo.
echo   MyList 本地服务
echo   -------------------------------------------------
echo   地址： http://localhost:%PORT%/
echo   语音输入需要这个窗口保持运行，关掉窗口即停止。
echo   -------------------------------------------------
echo.

where python >nul 2>nul
if not errorlevel 1 set PYCMD=python
if not defined PYCMD where py >nul 2>nul
if not defined PYCMD if not errorlevel 1 set PYCMD=py

if not defined PYCMD (
  echo   [x] 没有找到 Python，无法启动本地服务。
  echo.
  echo   仍然可以直接双击 index.html 使用，
  echo   但那样打开时语音输入会被浏览器禁用。
  echo   装好 Python 后再双击本文件即可。
  echo.
  pause
  exit /b
)

echo   正在用 %PYCMD% 启动，浏览器会自动打开...
echo.

start "" cmd /c "timeout /t 2 >nul && start http://localhost:%PORT%/index.html"

%PYCMD% -m http.server %PORT% --bind 127.0.0.1

echo.
echo   -------------------------------------------------
echo   服务已停止。如果浏览器打不开页面，常见原因：
echo     1. 端口 %PORT% 被占用，关掉之前打开的黑色窗口再试
echo     2. Windows 防火墙拦截了 Python
echo.
pause
