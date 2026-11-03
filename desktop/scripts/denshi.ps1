# 電子納品の道具(DenshiConvertMain)の 1 コマンド起動 (2026-11-03)。
#
#   pwsh -File desktop/scripts/denshi.ps1 --dns2-diff <前の DB> <後の DB>
#   pwsh -File desktop/scripts/denshi.ps1 --dns2-show <DB> Docs
#   pwsh -File desktop/scripts/denshi.ps1 --check a.sfc
#   pwsh -File desktop/scripts/denshi.ps1 -NoBuild ...     (コンパイルを飛ばす)
#   pwsh -File desktop/scripts/denshi.ps1 -Main Dns2ManagerMainKt <DSSnnn/DNS2> <登録予定表.tsv> --local-drive I:   (登録台帳アプリ)
#
# 差分コンパイル → java 直起動(gradle run は毎回 20-30 秒かかるため)。出力は UTF-8。
[CmdletBinding(PositionalBinding = $false)]
param([switch]$NoBuild, [string]$Main = "DenshiConvertMainKt", [Parameter(ValueFromRemainingArguments = $true)][string[]]$Rest)
$ErrorActionPreference = "Stop"
$repo = Resolve-Path (Join-Path $PSScriptRoot "../..")
$cpFile = Join-Path $repo "desktop/build/viewer-classpath.txt"
if (-not $NoBuild) {
    Push-Location $repo
    & ./gradlew :desktop:compileKotlin :desktop:dumpRuntimeClasspath -q
    if ($LASTEXITCODE -ne 0) { Pop-Location; throw "compile failed" }
    Pop-Location
}
$cp = (Get-Content $cpFile -Raw).Trim() -replace '^-cp\s+', '' -replace '"', ''
[Console]::OutputEncoding = [Text.Encoding]::UTF8
# PATH の java は古いことがある(クラスは 21 でコンパイル)。JAVA_HOME → gradle と同じ JDK 21 の順に探す
$java = if ($env:JAVA_HOME -and (Test-Path "$env:JAVA_HOME/bin/java.exe")) { "$env:JAVA_HOME/bin/java.exe" } else { "C:/Program Files/Java/jdk-21/bin/java.exe" }
& $java "-Dstdout.encoding=UTF-8" -cp $cp $Main @Rest
exit $LASTEXITCODE
