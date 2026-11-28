@echo off
chcp 65001 >nul
setlocal
title Antigravity Remote - PC Bridge (Cloudflared Tunnel)

call "%~dp0start-bridge.bat" --cloudflared %*
