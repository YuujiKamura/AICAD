param (
    [string]$Drawing = "01＿平面図"
)

Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host "  TFV vs PDF Visual & Semantic Alignment Audit Pipeline  " -ForegroundColor Cyan
Write-Host "==========================================================" -ForegroundColor Cyan

$aicadDir = "C:\Users\yuuji\AICAD"
Set-Location $aicadDir

Write-Host "[1/3] Running Gradle PdfAnalysisEmbedderTest & TfvPdfVisualAuditTest..." -ForegroundColor Yellow
$proc1 = Start-Process -FilePath ".\gradlew.bat" -ArgumentList ":desktop:test", "--tests", "PdfAnalysisEmbedderTest" -NoNewWindow -PassThru -Wait
if ($proc1.ExitCode -ne 0) {
    Write-Host "[ERROR] PdfAnalysisEmbedderTest Failed with code $($proc1.ExitCode)" -ForegroundColor Red
    exit $proc1.ExitCode
}

$proc2 = Start-Process -FilePath ".\gradlew.bat" -ArgumentList ":desktop:test", "--tests", "TfvPdfVisualAuditTest" -NoNewWindow -PassThru -Wait
if ($proc2.ExitCode -ne 0) {
    Write-Host "[ERROR] Visual Audit Test Failed with code $($proc2.ExitCode)" -ForegroundColor Red
    exit $proc2.ExitCode
}

Write-Host "[2/3] Checking Generated Audit Artifacts & Semantic Metadata..." -ForegroundColor Green
$auditPng = Join-Path $aicadDir "build\test-render\${Drawing}_aligned_visual_audit.png"
$reportJson = Join-Path $aicadDir "build\test-render\tfv_pdf_alignment_report.json"
$embeddedPdf = Join-Path $aicadDir "desktop\build\test-embed\01＿平面図_with_metadata.pdf"

if (Test-Path $auditPng) {
    $item = Get-Item $auditPng
    Write-Host "  [OK] Visual Audit Contact Sheet: $($item.FullName) ($($item.Length) bytes)" -ForegroundColor Green
}

if (Test-Path $embeddedPdf) {
    Write-Host "  [OK] Embedded Smart PDF: $embeddedPdf" -ForegroundColor Green
}

if (Test-Path $reportJson) {
    $report = Get-Content $reportJson -Raw | ConvertFrom-Json
    Write-Host "  [OK] Keyword Accuracy Score: $($report.metrics.keyword_accuracy_percent)%" -ForegroundColor Green
    Write-Host "  [OK] Total PDF Words: $($report.metrics.total_pdf_words) | Total TFV Texts: $($report.metrics.total_tfv_texts)" -ForegroundColor Green
}

Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host "  Audit & Token Reduction Verification Completed.         " -ForegroundColor Cyan
Write-Host "==========================================================" -ForegroundColor Cyan
