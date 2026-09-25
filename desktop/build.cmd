@echo off
rem One-click publish: framework-dependent single-file EXE (needs .NET 8 Desktop Runtime x64).
setlocal
cd /d "%~dp0"
dotnet publish src\Emo.Desktop -c Release -r win-x64 --self-contained false -p:PublishSingleFile=true -o publish
if errorlevel 1 (
  echo Сборка не удалась.
  exit /b 1
)
echo Готово: %~dp0publish\EMO.exe
endlocal
