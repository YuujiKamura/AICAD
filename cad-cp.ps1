# CAD viewer の control plane (127.0.0.1:9876) に 1 行コマンドを送る汎用クライアント。
#
# プロトコル (Main.kt LaunchedEffect 内):
#   open  <abs-path>            ── DXF を再起動なしで差し替え
#   zoom  <factor>              ── 現 scale に factor 倍率を乗算
#   pan   <dx> <dy>             ── current offset に (dx, dy) 加算
#   view  <scale> <ox> <oy>     ── 絶対値で scale + offset を set
#   fit                         ── initial scale / offset を null にして全体フィット再計算
#   state                       ── 現在の scale + offset を返す
#
# 使い方:
#   pwsh -File desktop/scripts/cad-cp.ps1 "fit"
#   pwsh -File desktop/scripts/cad-cp.ps1 "zoom 2.0"
#   pwsh -File desktop/scripts/cad-cp.ps1 "pan 100 -50"
#   pwsh -File desktop/scripts/cad-cp.ps1 "view 0.05 100 800"
#   pwsh -File desktop/scripts/cad-cp.ps1 "state"
#   pwsh -File desktop/scripts/cad-cp.ps1 "open C:/path/to/sample.dxf"

param(
    [Parameter(Mandatory=$true, Position=0, ValueFromRemainingArguments=$true)][string[]]$Args,
    [string]$CpHost = "127.0.0.1",
    [int]$CpPort = 0,
    [string]$Tab = "",
    [string]$Session = ""
)

$ErrorActionPreference = "Stop"

function Resolve-SessionKey([string]$RawSession, [string]$RawPipe) {
    $src = if ($RawSession) { $RawSession } elseif ($RawPipe) { $RawPipe } else { "" }
    if (-not $src) { return "" }
    $leaf = ($src.Trim() -split '[\\/]')[-1]
    if ($leaf -match '(ghostty-\d+)') { return $Matches[1] }
    return ($leaf -replace '[^A-Za-z0-9_-]', '_')
}

if ($CpPort -le 0) {
    if ($Tab) {
        $surfDir = Join-Path $env:USERPROFILE ".aicad\surfaces"
        $safeTab = ($Tab.Trim() -replace '^id=', '') -replace '[^A-Za-z0-9_-]', '_'
        if (-not $safeTab) { $safeTab = "default" }
        $safeSession = Resolve-SessionKey $Session $(if ($env:GHOSTTY_SESSION) { $env:GHOSTTY_SESSION } else { $env:GHOSTTY_PIPE })

        $candidates = @()
        if ($safeSession) {
            $scoped = Join-Path $surfDir "${safeSession}__${safeTab}.json"
            if (Test-Path $scoped) { $candidates += Get-Item $scoped }
        } else {
            if (Test-Path $surfDir) {
                $candidates += Get-ChildItem -Path $surfDir -Filter "*__${safeTab}.json" -ErrorAction SilentlyContinue
                $legacy = Join-Path $surfDir "${safeTab}.json"
                if (Test-Path $legacy) { $candidates += Get-Item $legacy }
            }
        }

        $live = @()
        foreach ($f in $candidates) {
            try {
                $info = Get-Content $f.FullName -Raw | ConvertFrom-Json
                if ($info.pid -and (Get-Process -Id ([int]$info.pid) -ErrorAction SilentlyContinue)) {
                    $live += [pscustomobject]@{ File = $f; Info = $info }
                } else {
                    Remove-Item $f.FullName -Force -ErrorAction SilentlyContinue
                }
            } catch {
                # Ignore malformed registration
            }
        }

        if ($live.Count -eq 0) {
            throw "No live AICAD surface found for tab '$Tab' (session='$safeSession') in $surfDir"
        }
        if ($live.Count -gt 1) {
            $names = ($live | ForEach-Object { $_.File.Name }) -join ", "
            throw "Ambiguous live AICAD surfaces for tab '$Tab': $names. Pass -Session <ghostty-PID> or -CpPort <port>."
        }
        $CpPort = [int]$live[0].Info.port
    } else {
        $CpPort = 9876
    }
}
$message = ($Args -join " ").Trim()

$client = New-Object System.Net.Sockets.TcpClient
$client.Connect($CpHost, $CpPort)
$stream = $client.GetStream()
$writer = New-Object System.IO.StreamWriter($stream, [System.Text.UTF8Encoding]::new($false))
$reader = New-Object System.IO.StreamReader($stream, [System.Text.UTF8Encoding]::new($false))
$writer.WriteLine($message)
$writer.Flush()
$response = $reader.ReadLine()
Write-Host "[cad-cp] $response"
$client.Close()
