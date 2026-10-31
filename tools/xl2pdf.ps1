param(
  [Parameter(Mandatory=$true)][string]$src,
  [Parameter(Mandatory=$true)][string]$out
)
$src = [System.IO.Path]::GetFullPath($src)
$out = [System.IO.Path]::GetFullPath($out)
if (-not (Test-Path -LiteralPath $src -PathType Leaf)) { throw "Input workbook not found: $src" }
if (Test-Path -LiteralPath $out) { throw "Refusing to overwrite output: $out" }
$outDir = Split-Path -Parent ([System.IO.Path]::GetFullPath($out))
if (-not (Test-Path -LiteralPath $outDir -PathType Container)) { throw "Output directory not found: $outDir" }
$xl = New-Object -ComObject Excel.Application
$xl.Visible = $false; $xl.DisplayAlerts = $false
$wb = $null
try {
  $wb = $xl.Workbooks.Open($src, 0, $true)
  $wb.Worksheets.Item(1).ExportAsFixedFormat(0, $out)
  "ok $out"
} catch {
  if (Test-Path -LiteralPath $out) { Remove-Item -LiteralPath $out -Force }
  throw
} finally {
  if ($null -ne $wb) { $wb.Close($false); [void][Runtime.InteropServices.Marshal]::ReleaseComObject($wb) }
  $xl.Quit(); [void][Runtime.InteropServices.Marshal]::ReleaseComObject($xl)
}
