param(
    [Parameter(Mandatory)] [string] $JavaHome,
    [Parameter(Mandatory)] [string] $OutputDirectory
)

$ErrorActionPreference = 'Stop'
$vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio/Installer/vswhere.exe'
$vs = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
if (!$vs) { throw 'Visual Studio C++ x64 Build Tools and a Windows SDK are required.' }
$vcvars = Join-Path $vs 'VC/Auxiliary/Build/vcvars64.bat'
New-Item -ItemType Directory -Path $OutputDirectory -Force | Out-Null
Push-Location -LiteralPath $OutputDirectory
try {
    $env:AICAD_VCVARS = $vcvars
    $env:AICAD_NATIVE_SOURCE = Join-Path $PSScriptRoot 'ghostty_surface.cpp'
    $env:AICAD_JNI_HEADERS = Join-Path $JavaHome 'include'
    & cmd.exe /d /c 'call "%AICAD_VCVARS%" && cl /nologo /O2 /W4 /std:c++17 /EHsc /MT /LD /I"%AICAD_JNI_HEADERS%" /I"%AICAD_JNI_HEADERS%\win32" "%AICAD_NATIVE_SOURCE%" /link /OUT:aicad-ghostty-surface.dll d3d11.lib'
    if ($LASTEXITCODE -ne 0) { throw "Native build failed ($LASTEXITCODE)." }
} finally {
    Pop-Location
}
