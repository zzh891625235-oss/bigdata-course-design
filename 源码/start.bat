@echo off
setlocal
cd /d "%~dp0"
title ��;AI һ������

echo.
echo  ============================================================
echo    ��;AI �� ��ѧ���ɳ��滮ƽ̨
echo    һ������
echo  ============================================================
echo.

REM ============================================================
REM  1. �������?
REM ============================================================
set MISSING=0

where java >nul 2>nul
if errorlevel 1 (
    echo   [ȱ��] java  ���� �밲װ JDK 8 �����ϣ����� bin Ŀ¼���� PATH
    set MISSING=1
) else (
    echo   [����] java
)

where mvn >nul 2>nul
if errorlevel 1 (
    echo   [ȱ��] mvn   ���� �밲װ Maven 3.6 ���ϣ����� bin Ŀ¼���� PATH
    set MISSING=1
) else (
    echo   [����] mvn
)

where node >nul 2>nul
if errorlevel 1 (
    echo   [ȱ��] node  ���� �밲װ Node.js 18 ����
    set MISSING=1
) else (
    echo   [����] node
)

where npm >nul 2>nul
if errorlevel 1 (
    echo   [ȱ��] npm   ���� �밲װ Node.js 18 ����
    set MISSING=1
) else (
    echo   [����] npm
)

if "%MISSING%"=="1" (
    echo.
    echo   ���Ȳ����������������װ��ɺ�����˫�����ļ���
    echo.
    pause
    exit /b 1
)

REM ============================================================
REM  2. ��ѡ���ȳ�ʼ�����ݿ�
REM     �÷��� start.bat init
REM ============================================================
if /i "%~1"=="init" (
    echo.
    echo   ���ڳ�ʼ�����ݿ�...
    echo.
    powershell -ExecutionPolicy Bypass -File "%~dp0scripts\init-db.ps1"
    if errorlevel 1 (
        echo.
        echo   [ʧ��] ���ݿ��ʼ��δ�ɹ�����鿴�Ϸ�������Ϣ��
        pause
        exit /b 1
    )
    echo.
    echo   ���ݿ��ʼ����ɣ�������������...
)

REM ���ݿ����Ӳ������������б��ļ�ǰ�� set DB_xxx=xxx ���ǣ�
REM Ĭ���� TiDB��4000 �˿ڣ�root �����룩���� MySQL �� set DB_PORT=3306 ������ DB_PASSWORD
if not defined DB_HOST set DB_HOST=192.168.71.129
if not defined DB_PORT set DB_PORT=4000
if not defined DB_PASSWORD set DB_PASSWORD=
if not defined MONGO_URI set "MONGO_URI=mongodb://192.168.71.129:27017,192.168.71.129:27018,192.168.71.129:27019/zhitu_ai?replicaSet=rs0&w=majority"
if not defined PD_URL set PD_URL=http://192.168.71.129:2379
if not defined VM_SSH_TARGET set VM_SSH_TARGET=zzh@192.168.71.129
if not defined REDIS_HOST set REDIS_HOST=192.168.71.129
if not defined REDIS_PORT set REDIS_PORT=6379
if not defined REDIS_PASSWORD set REDIS_PASSWORD=
REM ============================================================
REM  3. ������˿��Ƿ��ѱ�ռ��?
REM ============================================================
set PORT_BUSY=0

netstat -ano | findstr ":8080 " | findstr "LISTENING" >nul 2>nul
if not errorlevel 1 (
    echo.
    echo   [����] 8080 �˿��ѱ�ռ�ã���˿����Ѿ������С�?
    set PORT_BUSY=1
)

netstat -ano | findstr ":3000 " | findstr "LISTENING" >nul 2>nul
if not errorlevel 1 (
    echo.
    echo   [����] 3000 �˿��ѱ�ռ�ã�ǰ�˿����Ѿ������С�
    set PORT_BUSY=1
)

if "%PORT_BUSY%"=="1" (
    if /i not "%~1"=="force" (
        echo.
        echo   ����ֹͣ�������еķ��񣬶�ѡһ��
        echo     1^) �رձ���Ϊ����;AI ��ˡ�����;AI ǰ�ˡ��Ĵ���
        echo     2^) ֱ��˫����Ŀ��Ŀ¼�� stop.bat
        echo.
        echo   ȷ��Ҫ������һ�ݵĻ�����ִ��:  start.bat force
        echo.
        pause
        exit /b 1
    )
    echo.
    echo   [force] �Ѻ��Զ˿�ռ�ã�����������
)

REM ============================================================
REM ============================================================
REM  3.5 ���ģʽ��ֻ��������˿ڼ�飬�������κη���?
REM      �÷��� start.bat check
REM ============================================================
if /i "%~1"=="check" (
    echo.
    echo   [���ģʽ] ������˿ڼ����ɣ�δ�����κη���?
    echo.
    pause
    exit /b 0
)
REM  4. ǰ���������״�������Ҫ��װ��
REM ============================================================
if not exist "frontend\node_modules" (
    echo.
    echo   �״����У����ڰ�װǰ��������������Ҫ�����ӣ������ĵȴ�...
    pushd frontend
    call npm install --no-audit --no-fund
    popd
    if errorlevel 1 (
        echo.
        echo   [ʧ��] ǰ��������װʧ�ܣ�������������ԡ�?
        pause
        exit /b 1
    )
    echo   ǰ��������װ��ɡ�?
)

REM ============================================================
REM  5. ���������ǰ�ˣ�����һ���´��ڣ�?
REM ============================================================
echo.
echo   ����������ˣ��´��ڣ�?..
REM ע�⣺��Ҫ�� set д�������?cmd /k �
REM cmd �� "set X=v && cmd" ���?&& ǰ�Ŀո�һ���������ֵ��?
REM ��������ʵ�ʱ��?"123456 "����β��ո񣩶���֤ʧ�ܡ�?
REM start �������´��ڻ�̳б��ű��Ļ����������������ֱ���������ɡ�
start "Zhitu-Backend" /D "%~dp0backend" cmd /k "mvn spring-boot:run"

timeout /t 3 /nobreak >nul

echo   ��������ǰ�ˣ��´��ڣ�...
start "Zhitu-Frontend" /D "%~dp0frontend" cmd /k "npm run dev"

REM ============================================================
REM  6. ��ʾ��Ϣ
REM ============================================================
echo.
echo  ============================================================
echo    �������?
echo  ============================================================
echo.
echo    ǰ�˵�ַ : http://localhost:3000
echo    ��˵��?: http://localhost:8080/api/health
echo.
echo    演示账号 : 13700000001 / 123456   （学生，已预置完整数据）
echo    �����˺� : 13900000000 / 123456   ������Ա���ɽ�������̨��
echo.
echo    ˵��:
echo      * ��ϵ���� TiDB��Ĭ�� 4000 �˿ڣ���AI ������ MongoDB��Ĭ�� 27017��
echo      * ����ǰ��ȷ�������ⶼ�Ѿ������� start.bat init ��һ����ʼ����ϵ��
echo      * δ���� AI Key ʱϵͳ�����ڡ�����ģ��ģʽ�����������ȷ���?
echo      * �ɵ�¼���ڡ�API ���á�ҳ�������Լ��� Key������������ʵ��ģ��
echo      * �״����������Ҫ��������������Ҫ��?1-2 ����
echo.
echo    Լ 35 �����Զ��������������ʾ����ʧ�����ԵȺ��ֶ�ˢ�¡�?
echo.

timeout /t 35 /nobreak
start "" http://localhost:3000

echo.
echo  �رձ����ڲ���ֹͣ����
echo  ��Ҫֹͣʱ���ֱ𵽡���;AI ��ˡ�����;AI ǰ�ˡ����ڰ� Ctrl+C��
echo.
pause
exit /b 0

:finish
echo.
echo   ��ȡ����
echo.
pause
exit /b 0
