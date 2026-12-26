param([string]$Out)
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = 'Stop'
try {
    $text = Get-Clipboard -Raw
    [System.IO.File]::WriteAllText($Out, $text, (New-Object System.Text.UTF8Encoding($false)))
    Write-Output 'OK'
} catch {
    Write-Output ('ERROR: ' + $_.Exception.Message)
}
