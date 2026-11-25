[CmdletBinding()]
param(
    [Parameter(Mandatory=$true)][string]$ExpectedCommit,
    [Parameter(Mandatory=$true)][string]$ExpectedPolicySha256,
    [Parameter(Mandatory=$true)][string]$DependencyDirectory,
    [Parameter(Mandatory=$true)][string]$NativeFile,
    [Parameter(Mandatory=$true)][string]$OutputDirectory,
    [switch]$TestOnly,
    [string]$FixtureSourceDirectory
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version 2.0
$Git = (Get-Command git.exe -CommandType Application | Select-Object -First 1).Source
$Tar = (Get-Command tar.exe -CommandType Application | Select-Object -First 1).Source
$Subst = Join-Path ([Environment]::SystemDirectory) 'subst.exe'
$PowerShell = (Get-Process -Id $PID).Path
$Utf8 = [Text.UTF8Encoding]::new($false)
$Scope = 'tools/action-v2-candidate'
$PolicyFiles = @("$Scope/artifacts-policy.json", "$Scope/expected-classes.txt", "$Scope/expected-inputs.txt")
$NativeSha = '1119b2666681885caa03c22c8f16118a2a849aa14b3b7158d1962500e716306b'

function Invoke-Checked([string]$Program, [string[]]$CommandArgs, [string]$Log, [string[]]$InputLines) {
    if (!(Test-Path -LiteralPath $Program -PathType Leaf)) { throw "Tool is unavailable: $Program" }
    $ErrorActionPreference = 'Continue'
    $nativeLines = if ($null -eq $InputLines) { @(& $Program @CommandArgs 2>&1) }
        else { @($InputLines | & $Program @CommandArgs 2>&1) }
    $code = $LASTEXITCODE
    $output = @($nativeLines | ForEach-Object {
        if ($_ -is [Management.Automation.ErrorRecord] -and $_.FullyQualifiedErrorId -notlike 'NativeCommandError*') {
            throw $_
        }
        "$_"
    })
    if ($Log) { [IO.File]::WriteAllLines($Log, $output, $Utf8) }
    if ($code -ne 0) { throw "$(Split-Path -Leaf $Program) exit $code. $Log $($output -join ' ')" }
    $output
}

function Get-Sha([string]$Path) {
    (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Write-Lines([string]$Path, [string[]]$Lines) {
    [IO.File]::WriteAllText($Path, ($Lines -join [char]10) + [char]10, $Utf8)
}

function Get-LocalPath([string]$Path, [switch]$New) {
    if ($Path.Contains(';')) { throw 'Classpath delimiter is unsafe in candidate paths' }
    if ($Path -cnotmatch '^[A-Za-z]:[\\/][^:*?<>|"\\/]+([\\/][^:*?<>|"\\/]+)*$') {
        throw "Use an absolute local drive path: $Path"
    }
    $drive = $Path.Substring(0,2)
    if ($drive -in $SubstitutedDrives -or [IO.DriveInfo]::new($drive).DriveType -eq [IO.DriveType]::Network) {
        throw "Mapped or substituted drive: $drive"
    }
    $canonical = $Path.Replace('/', '\')
    foreach ($part in $canonical.Substring(3).Split('\')) {
        if ($part -cnotmatch '^[^\x00-\x1f]+$' -or $part.EndsWith(' ') -or $part.EndsWith('.') -or
            $part.Contains('~') -or $part -match '^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\.|$)') {
            throw "Unsafe or alias path component: $part"
        }
    }
    $parent = if ($New) { Split-Path -Parent $canonical } else { $canonical }
    $item = Get-Item -LiteralPath $parent -Force
    if ($New -and -not $item.PSIsContainer) { throw 'Output parent is not a directory' }
    $full = if ($New) { Join-Path $item.FullName (Split-Path -Leaf $canonical) } else { $item.FullName }
    do {
        if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw "Reparse path: $($item.FullName)" }
        $item = if ($item -is [IO.DirectoryInfo]) { $item.Parent } else { $item.Directory }
    } while ($null -ne $item)
    $full
}

function Assert-Output([string]$Path, [string[]]$Repositories) {
    if (Test-Path -LiteralPath $Path) { throw 'OutputDirectory already exists' }
    $parent = Get-Item -LiteralPath (Split-Path -Parent $Path) -Force
    for ($item = $parent; $null -ne $item; $item = $item.Parent) {
        if (Test-Path -LiteralPath (Join-Path $item.FullName '.git')) { throw 'OutputDirectory is inside a Git worktree' }
        if ((Test-Path -LiteralPath (Join-Path $item.FullName 'HEAD')) -and
            (Test-Path -LiteralPath (Join-Path $item.FullName 'objects')) -and
            (Test-Path -LiteralPath (Join-Path $item.FullName 'refs'))) { throw 'OutputDirectory is inside a Git directory' }
    }
    foreach ($repo in $Repositories) {
        foreach ($line in @(Invoke-Checked $Git @('-C',$repo,'-c','core.quotePath=false','worktree','list','--porcelain'))) {
            if (-not $line.StartsWith('worktree ')) { continue }
            $root = $line.Substring(9).Replace('/','\').TrimEnd('\')
            if ($Path.Equals($root,[StringComparison]::OrdinalIgnoreCase) -or
                $Path.StartsWith($root+'\',[StringComparison]::OrdinalIgnoreCase)) {
                throw 'OutputDirectory is inside a registered worktree'
            }
        }
    }
}

function Assert-Clean([string]$Repo) {
    $state = @(Invoke-Checked $Git @('--no-optional-locks','-C',$Repo,'-c','core.fsmonitor=false',
        'status','--porcelain=v1','--untracked-files=all','--ignored=matching','--ignore-submodules=none'))
    if ($state.Count) { throw "Dirty, untracked or ignored inputs: $($state -join '; ')" }
    $flags = @(Invoke-Checked $Git @('-C',$Repo,'ls-files','-v'))
    if (@($flags | Where-Object { -not $_.StartsWith('H ') }).Count) {
        throw 'Unsupported Git index flags'
    }
}

function Get-Tree([string]$Repo, [string]$Commit) {
    $tree = [Collections.Generic.Dictionary[string,string]]::new([StringComparer]::Ordinal)
    $aliases = [Collections.Generic.Dictionary[string,string]]::new([StringComparer]::OrdinalIgnoreCase)
    foreach ($line in @(Invoke-Checked $Git @('-C',$Repo,'-c','core.quotePath=false','ls-tree','-r','--full-tree',$Commit))) {
        if ($line -cnotmatch '^100(644|755) blob ([a-f0-9]{40})\t([A-Za-z0-9_.$/-]+)$') {
            throw "Unsupported Git entry: $line"
        }
        $name = $Matches[3]
        $blob = $Matches[2]
        $prefix = ''
        foreach ($part in $name.Split('/')) {
            if (!$part -or $part.EndsWith('.') -or $part -ieq '.git' -or
                $part -match '^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\.|$)') { throw "Unsafe Git path: $name" }
            $prefix += "/$part"
            if ($aliases.ContainsKey($prefix) -and $aliases[$prefix] -cne $prefix) {
                throw "Git path case collision: $name"
            }
            $aliases[$prefix] = $prefix
        }
        $tree.Add($name, $blob)
    }
    if (!$tree.Count) { throw 'No approved tracked files' }
    return ,$tree
}

function Get-Inventory([string]$Checkout, $Tree) {
    $head = Invoke-Checked $Git @('-C',$Checkout,'rev-parse','HEAD')
    if ($head -cne $ExpectedCommit -or (Get-Content -Raw -LiteralPath "$Checkout\.git\HEAD").Trim() -cne $ExpectedCommit) {
        throw 'Checkout is not the approved detached commit'
    }
    Assert-Clean $Checkout
    $observed = @()
    foreach ($item in Get-ChildItem -LiteralPath $Checkout -Force) {
        if ($item.Name -ceq '.git') { continue }
        if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw "Reparse point: $($item.FullName)" }
        $observed += $item
        if ($item.PSIsContainer) { $observed += @(Get-PlainEntries $item.FullName) }
    }
    $names = @($observed | Where-Object { -not $_.PSIsContainer } | ForEach-Object {
        $_.FullName.Substring($Checkout.Length+1).Replace('\','/')
    })
    Assert-Exact $names $Tree.Keys 'Working file inventory'
    $names = [string[]]$names
    $expectedDirs = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($name in $names) {
        for ($cut=$name.LastIndexOf('/'); $cut -gt 0; $cut=$name.LastIndexOf('/', $cut-1)) {
            [void]$expectedDirs.Add($name.Substring(0,$cut))
        }
    }
    $actualDirs = @($observed | Where-Object PSIsContainer | ForEach-Object {
        $_.FullName.Substring($Checkout.Length+1).Replace([char]92,[char]47)
    })
    Assert-Exact $actualDirs $expectedDirs 'Working directory inventory'
    [Array]::Sort($names,[StringComparer]::Ordinal)
    $digests = @(Invoke-Checked $Git @('-C',$Checkout,'hash-object','--no-filters','--stdin-paths') $null $names)
    if ($digests.Count -ne $names.Count) { throw 'Git blob digest count differs from the input inventory' }
    for ($i=0; $i -lt $names.Count; $i++) {
        $name = $names[$i]
        if ($digests[$i] -cne $Tree[$name]) { throw "Working bytes differ from approved blob: $name" }
        "$(Get-Sha (Join-Path $Checkout $name))  $name"
    }
}

function Assert-SourcePathsPlain([string]$Repo, $Tree) {
    foreach ($name in $Tree.Keys) { $null = Get-LocalPath (Join-Path $Repo $name) }
}

if ($ExpectedCommit -cnotmatch '^[0-9a-f]{40}$' -or $ExpectedPolicySha256 -cnotmatch '^[0-9a-f]{64}$') {
    throw 'ExpectedCommit and ExpectedPolicySha256 must be complete lowercase hex digests'
}
if ($TestOnly.IsPresent -ne [bool]$FixtureSourceDirectory) { throw 'FixtureSourceDirectory is required with -TestOnly only' }
foreach ($var in Get-ChildItem Env:) {
    if ($var.Name -match '^(GIT_|JAVA_TOOL_OPTIONS$|_JAVA_OPTIONS$|JDK_JAVA_OPTIONS$|JDK_JAVAC_OPTIONS$|TAR_OPTIONS$)') {
        throw "Unset inherited tool override: $($var.Name)"
    }
}
$SubstitutedDrives = @(foreach ($entry in Invoke-Checked $Subst @()) {
    if ($entry -notmatch '^([A-Z]:)\\: => ') { throw "Unrecognized substituted drive listing: $entry" }
    $Matches[1]
})
$TrustedRoot = Get-LocalPath (Split-Path -Parent $PSScriptRoot)
$Source = if ($TestOnly) { Get-LocalPath $FixtureSourceDirectory } else { $TrustedRoot }
$Output = Get-LocalPath $OutputDirectory -New
Assert-Output $Output @($Source,$TrustedRoot)
New-Item -ItemType Directory -Path $Output | Out-Null
$Incomplete = Join-Path $Output 'INCOMPLETE'
Write-Lines $Incomplete @('INCOMPLETE', "commit=$ExpectedCommit", "policy_sha256=$ExpectedPolicySha256")
$FailureLog = Join-Path $Output 'failure.log'
$Status = if ($TestOnly) { 'TEST_ONLY' } else { 'OFFLINE_VERIFIED_CANDIDATE' }
try {
    if ((Invoke-Checked $Git @('-C',$Source,'rev-parse','HEAD')) -cne $ExpectedCommit) { throw 'Source HEAD is not approved' }
    Assert-Clean $Source
    $subject = Invoke-Checked $Git @('-C',$Source,'show','-s','--format=%s',$ExpectedCommit)
    if ($TestOnly) {
        if ($subject -cnotmatch '^\[TEST_ONLY\] ' -or @(Invoke-Checked $Git @('-C',$Source,'remote')).Count) {
            throw 'Fixture requires a [TEST_ONLY] commit and no remote'
        }
    } elseif ($subject -match 'TEST_ONLY') { throw 'A TEST_ONLY commit cannot produce a candidate' }

    $Tree = Get-Tree $Source $ExpectedCommit
    Assert-SourcePathsPlain $Source $Tree
    $scriptName = 'tools/build_action_v2_candidate.ps1'
    if (!$Tree.ContainsKey($scriptName) -or
        (Invoke-Checked $Git @('-C',$Source,'hash-object','--no-filters','--',$PSCommandPath)) -cne $Tree[$scriptName]) {
        throw 'Executing tool differs from the approved source blob'
    }

    $Scratch = Join-Path $Output 'staging'
    $Logs = Join-Path $Output 'logs'
    $Checkout = Join-Path $Scratch 'checkout'
    foreach ($path in $Scratch,$Logs) { New-Item -ItemType Directory -Path $path | Out-Null }
    $emptyGit = Join-Path $Scratch 'git-empty.conf'
    $noHooks = Join-Path $Scratch 'no-hooks'
    New-Item -ItemType File -Path $emptyGit | Out-Null
    New-Item -ItemType Directory -Path $noHooks | Out-Null
    $env:GIT_CONFIG_NOSYSTEM = '1'
    $env:GIT_CONFIG_GLOBAL = $emptyGit
    try {
        Invoke-Checked $Git @('-c',"core.hooksPath=$noHooks",'-c','protocol.file.allow=always',
            'clone','--local','--no-hardlinks','--no-checkout','--',$Source,$Checkout) "$Logs\clone.log" | Out-Null
        foreach ($setting in @{ 'core.autocrlf'='false'; 'core.eol'='lf'; 'core.safecrlf'='true';
                'core.fsmonitor'='false'; 'core.hooksPath'=$noHooks }.GetEnumerator()) {
            Invoke-Checked $Git @('-C',$Checkout,'config','--local',$setting.Key,$setting.Value) | Out-Null
        }
        Invoke-Checked $Git @('-C',$Checkout,'checkout','--detach',$ExpectedCommit) "$Logs\checkout.log" | Out-Null
        foreach ($name in $PolicyFiles + @("$Scope/Validation.ps1","$Scope/Suites.ps1")) {
            if (!$Tree.ContainsKey($name)) { throw "Missing approved policy or helper: $name" }
            $path = Get-LocalPath (Join-Path $Checkout $name)
            if ((Invoke-Checked $Git @('-C',$Checkout,'hash-object','--no-filters','--',$path)) -cne $Tree[$name]) {
                throw "Unverified helper or policy bytes: $name"
            }
        }
        $policyLines = @($PolicyFiles | ForEach-Object { "$(Get-Sha (Join-Path $Checkout $_))  $_" })
        $policyRecord = Join-Path $Logs 'policy.sha256'
        Write-Lines $policyRecord $policyLines
        if ((Get-Sha $policyRecord) -cne $ExpectedPolicySha256) { throw 'Whole policy SHA-256 is not approved' }
        . (Join-Path $Checkout "$Scope/Validation.ps1")
        . (Join-Path $Checkout "$Scope/Suites.ps1")
        $inputs = @(Get-Content -LiteralPath (Join-Path $Checkout "$Scope/expected-inputs.txt"))
        $classes = @(Get-Content -LiteralPath (Join-Path $Checkout "$Scope/expected-classes.txt"))
        foreach ($name in $inputs + $classes) { Assert-RelativeName $name }
        Assert-Exact $Tree.Keys $inputs 'Approved input paths'
        $before = @(Get-Inventory $Checkout $Tree)
        Write-Lines "$Logs\input-sha256.txt" $before
        $policy = Get-Content -Raw -LiteralPath (Join-Path $Checkout "$Scope/artifacts-policy.json") | ConvertFrom-Json
        if ($policy.version -cne 'action-v2-candidate-1') { throw 'Unrecognized policy version' }
        foreach ($entry in @{
            'native/Makefile'='9ff9544f6f4431c49d2beee4f698a9b07bf48487'
            'native/robotcontroller_alsa_jni.c'='204a242b7d4c988ba0f48804e882816b3119b10d'
            'src/utils/AlsaPcm.java'='5b278da2d6fcd35214e51c100a794f2b89873658'
            'src/utils/SpeechPlayer.java'='6d7b6c8ccee7e573871b049f91656453ca5847c0'
            'src/utils/StreamingAudioPlayer.java'='6e35bf2688bc3ab010ab18efed075fa978b1ba9c'
        }.GetEnumerator()) {
            if (!$Tree.ContainsKey($entry.Key) -or $Tree[$entry.Key] -cne $entry.Value) {
                throw "Protected source differs: $($entry.Key)"
            }
        }
        $depRoot = Get-LocalPath $DependencyDirectory
        $names = @($policy.dependencies.PSObject.Properties.Name)
        $sourceDeps = @{}
        $depLines = @()
        foreach ($name in $names) {
            Assert-RelativeName $name
            $path = Get-LocalPath (Join-Path $depRoot $name)
            $expected = $policy.dependencies.$name
            if ($expected -cnotmatch '^[a-f0-9]{64}$' -or (Get-Sha $path) -cne $expected) { throw "Dependency hash mismatch: $name" }
            $sourceDeps[$path] = $expected
            $depLines += "$expected  lib/$name"
        }
        $native = Get-LocalPath $NativeFile
        if ((Get-Sha $native) -cne $NativeSha) { throw 'Native SHA-256 mismatch' }
        Write-Lines "$Logs\native-static.log" (@("SHA-256 $NativeSha") + @(Assert-NativeProfile $native $policy.native))

        $jdk = @{}
        $jdkReport = @()
        foreach ($name in 'java','javac','jar') {
            $command = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\$name.exe" } else { "$name.exe" }
            $jdk[$name] = (Get-Command $command -CommandType Application | Select-Object -First 1).Source
            $versionArg = if ($name -eq 'jar') { '-J-version' } else { '-version' }
            $version = (Invoke-Checked $jdk[$name] @($versionArg)) -join ' '
            $pattern = if ($name -eq 'javac') { '^javac 1\.8\.' } else { 'version "1\.8\.' }
            if ($version -notmatch $pattern) { throw "Java 8 tool required: $name" }
            $jdkReport += "$name $($jdk[$name]) $version"
        }
        Write-Lines "$Logs\environment.txt" ($jdkReport + @(
            "$Git $(Invoke-Checked $Git @('--version'))", "$Tar $(Invoke-Checked $Tar @('--version'))",
            "$PowerShell $($PSVersionTable.PSVersion)", "Windows $([Environment]::OSVersion)",
            "CPU $env:PROCESSOR_ARCHITECTURE", "locale $([Globalization.CultureInfo]::CurrentCulture.Name)",
            'git core.autocrlf=false core.eol=lf detached=true no checkout filters',
            "commit=$ExpectedCommit", "policy_sha256=$ExpectedPolicySha256", "suite_mode=$Status"))
        $build = Join-Path $Scratch 'development'
        Invoke-Checked $PowerShell @('-NoProfile','-File',(Join-Path $Checkout 'tools/build_java_dev.ps1'),
            '-DependencyDirectory',$depRoot,'-OutputDirectory',$build) "$Logs\dev-build.log" | Out-Null
        $buildReport = @(Get-Content -LiteralPath "$build\java-dev-build-report.txt")
        if ($buildReport -notcontains "Compiler warnings: $($policy.warnings) (see javac.log)" -or
            $buildReport -notcontains 'Compiler errors: 0') { throw 'Compiler diagnostics differ from policy' }
        Write-Lines "$Logs\java-dev-build-report.txt" $buildReport
        Copy-Item -LiteralPath "$build\javac.log" -Destination "$Logs\javac.log"
        $jar = "$build\RobotController\RobotController.jar"
        Assert-Clean $Checkout
        Assert-CandidateJar $jar "$build\classes" $classes $names
        Invoke-CandidateSuites $Checkout $build $Scratch $Logs $depRoot $jdk $policy

        $package = Join-Path $Scratch 'package'
        $root = Join-Path $package 'RobotController'
        foreach ($dir in $package,$root,"$root\lib","$root\native","$root\docs") {
            New-Item -ItemType Directory -Path $dir | Out-Null
        }
        $files = [ordered]@{
            'RobotController.jar'=$jar
            'native/librobotcontroller_alsa.so'=$native
            'System.properties.example'=(Join-Path $Checkout 'config/System.properties.example')
            'LICENSE'=(Join-Path $Checkout 'LICENSE')
            'README.md'=(Join-Path $Checkout 'README.md')
            'verify_action_v2_candidate.sh'=(Join-Path $Checkout 'tools/verify_action_v2_candidate.sh')
        }
        foreach ($doc in 'protocol','build','operations','p7-acceptance') {
            $name = "docs/action-v2-$doc.md"
            $files[$name] = Join-Path $Checkout $name
        }
        $hashes = @{}
        foreach ($name in $files.Keys) {
            Copy-Item -LiteralPath $files[$name] -Destination (Join-Path $root $name)
            $hashes["RobotController/$name"] = Get-Sha (Join-Path $root $name)
            if ($hashes["RobotController/$name"] -cne (Get-Sha $files[$name])) { throw "Copy differs: $name" }
        }
        if ($hashes['RobotController/native/librobotcontroller_alsa.so'] -cne $NativeSha) { throw 'Packaged native hash mismatch' }
        Write-Lines "$root\dependencies.sha256" $depLines
        $hashes['RobotController/dependencies.sha256'] = Get-Sha "$root\dependencies.sha256"
        $payloadNames = [string[]]@($hashes.Keys)
        [Array]::Sort($payloadNames,[StringComparer]::Ordinal)
        $payloadLines = @($payloadNames | ForEach-Object { "$($hashes[$_])  $($_.Substring(16))" })
        Write-Lines "$root\payload.sha256" $payloadLines
        $manifestHash = Get-Sha "$root\payload.sha256"
        $hashes['RobotController/payload.sha256'] = $manifestHash
        $members = @($hashes.Keys) + @('RobotController/','RobotController/docs/','RobotController/lib/','RobotController/native/')
        $archive = Join-Path $Output 'RobotController-action-v2-candidate.tar.gz'
        Invoke-Checked $Tar @('--format','ustar','-czf',$archive,'-C',$package,'RobotController') "$Logs\tar.log" | Out-Null
        $archiveHash = Get-Sha $archive
        Assert-CandidateTar $archive $members $hashes (Join-Path $Scratch 'archive-check')
        if ((Get-Sha $archive) -cne $archiveHash) { throw 'Archive changed during verification' }
        $standalone = Join-Path $Output 'RobotController.jar'
        Copy-Item -LiteralPath $jar -Destination $standalone
        if ((Get-Sha $standalone) -cne $hashes['RobotController/RobotController.jar']) { throw 'Standalone JAR differs from archive' }

        $after = @(Get-Inventory $Checkout $Tree)
        Assert-Exact $after $before 'Working bytes before/after build'
        foreach ($path in $sourceDeps.Keys) {
            if ((Get-Sha $path) -cne $sourceDeps[$path]) { throw "Dependency changed during build: $path" }
        }
        if ((Get-Sha $native) -cne $NativeSha) { throw 'Native changed during build' }
        Write-Lines "$Logs\after-input-sha256.txt" $after
        $pending = Join-Path $Output 'record.pending'
        Write-Lines $pending (@("status=$Status","commit=$ExpectedCommit","policy_sha256=$ExpectedPolicySha256",
            "archive_sha256=$archiveHash","manifest_sha256=$manifestHash",
            "jar_sha256=$($hashes['RobotController/RobotController.jar'])",'p7=NOT_RUN') + $payloadLines)
        Remove-Item -LiteralPath $Incomplete
        [IO.File]::Move($pending, (Join-Path $Output 'CANDIDATE_RECORD.txt'))
    } finally {
        Remove-Item Env:\GIT_CONFIG_GLOBAL,Env:\GIT_CONFIG_NOSYSTEM -ErrorAction SilentlyContinue
    }
    "PASS $Status P7=NOT_RUN"
} catch {
    if (-not (Test-Path -LiteralPath $Incomplete)) {
        Write-Lines $Incomplete @('INCOMPLETE',"commit=$ExpectedCommit","policy_sha256=$ExpectedPolicySha256")
    }
    Write-Lines $FailureLog @($_.ToString())
    throw
}
