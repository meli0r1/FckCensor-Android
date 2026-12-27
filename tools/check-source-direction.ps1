$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path $PSScriptRoot -Parent
$sourceFiles = & git -c ('safe.directory=' + $projectRoot.Replace('\','/')) -C $projectRoot ls-files --cached --others --exclude-standard
if ($LASTEXITCODE -ne 0) { throw 'Cannot enumerate source files.' }
$checkedFiles = 0
foreach ($sourcePath in $sourceFiles) {
    if ($sourcePath -notmatch '\.(kt|kts|java|xml|gradle|pro|md|ps1)$') { continue }
    $text = [IO.File]::ReadAllText((Join-Path $projectRoot $sourcePath))
    # Reject directional controls anywhere, stricter than the detector's comment/string checks.
    if ($text -match '[\u061C\u200E\u200F\u202A-\u202E\u2066-\u2069]') {
        throw "Directional control character found in $sourcePath"
    }
    $checkedFiles++
}
Write-Output "Checked $checkedFiles source documents: no Unicode directional control characters."
