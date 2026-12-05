@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

if not exist ".venv\Scripts\python.exe" (
  echo [ERROR] 未找到 .venv，请先执行:
  echo     uv venv --python 3.12 .venv
  echo     uv pip install --python .venv\Scripts\python.exe sherpa-onnx fastapi "uvicorn[standard]" websockets numpy psutil python-multipart pyaudiowpatch
  pause
  exit /b 1
)

set PYTHONUTF8=1
echo ================================================================
echo   Parakeet 法语准实时转写工作台
echo   启动后浏览器访问 http://127.0.0.1:8765 （端口占用会自动顺延）
echo ================================================================
echo.

.venv\Scripts\python.exe scripts\serve.py %1
pause
