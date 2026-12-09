param([string]$File)
$dirs = @("$env:USERPROFILE\Downloads", "$env:USERPROFILE\Desktop", "$env:USERPROFILE\Documents", ".")
if (-not $File) {
    $cands = Get-ChildItem -Path $dirs -Filter "*.json" -EA SilentlyContinue |
        Where-Object { $_.Name -notlike "*_cleaned.json" } |
        Sort-Object LastWriteTime -Descending
    foreach ($c in $cands) {
        try {
            $test = Get-Content $c.FullName -Raw -Encoding UTF8 | ConvertFrom-Json
            if ($null -ne $test.history -and $null -ne $test.tracks) {
                $File = $c.FullName; break
            }
        } catch {}
    }
}
if (-not $File -or -not (Test-Path $File)) {
    Write-Host "Fichier JSON introuvable. Lance : .\clean.ps1 'chemin\fichier.json'" -ForegroundColor Red
    exit 1
}
$fullIn = (Resolve-Path $File).Path
$dir = Split-Path $fullIn
$name = [IO.Path]::GetFileNameWithoutExtension($fullIn)
$outFile = Join-Path $dir "${name}_cleaned.json"
Write-Host "Traitement de : $fullIn" -ForegroundColor Cyan
$data = Get-Content $fullIn -Raw -Encoding UTF8 | ConvertFrom-Json

function Get-Dur($e) {
    foreach ($k in @('durationMs','duration','playedMs')) {
        if ($null -ne $e.$k) { return [long]$e.$k }
    }
    return 0L
}
function Set-Dur($e, [long]$v) {
    foreach ($k in @('durationMs','duration','playedMs')) {
        if ($null -ne $e.PSObject.Properties[$k]) { $e.$k = $v; return }
    }
    $e | Add-Member -NotePropertyName 'durationMs' -NotePropertyValue $v -Force
}
function Get-Len($e) {
    foreach ($k in @('trackDurationMs','totalTrackDurationMs','lengthMs')) {
        if ($null -ne $e.$k -and [long]$e.$k -gt 0) { return [long]$e.$k }
    }
    return 0L
}
function Get-Key($e) {
    $t = if ($e.title) { $e.title.ToString().Trim().ToLower() } else { '' }
    $a = if ($e.artist) { $e.artist.ToString().Trim().ToLower() } else { '' }
    return "$t|||$a"
}

$oldH = $data.history.Count
$oldT = $data.tracks.Count

$filtered = $data.history | Where-Object {
    $t = if ($_.title) { $_.title.ToString().ToLower() } else { '' }
    $u = if ($_.uri) { $_.uri.ToString().ToLower() } else { '' }
    $noise = ($t -match 'mise à jour de la bibliothèque') -or
             ($u -eq 'local://primary/flac music' -and -not $_.artist)
    (-not $noise) -and ((Get-Dur $_) -ge 50)
} | Sort-Object { [long]$_.timestamp }

$deduped = [System.Collections.Generic.List[object]]::new()
foreach ($item in $filtered) {
    if ($deduped.Count -gt 0) {
        $prev = $deduped[$deduped.Count - 1]
        $same = (Get-Key $item) -eq (Get-Key $prev)
        $both0 = ($item.isPlay -eq 0) -and ($prev.isPlay -eq 0)
        $dDiff = [Math]::Abs((Get-Dur $item) - (Get-Dur $prev))
        $tDiff = [Math]::Abs([long]$item.timestamp - [long]$prev.timestamp)
        if ($same -and $both0 -and $dDiff -le 500 -and $tDiff -le 120000) {
            continue
        }
    }
    $deduped.Add($item.PSObject.Copy())
}

$sessions = [System.Collections.Generic.List[object]]::new()
foreach ($item in $deduped) {
    if ($sessions.Count -eq 0) {
        $g = [System.Collections.Generic.List[object]]::new()
        $g.Add($item); $sessions.Add($g); continue
    }
    $lastG = $sessions[$sessions.Count - 1]
    $prev = $lastG[$lastG.Count - 1]
    $same = (Get-Key $item) -eq (Get-Key $prev)
    $gap = [long]$item.timestamp - [long]$prev.timestamp
    $has1 = ($lastG | Where-Object { $_.isPlay -eq 1 }).Count -gt 0
    $new1 = ($item.isPlay -eq 1) -and $has1 -and ($gap -gt 20000)
    if ($same -and $gap -le 180000 -and (-not $new1)) {
        $lastG.Add($item)
    } else {
        $g = [System.Collections.Generic.List[object]]::new()
        $g.Add($item); $sessions.Add($g)
    }
}

$cleanH = [System.Collections.Generic.List[object]]::new()
foreach ($g in $sessions) {
    if ($g.Count -eq 1) { $cleanH.Add($g[0]); continue }
    $plays = @($g | Where-Object { $_.isPlay -eq 1 })
    $tails = @($g | Where-Object { $_.isPlay -eq 0 })
    $slices = @($g | Where-Object { (Get-Dur $_) -le 6000 })

    if ($slices.Count -ge 3 -and $plays.Count -gt 0) {
        $main = ($plays | Sort-Object { Get-Dur $_ } -Descending)[0].PSObject.Copy()
        $len = Get-Len $main
        if ($len -gt 0 -and (Get-Dur $main) -gt $len) { Set-Dur $main $len }
        $cleanH.Add($main)
    } elseif ($slices.Count -ge 3) {
        $merged = $g[$g.Count - 1].PSObject.Copy()
        $sum = ($g | ForEach-Object { Get-Dur $_ } | Measure-Object -Sum).Sum
        $len = Get-Len $merged
        if ($len -gt 0 -and $sum -gt $len) { $sum = $len }
        Set-Dur $merged $sum
        $cleanH.Add($merged)
    } elseif ($plays.Count -gt 0) {
        $main = $plays[0].PSObject.Copy()
        $len = Get-Len $main
        $cleanH.Add($main)
        if ($tails.Count -gt 0) {
            $tail = $tails[0].PSObject.Copy()
            if ($len -gt 0) {
                $rem = [Math]::Max(0L, $len - (Get-Dur $main))
                if ($rem -gt 0 -and (Get-Dur $tail) -gt $rem) { Set-Dur $tail $rem }
            }
            if ((Get-Dur $tail) -ge 50) { $cleanH.Add($tail) }
        }
    } else {
        $cleanH.Add($g[0].PSObject.Copy())
    }
}

$stats = @{}
foreach ($item in $cleanH) {
    $k = Get-Key $item
    if (-not $stats.ContainsKey($k)) {
        $stats[$k] = @{ dur = 0L; plays = 0; valid = $false }
    }
    $stats[$k].dur += Get-Dur $item
    if ($item.isPlay -eq 1) { $stats[$k].plays++; $stats[$k].valid = $true }
}

$cleanT = @(foreach ($t in $data.tracks) {
    $k = Get-Key $t
    if ($stats.ContainsKey($k) -and $stats[$k].valid) {
        $tc = $t.PSObject.Copy()
        $tc.totalDurationMs = $stats[$k].dur
        $tc.playCount = $stats[$k].plays
        $tc
    }
}) | Sort-Object { [long]$_.totalDurationMs } -Descending

$data.history = @($cleanH)
$data.tracks = @($cleanT)
$utf8NoBom = [Text.UTF8Encoding]::new($false)
[IO.File]::WriteAllText($outFile, ($data | ConvertTo-Json -Depth 10), $utf8NoBom)
Write-Host "OK -> $outFile" -ForegroundColor Green
Write-Host "history : $oldH -> $($cleanH.Count) | tracks : $oldT -> $($cleanT.Count)" -ForegroundColor Green
