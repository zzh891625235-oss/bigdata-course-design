@echo off
setlocal
cd /d "%~dp0"
title 智途AI 数据库初始化

echo.
echo  ============================================================
echo    智途AI · 数据库初始化
echo  ============================================================
echo.
echo    将依次执行 database 目录下的五个脚本:
echo      1. schema.sql            建库建表
echo      2. majors.sql            专业字典（175 个专业）
echo      3. data.sql              课程 / 知识点 / 演示账号
echo      4. competition-seed.sql  竞赛字典（101 场）
echo      5. bilibili-seed.sql     B 站公开课字典
echo.
echo    五个脚本均可重复执行，不会产生重复数据。
echo.

where mysql >nul 2>nul
if errorlevel 1 (
    echo   [缺少] mysql 命令
    echo.
    echo   请把 MySQL 的 bin 目录加入 PATH 环境变量，例如:
    echo     C:\Program Files\MySQL\MySQL Server 8.0\bin
    echo.
    pause
    exit /b 1
)

echo   默认连接 TiDB（127.0.0.1:4000，root 无密码）。
echo   如需改连 MySQL 或指定密码，用命令行执行:
echo         scripts\init-db.ps1 -DbPort 3306 -DbPassword 你的密码
echo.
echo   如果提示 Unknown column 之类的结构错误（旧数据库结构过时），
echo   可改为删库重建（会清空该库数据）：
echo         init-db.bat -Reset
echo.
echo   注意：对话 / 四年规划 / 简历这三类 AI 产物存放在 MongoDB，
echo         不在本脚本范围内，由后端启动时自动补齐演示数据。
echo.

powershell -ExecutionPolicy Bypass -File "%~dp0scripts\init-db.ps1" %*
if errorlevel 1 (
    echo.
    echo   [失败] 初始化未成功，请查看上方错误信息。
    pause
    exit /b 1
)

echo.
echo  完成后即可双击 start.bat 启动项目。
echo.
pause
exit /b 0
