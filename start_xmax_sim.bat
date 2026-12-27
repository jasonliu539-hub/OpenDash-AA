@echo off
chcp 65001 >nul
title Yamaha XMAX 300 (2026) NaviLite Simulator
cd /d "%~dp0"
python receiver.py %*
if errorlevel 1 pause
