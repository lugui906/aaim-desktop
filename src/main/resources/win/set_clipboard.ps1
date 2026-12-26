param([string]$Path)
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = 'Stop'
try {
    $text = [System.IO.File]::ReadAllText($Path, [System.Text.Encoding]::UTF8)
    Set-Clipboard -Value $text
    Write-Output 'OK'
} catch {
    Write-Output ('ERROR: ' + $_.Exception.Message)
}
