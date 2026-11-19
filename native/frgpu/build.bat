@echo off
rem Builds frgpu.dll with nvcc + MSVC. Output: native\frgpu\build\frgpu.dll
rem Requires the CUDA Toolkit (nvcc on PATH) and Visual Studio Build Tools with the C++ workload.
setlocal
set "VSWHERE=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe"
set "VCVARS="
if exist "%VSWHERE%" (
  for /f "usebackq delims=" %%i in (`"%VSWHERE%" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do set "VCVARS=%%i\VC\Auxiliary\Build\vcvars64.bat"
)
if not defined VCVARS (
  echo vcvars64.bat not found; install Visual Studio Build Tools with the C++ workload.
  exit /b 1
)
call "%VCVARS%" >nul || exit /b 1
cd /d "%~dp0"
if not exist build mkdir build
rem sm_120 = Blackwell (RTX 50 series); compute_120 PTX keeps newer GPUs working through JIT.
rem -fmad=false: no fused multiply-adds, so double arithmetic matches the Java reference bit for bit.
nvcc -O3 -std=c++17 -shared -fmad=false -Xcompiler "/MD /O2" ^
  -gencode arch=compute_120,code=sm_120 -gencode arch=compute_120,code=compute_120 ^
  -o build\frgpu.dll src\frgpu.cu src\pour.cu src\rescue.cu || exit /b 1
echo Built %~dp0build\frgpu.dll
