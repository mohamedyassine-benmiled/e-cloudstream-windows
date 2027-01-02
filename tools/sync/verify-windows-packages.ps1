# Verifies the bundled E-Cloudstream Sync launcher and pinned Node.js runtime in the
# Windows portable folder, installer app image, MSI and setup executable.
# Read-only: never installs, launches the app, or touches real user data.
param(
    [string]$PortableDir = '',
    [string]$PortableZip = '',
    [string]$InstallerImage = '',
    [string]$Msi = '',
    [string]$SetupExe = '',
    [switch]$SkipMsi,
    [switch]$SkipSetupExe,
    [switch]$SkipPortableZip
)
$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
if (-not $PortableDir) { $PortableDir = Join-Path $repoRoot 'dist\CloudStream-Portable' }
if (-not $InstallerImage) { $InstallerImage = Join-Path $repoRoot 'app\build\installer\CloudStream' }
$releaseDir = Join-Path $repoRoot 'dist\release'
if (-not $Msi -and -not $SkipMsi) {
    $found = @(Get-ChildItem -LiteralPath $releaseDir -Filter 'e-cloudstream-*-windows-x64.msi' -File -ErrorAction SilentlyContinue)
    if ($found.Count -ne 1) { throw "Expected exactly one Windows MSI in dist\release, found $($found.Count). Pass -Msi <path> or -SkipMsi." }
    $Msi = $found[0].FullName
}
if (-not $SetupExe -and -not $SkipSetupExe) {
    $foundSetup = @(Get-ChildItem -LiteralPath $releaseDir -Filter 'e-cloudstream-*-windows-x64-setup.exe' -File -ErrorAction SilentlyContinue)
    if ($foundSetup.Count -ne 1) { throw "Expected exactly one Windows setup executable in dist\release, found $($foundSetup.Count). Pass -SetupExe <path> or -SkipSetupExe." }
    $SetupExe = $foundSetup[0].FullName
}
if (-not $PortableZip -and -not $SkipPortableZip) {
    $foundZip = @(Get-ChildItem -LiteralPath $releaseDir -Filter 'e-cloudstream-*-windows-x64-portable.zip' -File -ErrorAction SilentlyContinue)
    if ($foundZip.Count -ne 1) { throw "Expected exactly one portable ZIP in dist\release, found $($foundZip.Count). Pass -PortableZip <path> or -SkipPortableZip." }
    $PortableZip = $foundZip[0].FullName
}

$pin = Get-Content -LiteralPath (Join-Path $repoRoot 'tools\sync\node-runtime.json') -Raw | ConvertFrom-Json
$allow = Get-Content -LiteralPath (Join-Path $repoRoot 'tools\sync\allowlist.json') -Raw | ConvertFrom-Json
$forbiddenRuntimeModules = @('src/server.mjs', 'src/owner.mjs')
foreach ($forbidden in $forbiddenRuntimeModules) {
    if (@($allow.files) -contains $forbidden) { throw "tools/sync/allowlist.json must not include excluded server-only module $forbidden" }
}
$version = [string]$pin.version
$target = $pin.targets.'windows-x64'
if (-not $target) { throw 'node-runtime.json has no windows-x64 target' }

# Both outputs and the exit code of a started process within the limit, or $null (the process is then stopped).
# The outputs are read while waiting: ReadToEnd first would block for as long as the process runs.
function Wait-BoundedOutput([System.Diagnostics.Process]$Process, [int]$TimeoutMs) {
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    $outTask = $Process.StandardOutput.ReadToEndAsync()
    $errTask = $Process.StandardError.ReadToEndAsync()
    if (-not $Process.WaitForExit($TimeoutMs)) {
        try { $Process.Kill() } catch { }
        return $null
    }
    # something the process started can keep the pipes open after it ended
    $left = [int][Math]::Max(1000, $TimeoutMs - $watch.ElapsedMilliseconds)
    if (-not [System.Threading.Tasks.Task]::WaitAll([System.Threading.Tasks.Task[]]@($outTask, $errTask), $left)) { return $null }
    return [pscustomobject]@{ Out = $outTask.Result; Err = $errTask.Result; ExitCode = $Process.ExitCode }
}

function Assert-SyncBundle([string]$Root, [string]$Label) {
    if (-not (Test-Path -LiteralPath $Root -PathType Container)) { throw "$Label folder not found: $Root" }
    $Root = (Resolve-Path -LiteralPath $Root).Path
    $sync = Join-Path $Root 'eimon-sync'
    if (-not (Test-Path -LiteralPath $sync -PathType Container)) { throw "$Label is missing eimon-sync" }
    $expectedFiles = @('vendor-manifest.json', 'RUNTIME-NOTICE.txt', [string]$target.bundleBinary, [string]$target.bundleLicense) + @($allow.files)
    $actual = @(Get-ChildItem -LiteralPath $sync -Recurse -Force | Where-Object { -not $_.PSIsContainer } | ForEach-Object {
            $_.FullName.Substring($sync.Length + 1).Replace('\', '/')
        })
    $unexpected = @($actual | Where-Object { $_ -notin $expectedFiles })
    $missing = @($expectedFiles | Where-Object { $_ -notin $actual })
    if ($missing.Count -gt 0) { throw "$Label eimon-sync is missing: $($missing -join ', ')" }
    if ($unexpected.Count -gt 0) { throw "$Label eimon-sync has unexpected files: $($unexpected -join ', ')" }
    $forbiddenPresent = @($actual | Where-Object { $forbiddenRuntimeModules -contains $_ })
    if ($forbiddenPresent.Count -gt 0) { throw "$Label eimon-sync contains excluded server-only modules: $($forbiddenPresent -join ', ')" }
    $unexpectedDirs = @(Get-ChildItem -LiteralPath $sync -Recurse -Force -Directory | ForEach-Object {
            $_.FullName.Substring($sync.Length + 1).Replace('\', '/')
        } | Where-Object { $_ -ne 'src' })
    if ($unexpectedDirs.Count -gt 0) { throw "$Label eimon-sync has unexpected folders: $($unexpectedDirs -join ', ')" }
    if ((Get-ChildItem -LiteralPath (Join-Path $sync 'src') -Force -Directory).Count -ne 0) { throw "$Label eimon-sync/src has unexpected folders" }

    $manifest = Get-Content -LiteralPath (Join-Path $sync 'vendor-manifest.json') -Raw | ConvertFrom-Json
    $manifestFiles = @($manifest.files.PSObject.Properties.Name | Sort-Object)
    $allowedFiles = @($allow.files | Sort-Object)
    if (($manifestFiles -join "`n") -ne ($allowedFiles -join "`n")) {
        throw "$Label vendor-manifest.json does not match tools/sync/allowlist.json"
    }
    foreach ($rel in @($allow.files)) {
        $file = Join-Path $sync ($rel.Replace('/', '\'))
        $entry = $manifest.files.PSObject.Properties[$rel]
        if (-not $entry) { throw "$Label vendor-manifest.json lacks $rel" }
        $hash = (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($hash -ne $entry.Value.sha256 -or (Get-Item -LiteralPath $file).Length -ne [long]$entry.Value.size) {
            throw "$Label eimon-sync/$rel does not match vendor-manifest.json"
        }
    }
    $nodeExe = Join-Path $sync ([string]$target.bundleBinary)
    $nodeHash = (Get-FileHash -LiteralPath $nodeExe -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($nodeHash -ne $target.binarySha256) { throw "$Label node.exe SHA-256 mismatch" }
    $license = Join-Path $sync ([string]$target.bundleLicense)
    $licenseHash = (Get-FileHash -LiteralPath $license -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($licenseHash -ne $target.licenseSha256) { throw "$Label Node.js license SHA-256 mismatch" }
    $reported = (& $nodeExe --version | Out-String).Trim()
    if ($LASTEXITCODE -ne 0 -or $reported -ne "v$version") { throw "$Label node.exe reported '$reported' (expected v$version)" }

    $scratch = Join-Path ([System.IO.Path]::GetTempPath()) ('ecs-sync-verify-' + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Force (Join-Path $scratch 'Roaming'), (Join-Path $scratch 'Local'), (Join-Path $scratch 'home') | Out-Null
    try {
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = $nodeExe
        $psi.Arguments = '"' + (Join-Path $sync 'src\launcher.mjs') + '" profile list'
        $psi.WorkingDirectory = $scratch
        $psi.UseShellExecute = $false
        $psi.RedirectStandardOutput = $true
        $psi.RedirectStandardError = $true
        $psi.CreateNoWindow = $true
        $psi.EnvironmentVariables['E_CLOUDSTREAM_SYNC_HOME'] = Join-Path $scratch 'home'
        $psi.EnvironmentVariables['APPDATA'] = Join-Path $scratch 'Roaming'
        $psi.EnvironmentVariables['LOCALAPPDATA'] = Join-Path $scratch 'Local'
        $proc = [System.Diagnostics.Process]::Start($psi)
        $result = Wait-BoundedOutput $proc 30000
        if (-not $result) { throw "$Label launcher smoke test timed out" }
        $out = $result.Out
        $err = $result.Err
        if ($proc.ExitCode -ne 0 -or $out -notmatch 'No profiles yet\.' -or $err) {
            throw "$Label launcher smoke test failed (exit $($proc.ExitCode)): $out $err"
        }
    } finally {
        Remove-Item -LiteralPath $scratch -Recurse -Force -ErrorAction SilentlyContinue
    }
    Write-Host "$Label`: eimon-sync OK (Node v$version, $($expectedFiles.Count) files, launcher smoke test OK)"
}

function Invoke-MsiQuery($db, [string]$sql, [int]$columns) {
    function Call($obj, $name, $kind, [object[]]$arguments) { $obj.GetType().InvokeMember($name, $kind, $null, $obj, $arguments) }
    $view = Call $db 'OpenView' 'InvokeMethod' @($sql)
    Call $view 'Execute' 'InvokeMethod' $null | Out-Null
    while ($true) {
        $record = Call $view 'Fetch' 'InvokeMethod' $null
        if (-not $record) { break }
        (1..$columns | ForEach-Object { Call $record 'StringData' 'GetProperty' @([int]$_) }) -join ' | '
    }
    Call $view 'Close' 'InvokeMethod' $null | Out-Null
}

function Assert-MsiBundle([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { throw "MSI not found: $Path" }
    if ((Get-Item -LiteralPath $Path).Length -lt 1048576) { throw "MSI is unexpectedly small: $Path" }
    $installer = New-Object -ComObject WindowsInstaller.Installer
    function Call($obj, $name, $kind, [object[]]$arguments) { $obj.GetType().InvokeMember($name, $kind, $null, $obj, $arguments) }
    $db = Call $installer 'OpenDatabase' 'InvokeMethod' @($Path, 0)
    try {
        $fileNames = @(Invoke-MsiQuery $db 'SELECT `FileName` FROM `File`' 1 | ForEach-Object { ($_ -split '\|')[-1] })
        $runtimeModules = @($allow.files | Where-Object { $_ -like 'src/*.mjs' } | ForEach-Object { Split-Path $_ -Leaf })
        $requiredFiles = @('CloudStream.exe', [string]$target.bundleBinary) + $runtimeModules + @('vendor-manifest.json', [string]$target.bundleLicense, 'RUNTIME-NOTICE.txt')
        foreach ($requiredFile in $requiredFiles) {
            if ($fileNames -notcontains $requiredFile) { throw "MSI File table lacks $requiredFile" }
        }
        $forbiddenNames = @($forbiddenRuntimeModules | ForEach-Object { Split-Path $_ -Leaf })
        $forbiddenPresent = @($forbiddenNames | Where-Object { $fileNames -contains $_ })
        if ($forbiddenPresent.Count -gt 0) { throw "MSI contains excluded server-only sync modules: $($forbiddenPresent -join ', ')" }
        $wipes = @(Invoke-MsiQuery $db 'SELECT `Property` FROM `WixRemoveFolderEx`' 1)
        if ($wipes -notcontains 'CS_RM_ECS_SYNC') { throw 'MSI does not clean eimon-sync on removal/upgrade (patch-msi.ps1)' }
        $productName = @(Invoke-MsiQuery $db 'SELECT `Value` FROM `Property` WHERE `Property` = ''ProductName''' 1)
        if ($productName.Count -ne 1 -or $productName[0] -ne 'e-cloudstream') { throw "MSI ProductName is not e-cloudstream: $($productName -join ', ')" }
    } finally {
        [void][System.Runtime.InteropServices.Marshal]::ReleaseComObject($db)
    }
    Write-Host "MSI: eimon-sync files present, wipe row present, ProductName e-cloudstream ($Path)"
}

function Assert-PortableZip([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { throw "Portable ZIP not found: $Path" }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($Path)
    try {
        $entries = @($zip.Entries | Where-Object { -not $_.FullName.EndsWith('/') } | ForEach-Object { $_.FullName.Replace('\', '/') })
        $expected = @('eimon-sync/vendor-manifest.json', 'eimon-sync/RUNTIME-NOTICE.txt', "eimon-sync/$([string]$target.bundleBinary)", "eimon-sync/$([string]$target.bundleLicense)") +
            @($allow.files | ForEach-Object { "eimon-sync/$_" })
        $missing = @($expected | Where-Object { $_ -notin $entries })
        if ($missing.Count -gt 0) { throw "Portable ZIP is missing: $($missing -join ', ')" }
        $forbiddenEntries = @($forbiddenRuntimeModules | ForEach-Object { "eimon-sync/$_" } | Where-Object { $entries -contains $_ })
        if ($forbiddenEntries.Count -gt 0) { throw "Portable ZIP contains excluded server-only sync modules: $($forbiddenEntries -join ', ')" }
        $data = @($entries | Where-Object { $_ -match '(^|/)data/' })
        if ($data.Count -gt 0) { throw "Portable ZIP contains data entries: $($data -join ', ')" }
        $otherSync = @($entries | Where-Object { $_ -like 'eimon-sync/*' -and $_ -notin $expected })
        if ($otherSync.Count -gt 0) { throw "Portable ZIP has unexpected eimon-sync entries: $($otherSync -join ', ')" }
        $nodeEntry = $zip.GetEntry("eimon-sync/$([string]$target.bundleBinary)")
        if (-not $nodeEntry) { throw 'Portable ZIP lacks node.exe' }
        $stream = $nodeEntry.Open()
        $sha = [System.Security.Cryptography.SHA256]::Create()
        try {
            $hash = ($sha.ComputeHash($stream) | ForEach-Object { $_.ToString('x2') }) -join ''
        } finally {
            $sha.Dispose()
            $stream.Dispose()
        }
        if ($hash -ne $target.binarySha256) { throw 'Portable ZIP node.exe SHA-256 mismatch' }
    } finally {
        $zip.Dispose()
    }
    Write-Host "Portable ZIP: eimon-sync files present, node.exe hash matches, no data folder ($Path)"
}

Assert-SyncBundle $PortableDir 'Portable folder'
Assert-SyncBundle $InstallerImage 'Installer image'
if (-not $SkipPortableZip) { Assert-PortableZip $PortableZip } else { Write-Host 'Portable ZIP: skipped (-SkipPortableZip)' }
if (-not $SkipMsi) { Assert-MsiBundle $Msi } else { Write-Host 'MSI: skipped (-SkipMsi)' }
if (-not $SkipSetupExe) {
    if (-not (Test-Path -LiteralPath $SetupExe -PathType Leaf)) { throw "Setup executable not found: $SetupExe" }
    $setupItem = Get-Item -LiteralPath $SetupExe
    if ($setupItem.Length -lt 52428800) { throw "Setup executable is unexpectedly small: $SetupExe" }
    $stream = [System.IO.File]::OpenRead($SetupExe)
    try {
        $header = New-Object byte[] 2
        [void]$stream.Read($header, 0, 2)
    } finally {
        $stream.Dispose()
    }
    if ($header[0] -ne 0x4D -or $header[1] -ne 0x5A) { throw "Setup executable is not a PE file: $SetupExe" }
    Write-Host "Setup executable: present ($([math]::Round($setupItem.Length / 1MB)) MB; payload verified through the installer image)"
} else {
    Write-Host 'Setup executable: skipped (-SkipSetupExe)'
}
Write-Host 'Windows package verification passed.'
