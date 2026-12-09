@echo off
chcp 936 >nul
cd /d "%~dp0"
title TodoList 局域网服务 手机访问用
set PORT=8765
set PYCMD=

echo.
echo   TodoList 局域网服务  --  手机访问用
echo   =================================================
echo   手机先连【和这台电脑同一个 WiFi】，然后在手机浏览器
echo   里完整输入下面这个地址（含端口号）：
echo.
powershell -NoProfile -Command "$a = Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' -and $_.InterfaceAlias -notmatch 'VMware|VirtualBox|TUN|TAP|Loopback|vEthernet|Hyper-V|WSL' }; if (-not $a) { [Console]::WriteLine('      (没有找到局域网地址，请确认电脑已连 WiFi 或网线)') }; $a | ForEach-Object { [Console]::WriteLine('      http://' + $_.IPAddress + ':' + $env:PORT + '/index.html   [' + $_.InterfaceAlias + ']') }"
echo.
echo   -------------------------------------------------
echo   手机上能做的：看界面、打字记任务、勾选、传图片、看图表
echo   不能做的：语音输入（局域网 http 地址浏览器禁麦克风）
echo   注意：手机上是一份独立数据，和电脑上的不互通
echo   =================================================
echo   关掉这个窗口就停止服务。
echo.

where python >nul 2>nul
if not errorlevel 1 set PYCMD=python
if not defined PYCMD where py >nul 2>nul
if not defined PYCMD if not errorlevel 1 set PYCMD=py

if not defined PYCMD (
  echo   [x] 没有找到 Python，无法启动。
  echo.
  pause
  exit /b
)

echo   正在用 %PYCMD% 启动...
echo.

%PYCMD% -m http.server %PORT% --bind 0.0.0.0

echo.
echo   -------------------------------------------------
echo   服务已停止。如果手机打不开页面，常见原因：
echo     1. 手机和电脑不在同一个 WiFi
echo     2. 端口 %PORT% 被占用，关掉之前打开的黑色窗口再试
echo     3. Windows 防火墙拦截了 Python，选允许访问
echo.
pause
