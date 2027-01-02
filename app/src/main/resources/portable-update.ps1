param(
    [Parameter(Mandatory = $true)][string]$Target,
    [string]$Zip = '',
    [Parameter(Mandatory = $true)][string]$Log,
    # only wait for the bundled launcher of $Target (before a Setup, MSI or patch update)
    [switch]$WaitOnly,
    [int]$LauncherWaitSeconds = 300,
    [int]$PollMilliseconds = 500,
    [switch]$TestFailAfterPartialCopy,
    [string]$TestFailRestore = ''
)
# Portable update helper run after CloudStream.exe has exited. It validates the extracted
# payload before touching the old copy, waits (bounded) for a bundled E-Cloudstream Sync launcher
# to finish its final sync, replaces app, runtime and eimon-sync with rollback, and never
# touches the portable data folder or follows links/junctions.
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

function Write-Log([string]$Message) {
    $line = '{0} portable-update: {1}' -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $Message
    $dir = [System.IO.Path]::GetDirectoryName($Log)
    if ($dir -and -not [System.IO.Directory]::Exists($dir)) { [void][System.IO.Directory]::CreateDirectory($dir) }
    [System.IO.File]::AppendAllText($Log, $line + "`r`n", (New-Object System.Text.UTF8Encoding($false)))
}

function Test-EntryExists([string]$Path) {
    try { [void][System.IO.File]::GetAttributes($Path); return $true } catch { return $false }
}

function Test-IsReparse([string]$Path) {
    try { $attr = [System.IO.File]::GetAttributes($Path) } catch { return $false }
    return (($attr -band [System.IO.FileAttributes]::ReparsePoint) -ne 0)
}

function Test-IsDirectory([string]$Path) {
    try { $attr = [System.IO.File]::GetAttributes($Path) } catch { return $false }
    return (($attr -band [System.IO.FileAttributes]::Directory) -ne 0)
}

function Find-Reparse([string]$Root) {
    if (-not (Test-EntryExists $Root)) { return $null }
    if (Test-IsReparse $Root) { return $Root }
    if (-not (Test-IsDirectory $Root)) { return $null }
    $stack = New-Object 'System.Collections.Generic.Stack[string]'
    $stack.Push($Root)
    while ($stack.Count -gt 0) {
        $dir = $stack.Pop()
        foreach ($entry in [System.IO.Directory]::EnumerateFileSystemEntries($dir)) {
            if (Test-IsReparse $entry) { return $entry }
            if (Test-IsDirectory $entry) { $stack.Push($entry) }
        }
    }
    return $null
}

function Clear-ReadOnly([string]$Path) {
    if (-not (Test-EntryExists $Path)) { return }
    $attr = [System.IO.File]::GetAttributes($Path)
    if (($attr -band [System.IO.FileAttributes]::ReadOnly) -ne 0) {
        [System.IO.File]::SetAttributes($Path, ($attr -bxor [System.IO.FileAttributes]::ReadOnly))
    }
}

function Remove-SafeEntry([string]$Path) {
    if (-not (Test-EntryExists $Path)) { return }
    if (Test-IsReparse $Path) { throw "refusing to delete a link or junction: $Path" }
    if (Test-IsDirectory $Path) {
        $bad = Find-Reparse $Path
        if ($bad) { throw "refusing to delete a folder containing a link or junction: $bad" }
        # .NET refuses to delete read-only files; the tree was just checked to hold no links
        foreach ($entry in [System.IO.Directory]::EnumerateFileSystemEntries($Path, '*', [System.IO.SearchOption]::AllDirectories)) {
            Clear-ReadOnly $entry
        }
        Clear-ReadOnly $Path
        [System.IO.Directory]::Delete($Path, $true)
    } else {
        Clear-ReadOnly $Path
        [System.IO.File]::Delete($Path)
    }
}

function Test-SameOrInside([string]$Child, [string]$Parent) {
    $c = $Child.TrimEnd('\')
    $p = $Parent.TrimEnd('\')
    return ($c.Equals($p, [System.StringComparison]::OrdinalIgnoreCase) -or $c.StartsWith($p + '\', [System.StringComparison]::OrdinalIgnoreCase))
}

function Get-BundledLaunchers([string]$NodePath, [string]$ScriptPath) {
    $procs = @()
    try {
        if (Get-Command Get-CimInstance -ErrorAction SilentlyContinue) {
            $procs = @(Get-CimInstance Win32_Process -Filter "Name = 'node.exe'" -ErrorAction Stop)
        } else {
            $procs = @(Get-WmiObject Win32_Process -Filter "Name = 'node.exe'" -ErrorAction Stop)
        }
    } catch {
        $procs = @(Get-Process -Name node -ErrorAction SilentlyContinue | ForEach-Object {
                [pscustomobject]@{ ProcessId = $_.Id; ExecutablePath = $_.Path; CommandLine = $null }
            })
    }
    $found = @()
    foreach ($p in $procs) {
        $match = $false
        if ($p.ExecutablePath) {
            try {
                $exe = [System.IO.Path]::GetFullPath([string]$p.ExecutablePath)
                if ($exe.Equals($NodePath, [System.StringComparison]::OrdinalIgnoreCase)) { $match = $true }
            } catch { }
        }
        if ((-not $match) -and $p.CommandLine) {
            if (([string]$p.CommandLine).IndexOf($ScriptPath, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) { $match = $true }
        }
        if ($match) { $found += $p }
    }
    return $found
}

function Wait-BundledLaunchers([string]$Root) {
    $nodePath = Join-Path $Root 'eimon-sync\node.exe'
    $scriptPath = Join-Path $Root 'eimon-sync\src\launcher.mjs'
    $running = @(Get-BundledLaunchers $nodePath $scriptPath)
    if ($running.Count -eq 0) { return }
    $ids = ($running | ForEach-Object { $_.ProcessId }) -join ','
    Write-Log "waiting for bundled E-Cloudstream Sync launcher (pid $ids) to finish its final sync"
    $deadline = (Get-Date).AddSeconds($LauncherWaitSeconds)
    while ($true) {
        $running = @(Get-BundledLaunchers $nodePath $scriptPath)
        if ($running.Count -eq 0) { break }
        if ((Get-Date) -ge $deadline) { throw 'bundled E-Cloudstream Sync launcher is still running; update aborted without changing any files' }
        Start-Sleep -Milliseconds $PollMilliseconds
    }
    Write-Log 'bundled E-Cloudstream Sync launcher finished'
}

if ($WaitOnly) {
    try {
        Wait-BundledLaunchers ([System.IO.Path]::GetFullPath($Target).TrimEnd('\'))
        exit 0
    } catch {
        Write-Log ('failed: ' + $_.Exception.Message)
        exit 1
    }
}

$exitCode = 1
$extractDir = $null
$backupDir = $null
try {
    $targetFull = [System.IO.Path]::GetFullPath($Target).TrimEnd('\')
    $zipFull = [System.IO.Path]::GetFullPath($Zip)
    $logFull = [System.IO.Path]::GetFullPath($Log)
    $updateRoot = [System.IO.Path]::GetDirectoryName($zipFull)
    Write-Log "starting update (target=$targetFull)"
    $targetRoot = [System.IO.Path]::GetPathRoot($targetFull)
    if ($targetFull -ieq $targetRoot.TrimEnd('\')) { throw 'the target must not be a drive root' }
    if (-not $updateRoot) { throw 'the update folder is invalid' }
    if ((Test-SameOrInside $updateRoot $targetFull) -or (Test-SameOrInside $targetFull $updateRoot)) {
        throw 'the update folder and the portable folder overlap'
    }
    if (-not (Test-EntryExists $targetFull) -or -not (Test-IsDirectory $targetFull)) { throw 'the portable folder is missing' }
    if (Test-IsReparse $targetFull) { throw 'the portable folder is a link or junction' }
    $targetExe = Join-Path $targetFull 'CloudStream.exe'
    if (-not (Test-EntryExists $targetExe) -or -not [System.IO.File]::Exists($targetExe) -or (Test-IsReparse $targetExe)) {
        throw 'the portable launcher CloudStream.exe is missing'
    }
    foreach ($name in @('app', 'runtime')) {
        $dir = Join-Path $targetFull $name
        if (-not (Test-EntryExists $dir) -or -not (Test-IsDirectory $dir)) { throw "the portable $name folder is missing" }
        if (Test-IsReparse $dir) { throw "the portable $name is a link or junction" }
        $bad = Find-Reparse $dir
        if ($bad) { throw "the portable $name contains a link or junction" }
    }
    $oldSync = Join-Path $targetFull 'eimon-sync'
    if (Test-EntryExists $oldSync) {
        if (Test-IsReparse $oldSync) { throw 'the portable eimon-sync is a link or junction' }
        if (-not (Test-IsDirectory $oldSync)) { throw 'the portable eimon-sync is not a folder' }
        $bad = Find-Reparse $oldSync
        if ($bad) { throw 'the portable eimon-sync contains a link or junction' }
    }
    if (-not (Test-EntryExists $zipFull) -or -not [System.IO.File]::Exists($zipFull)) { throw 'the update zip is missing' }
    if (Test-IsReparse $zipFull) { throw 'the update zip is a link or junction' }

    $tar = Join-Path $env:SystemRoot 'System32\tar.exe'
    if (-not [System.IO.File]::Exists($tar)) { throw 'tar.exe was not found' }
    $extractDir = Join-Path $updateRoot ('portable-extract-' + [guid]::NewGuid().ToString('N'))
    [void][System.IO.Directory]::CreateDirectory($extractDir)
    if (Test-IsReparse $extractDir) { throw 'the extraction folder is a link or junction' }
    & $tar -xf $zipFull -C $extractDir
    $tarExit = $LASTEXITCODE
    if ($tarExit -ne 0) { throw "extracting the update failed (exit code $tarExit)" }

    $src = $null
    if ([System.IO.File]::Exists((Join-Path $extractDir 'CloudStream.exe'))) {
        $src = $extractDir
    } else {
        $dirs = @([System.IO.Directory]::GetDirectories($extractDir))
        $files = @([System.IO.Directory]::GetFiles($extractDir))
        if ($files.Count -eq 0 -and $dirs.Count -eq 1 -and [System.IO.File]::Exists((Join-Path $dirs[0] 'CloudStream.exe'))) { $src = $dirs[0] }
    }
    if (-not $src) { throw 'the update zip has no CloudStream.exe payload at its root' }
    $bad = Find-Reparse $extractDir
    if ($bad) { throw "the extracted update contains a link or junction: $bad" }
    foreach ($rel in @('CloudStream.exe', 'runtime\bin\javaw.exe', 'eimon-sync\node.exe', 'eimon-sync\src\launcher.mjs', 'eimon-sync\LICENSE-node.txt')) {
        $p = Join-Path $src $rel
        if (-not [System.IO.File]::Exists($p) -or (Test-IsReparse $p)) { throw "the update payload is missing $rel" }
        if ((New-Object System.IO.FileInfo $p).Length -le 0) { throw "the update payload has an empty $rel" }
    }
    $appDir = Join-Path $src 'app'
    if (-not (Test-IsDirectory $appDir) -or @([System.IO.Directory]::GetFileSystemEntries($appDir)).Count -eq 0) { throw 'the update payload has no app folder' }
    if (Test-EntryExists (Join-Path $src 'data')) { throw 'the update payload contains a data folder' }

    $payloadEntries = @([System.IO.Directory]::GetFileSystemEntries($src) | Where-Object { [System.IO.Path]::GetFileName($_) -ine 'data' })
    foreach ($entry in $payloadEntries) {
        $name = [System.IO.Path]::GetFileName($entry)
        $dest = Join-Path $targetFull $name
        if (Test-EntryExists $dest) {
            if (Test-IsReparse $dest) { throw "the portable $name is a link or junction" }
            if (Test-IsDirectory $dest) {
                $bad = Find-Reparse $dest
                if ($bad) { throw "the portable $name contains a link or junction" }
            }
        }
    }

    Wait-BundledLaunchers $targetFull

    $backupDir = Join-Path $targetFull ('.cloudstream-update-backup-' + [guid]::NewGuid().ToString('N'))
    if (Test-EntryExists $backupDir) { throw 'the backup folder already exists' }
    [void][System.IO.Directory]::CreateDirectory($backupDir)
    $movedDirs = @()
    $copiedFiles = @()
    $copyStarted = $false
    try {
        foreach ($entry in $payloadEntries) {
            $name = [System.IO.Path]::GetFileName($entry)
            $dest = Join-Path $targetFull $name
            if (-not (Test-EntryExists $dest)) { continue }
            $saved = Join-Path $backupDir $name
            if (Test-IsDirectory $dest) {
                [System.IO.Directory]::Move($dest, $saved)
                $movedDirs += $name
            } else {
                [System.IO.File]::Copy($dest, $saved, $true)
                $copiedFiles += $name
            }
        }
        $robocopy = Join-Path $env:SystemRoot 'System32\robocopy.exe'
        if (-not [System.IO.File]::Exists($robocopy)) { throw 'robocopy.exe was not found' }
        $copyStarted = $true
        if ($TestFailAfterPartialCopy) {
            [System.IO.File]::Copy((Join-Path $src 'CloudStream.exe'), (Join-Path $targetFull 'CloudStream.exe'), $true)
            [void][System.IO.Directory]::CreateDirectory((Join-Path $targetFull 'app'))
            [System.IO.File]::WriteAllText((Join-Path $targetFull 'app\new.jar'), 'partial')
            throw 'injected test failure after partial copy'
        }
        # the saved copies above keep the read-only attribute; the files about to be overwritten must not have it
        foreach ($name in $copiedFiles) { Clear-ReadOnly (Join-Path $targetFull $name) }
        # only the data folder at the root is the person's; a folder of that name deeper in the payload is program files
        & $robocopy $src $targetFull /E /XD (Join-Path $src 'data') /R:3 /W:1 /NFL /NDL /NJH /NJS /NP | Out-Null
        $rc = $LASTEXITCODE
        if ($rc -ge 8) { throw "copying the update payload failed (robocopy exit code $rc)" }
        foreach ($rel in @('CloudStream.exe', 'runtime\bin\javaw.exe', 'eimon-sync\node.exe', 'eimon-sync\src\launcher.mjs', 'eimon-sync\LICENSE-node.txt')) {
            $p = Join-Path $targetFull $rel
            if (-not [System.IO.File]::Exists($p) -or (Test-IsReparse $p)) { throw "the updated folder is missing $rel" }
        }
        try {
            foreach ($name in $movedDirs) {
                $old = Join-Path $backupDir $name
                if (Test-EntryExists $old) { Remove-SafeEntry $old }
            }
            foreach ($name in $copiedFiles) {
                $old = Join-Path $backupDir $name
                if (Test-EntryExists $old) { Remove-SafeEntry $old }
            }
            if (@([System.IO.Directory]::GetFileSystemEntries($backupDir)).Count -eq 0) { [System.IO.Directory]::Delete($backupDir) }
            $backupDir = $null
        } catch {
            Write-Log "update applied, but the old backup could not be fully removed: $($_.Exception.Message); kept at $backupDir"
        }
        Write-Log 'update applied; app, runtime and eimon-sync replaced from the verified payload'
        $exitCode = 0
    } catch {
        $failure = $_.Exception.Message
        Write-Log "update failed: $failure; restoring the previous files"
        if ($copyStarted) {
            foreach ($entry in $payloadEntries) {
                $name = [System.IO.Path]::GetFileName($entry)
                $dest = Join-Path $targetFull $name
                try { Remove-SafeEntry $dest } catch { Write-Log "rollback: could not remove new $name : $($_.Exception.Message)" }
            }
        }
        $restoreFailed = $false
        foreach ($name in $movedDirs) {
            $saved = Join-Path $backupDir $name
            $dest = Join-Path $targetFull $name
            if ($TestFailRestore -ieq $name) {
                $restoreFailed = $true
                Write-Log "rollback: could not restore $name (test-injected failure); recovery copy kept at $saved"
                continue
            }
            try {
                if (Test-EntryExists $saved) { [System.IO.Directory]::Move($saved, $dest) }
                else { $restoreFailed = $true; Write-Log "rollback: recovery copy for $name is missing" }
            } catch {
                $restoreFailed = $true
                Write-Log "rollback: could not restore $name : $($_.Exception.Message)"
            }
        }
        foreach ($name in $copiedFiles) {
            $saved = Join-Path $backupDir $name
            $restored = $false
            try {
                if ($TestFailRestore -ieq $name) {
                    $restoreFailed = $true
                    Write-Log "rollback: could not restore file $name (test-injected failure); recovery copy kept at $saved"
                } elseif ([System.IO.File]::Exists($saved)) {
                    Clear-ReadOnly (Join-Path $targetFull $name)
                    [System.IO.File]::Copy($saved, (Join-Path $targetFull $name), $true)
                    $restored = $true
                } else {
                    $restoreFailed = $true
                    Write-Log "rollback: recovery copy for file $name is missing"
                }
            } catch {
                $restoreFailed = $true
                Write-Log "rollback: could not restore file $name : $($_.Exception.Message)"
            }
            if ($restored) {
                try { Remove-SafeEntry $saved } catch { Write-Log "rollback: restored $name but could not remove its recovery copy: $($_.Exception.Message)" }
            }
        }
        try {
            if ($backupDir -and [System.IO.Directory]::Exists($backupDir)) {
                $left = @([System.IO.Directory]::GetFileSystemEntries($backupDir)).Count
                if ($left -eq 0 -and -not $restoreFailed) {
                    [System.IO.Directory]::Delete($backupDir)
                    $backupDir = $null
                } elseif ($left -gt 0) {
                    $restoreFailed = $true
                }
            }
        } catch {
            $restoreFailed = $true
            Write-Log "rollback: could not inspect the backup folder: $($_.Exception.Message)"
        }
        if ($restoreFailed -and $backupDir) {
            Write-Log "RECOVERY: the previous files could not all be restored automatically; recovery files kept at: $backupDir"
            try {
                $recoveryNote = Join-Path ([System.IO.Path]::GetDirectoryName($logFull)) 'portable-update-recovery.txt'
                $recoveryText = "Some previous e-cloudstream files could not be restored automatically.`r`nRecovery files kept at: $backupDir`r`n"
                [System.IO.File]::WriteAllText($recoveryNote, $recoveryText, (New-Object System.Text.UTF8Encoding($false)))
            } catch {
                Write-Log "rollback: could not write the recovery note: $($_.Exception.Message)"
            }
        }
        throw
    }
} catch {
    Write-Log ('failed: ' + $_.Exception.Message)
    $exitCode = 1
} finally {
    if ($extractDir -and [System.IO.Directory]::Exists($extractDir)) {
        try {
            Remove-SafeEntry $extractDir
        } catch {
            Write-Log "could not clean the extraction folder: $($_.Exception.Message)"
        }
    }
}
exit $exitCode
