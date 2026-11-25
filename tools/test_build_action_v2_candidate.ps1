[CmdletBinding()]
param(
    [Parameter(Mandatory=$true)][string]$DependencyDirectory,
    [Parameter(Mandatory=$true)][string]$NativeFile,
    [Parameter(Mandatory=$true)][string]$TestDirectory,
    [Parameter(Mandatory=$true)][string]$PosixShell
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version 2.0
$utf8 = [Text.UTF8Encoding]::new($false)
$repo = Split-Path -Parent $PSScriptRoot
$git = (Get-Command git.exe -CommandType Application | Select-Object -First 1).Source
$tar = (Get-Command tar.exe -CommandType Application | Select-Object -First 1).Source
$builder = Join-Path $PSScriptRoot 'build_action_v2_candidate.ps1'
$base = 'b48d953c13c6179e294b46b6427142183544d9b9'
$policyPath = 'tools/action-v2-candidate'
$fixture = Join-Path $TestDirectory 'TEST_ONLY fixture source'
$valid = Join-Path $TestDirectory 'TEST_ONLY valid build'
$logDir = Join-Path $TestDirectory 'checks'
$script:checks = 0

function Run([string]$Program, [string[]]$Argument) {
    if (!(Test-Path -LiteralPath $Program -PathType Leaf)) { throw "Tool is unavailable: $Program" }
    $ErrorActionPreference = 'Continue'
    $lines = @(& $Program @Argument 2>&1 | ForEach-Object {
        if ($_ -is [Management.Automation.ErrorRecord] -and $_.FullyQualifiedErrorId -notlike 'NativeCommandError*') {
            throw $_
        }
        "$_"
    })
    if ($LASTEXITCODE) { throw "$Program exit $LASTEXITCODE $($lines -join ' ')" }
    return $lines
}

function Get-Sha([string]$Path) { (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant() }

function Say-Pass([string]$Name, [string]$Details) {
    $script:checks++
    "$Name PASS $Details"
    [IO.File]::WriteAllText((Join-Path $logDir "$Name.log"), "$Name PASS $Details" + [char]10, $utf8)
}

function Get-Policy([string]$Directory) {
    $lines = @(foreach ($name in 'artifacts-policy.json','expected-classes.txt','expected-inputs.txt') {
        $path = "$policyPath/$name"
        "$(Get-Sha (Join-Path $Directory $path))  $path"
    })
    $path = Join-Path $TestDirectory 'fixture-policy.sha256'
    [IO.File]::WriteAllText($path, ($lines -join [char]10) + [char]10, $utf8)
    Get-Sha $path
}

function Commit-Fixture([string]$Message) {
    Run $git @('-C',$fixture,'add','--all') | Out-Null
    Run $git @('-C',$fixture,'-c','user.name=P6b Fixture','-c','user.email=fixture@invalid.example',
        'commit','--no-gpg-sign','-m',"[TEST_ONLY] $Message") | Out-Null
    Run $git @('-C',$fixture,'rev-parse','HEAD')
}

function Reject([string]$Name, [scriptblock]$Operation, [string]$Pattern, [string]$Output) {
    $caught = $null
    try { & $Operation | Out-Null } catch { $caught = $_ }
    if ($null -eq $caught -or "$caught" -notmatch $Pattern) {
        throw "$Name did not fail as expected ($Pattern). Observed: $caught"
    }
    if ($Output -and $Name -ne 'existing-output' -and (Test-Path -LiteralPath (Join-Path $Output 'CANDIDATE_RECORD.txt'))) {
        throw "$Name unexpectedly published a success marker"
    }
    Say-Pass $Name "$caught"
}

function Reject-Build([string]$Name, [string]$Pattern, [hashtable]$Overrides = @{}) {
    $arguments = $script:argsForBuild.Clone()
    $arguments.OutputDirectory = Join-Path $TestDirectory $Name
    foreach ($key in $Overrides.Keys) { $arguments[$key] = $Overrides[$key] }
    Reject $Name { & $builder @arguments } $Pattern $arguments.OutputDirectory
}

if ($TestDirectory -notmatch '^[A-Za-z]:[\\/]' -or (Test-Path -LiteralPath $TestDirectory) -or
    !(Test-Path -LiteralPath (Split-Path -Parent $TestDirectory) -PathType Container)) {
    throw 'TestDirectory must be an absolute new directory with an existing parent'
}
$testParent = Get-Item -LiteralPath (Split-Path -Parent $TestDirectory)
for ($item=$testParent; $null -ne $item; $item=$item.Parent) {
    if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
        (Test-Path -LiteralPath (Join-Path $item.FullName '.git'))) { throw 'TestDirectory must be outside Git and reparse paths' }
}
foreach ($path in $TestDirectory,$fixture,$logDir) { New-Item -ItemType Directory -Path $path | Out-Null }
$baseTar = Join-Path $TestDirectory 'source-base.tar'
Run $git @('-C',$repo,'-c','core.autocrlf=false','-c','core.eol=lf','archive','-o',$baseTar,$base) | Out-Null
Run $tar @('-xf',$baseTar,'-C',$fixture) | Out-Null
$baseNames = @(Run $git @('-C',$repo,'ls-tree','-r','--name-only',$base))
$targets = @(Get-Content -LiteralPath (Join-Path $repo "$policyPath/expected-inputs.txt"))
$changes = @(Run $git @('-C',$repo,'diff','--name-only',$base,'--'))
foreach ($name in $targets) {
    if ($name -cnotmatch '^[A-Za-z0-9_.$-]+(/[A-Za-z0-9_.$-]+)*$' -or
        $name.Split('/') -contains '..' -or $name.Split('/') -contains '.git') { throw "Invalid fixture input: $name" }
    if ($name -cin $baseNames -and $name -cnotin $changes) { continue }
    $source = Join-Path $repo $name
    $destination = Join-Path $fixture $name
    New-Item -ItemType Directory -Force -Path (Split-Path $destination) | Out-Null
    # Proposed P6b overlays are text. The untouched base comes from Git object bytes.
    $content = [IO.File]::ReadAllText($source).Replace(([string][char]13 + [char]10),[string][char]10)
    [IO.File]::WriteAllText($destination,$content,$utf8)
}
Run $git @('-C',$fixture,'init','-q','--template=') | Out-Null
Run $git @('-C',$fixture,'config','core.autocrlf','false') | Out-Null
$commit = Commit-Fixture 'P6b offline candidate test'
$policy = Get-Policy $fixture
"TEST_ONLY fixture commit=$commit policy_sha256=$policy"
$script:argsForBuild = @{
    ExpectedCommit=$commit; ExpectedPolicySha256=$policy; DependencyDirectory=$DependencyDirectory;
    NativeFile=$NativeFile; OutputDirectory=$valid; TestOnly=$true; FixtureSourceDirectory=$fixture
}
& $builder @argsForBuild
$record = Join-Path $valid 'CANDIDATE_RECORD.txt'
$archive = Join-Path $valid 'RobotController-action-v2-candidate.tar.gz'
if (!(Test-Path -LiteralPath $record) -or (Test-Path -LiteralPath "$valid\INCOMPLETE")) {
    throw 'Successful fixture output is missing its completion record'
}
Say-Pass 'test-only-valid' "commit=$commit; policy=$policy"
Reject-Build 'short-sha' 'complete lowercase' @{ExpectedCommit=$commit.Substring(0,12)}
Reject-Build 'unapproved-sha' 'Source HEAD' @{ExpectedCommit=('0' * 40)}
Reject-Build 'unapproved-policy' 'policy SHA-256 is not approved' @{ExpectedPolicySha256=('0' * 64)}
$existingHash = Get-Sha $record
Reject-Build 'existing-output' 'already exists' @{OutputDirectory=$valid}
if ((Get-Sha $record) -cne $existingHash) { throw 'Existing output sentinel was modified' }
Reject-Build 'output-inside-repo' 'inside a Git worktree' @{OutputDirectory=(Join-Path $fixture 'forbidden')}
Reject-Build 'output-parent-missing' 'Cannot find path|does not exist' @{
    OutputDirectory=(Join-Path $TestDirectory 'never-created\output')
}
Reject-Build 'output-traversal' 'Unsafe' @{OutputDirectory="$TestDirectory\..\outside"}
Reject-Build 'output-classpath-delimiter' 'Classpath delimiter is unsafe' @{
    OutputDirectory=(Join-Path $TestDirectory 'unsafe;output')
}
Reject-Build 'output-short-alias' 'Unsafe' @{OutputDirectory="$TestDirectory\TEST~1\output"}
Reject-Build 'output-unc' 'absolute local drive' @{OutputDirectory='\\localhost\share\output'}
$alias = Join-Path $TestDirectory 'alias-junction'
New-Item -ItemType Junction -Path $alias -Target $fixture | Out-Null
Reject-Build 'output-reparse' 'Reparse path' @{OutputDirectory=(Join-Path $alias 'output')}
$subst = Join-Path ([Environment]::SystemDirectory) 'subst.exe'
$used = @([IO.DriveInfo]::GetDrives() | ForEach-Object { $_.Name.Substring(0,2) })
$driveAlias = @('Z:','Y:','X:','W:' | Where-Object { $_ -notin $used })[0]
Run $subst @($driveAlias,$fixture) | Out-Null
try {
    Reject-Build 'output-substituted-drive' 'Mapped or substituted drive' @{OutputDirectory=($driveAlias + '\alias-test')}
} finally {
    Run $subst @($driveAlias,'/D') | Out-Null
}

$fixtureReadme = Join-Path $fixture 'README.md'
$original = [IO.File]::ReadAllBytes($fixtureReadme)
[IO.File]::AppendAllText($fixtureReadme,'temporary dirty input')
Reject-Build 'dirty' 'Dirty, untracked or ignored'
Run $git @('-C',$fixture,'add','--','README.md') | Out-Null
Reject-Build 'staged' 'Dirty, untracked or ignored'
[IO.File]::WriteAllBytes($fixtureReadme,$original)
Run $git @('-C',$fixture,'add','--','README.md') | Out-Null
foreach ($item in @(@('untracked','extra-input.txt'),@('ignored','fixture.zip'))) {
    $path = Join-Path $fixture $item[1]
    [IO.File]::WriteAllText($path,'temporary fixture input',$utf8)
    Reject-Build $item[0] 'Dirty, untracked or ignored'
    Remove-Item -LiteralPath $path
}
Run $git @('-C',$fixture,'update-index','--skip-worktree','README.md') | Out-Null
try { Reject-Build 'skip-worktree' 'Unsupported Git index flags' }
finally { Run $git @('-C',$fixture,'update-index','--no-skip-worktree','README.md') | Out-Null }
$depCopy = Join-Path $TestDirectory 'dependencies'
New-Item -ItemType Directory -Path $depCopy | Out-Null
Reject-Build 'missing-dependency' 'Cannot find path|does not exist' @{DependencyDirectory=$depCopy}
[IO.File]::WriteAllText((Join-Path $depCopy 'core-2.2.jar'),'wrong bytes',$utf8)
Reject-Build 'bad-dependency' 'Dependency hash mismatch' @{DependencyDirectory=$depCopy}
$badNative = Join-Path $TestDirectory 'synthetic-invalid-native'
[IO.File]::WriteAllText($badNative,'not native',$utf8)
Reject-Build 'bad-native-hash' 'Native SHA-256 mismatch' @{NativeFile=$badNative}
$javaHome = $env:JAVA_HOME
try {
    $env:JAVA_HOME = Join-Path $TestDirectory 'missing-jdk'
    Reject-Build 'bad-jdk' 'java.exe|not recognized'
} finally { $env:JAVA_HOME = $javaHome }
$realJava = (Get-Command java.exe -CommandType Application | Select-Object -First 1).Source
$realBin = Split-Path -Parent $realJava
$realJdk = Split-Path -Parent $realBin
$badJdk = Join-Path $TestDirectory 'wrong compiler jdk'
$badBin = Join-Path $badJdk 'bin'
New-Item -ItemType Directory -Path $badBin | Out-Null
Copy-Item -LiteralPath $realJava -Destination "$badBin\java.exe"
Copy-Item -LiteralPath $realJava -Destination "$badBin\javac.exe"
Get-ChildItem -LiteralPath $realBin -Filter '*.dll' -File | Copy-Item -Destination $badBin
New-Item -ItemType Junction -Path "$badJdk\jre" -Target "$realJdk\jre" | Out-Null
try {
    $env:JAVA_HOME = $badJdk
    Reject-Build 'wrong-javac-version' 'Java 8 tool required: javac'
} finally { $env:JAVA_HOME = $javaHome }

$inputList = Join-Path $fixture "$policyPath/expected-inputs.txt"
$originalInputs = [IO.File]::ReadAllBytes($inputList)
foreach ($change in 'missing','extra') {
    $list = @(Get-Content -LiteralPath $inputList)
    $list = if ($change -eq 'missing') { $list | Where-Object { $_ -cne 'README.md' } } else { $list + 'unapproved-source.java' }
    [IO.File]::WriteAllText($inputList, ($list -join [char]10) + [char]10,$utf8)
    $negative = Commit-Fixture "input inventory $change"
    Reject-Build "input-$change" 'Approved input paths' @{ExpectedCommit=$negative;ExpectedPolicySha256=(Get-Policy $fixture)}
    [IO.File]::WriteAllBytes($inputList,$originalInputs)
}
$extra = Join-Path $fixture 'unapproved-source.java'
[IO.File]::WriteAllText($extra,'tracked fixture only',$utf8)
$negative = Commit-Fixture 'unapproved tracked input'
Reject-Build 'tracked-extra' 'Approved input paths' @{ExpectedCommit=$negative;ExpectedPolicySha256=(Get-Policy $fixture)}
Remove-Item -LiteralPath $extra
$devScript = Join-Path $fixture 'tools/build_java_dev.ps1'
$devBytes = [IO.File]::ReadAllBytes($devScript)
[IO.File]::WriteAllText($devScript,"throw 'injected verified dev tool failure'" + [char]10,$utf8)
$negative = Commit-Fixture 'fault injection: dev tool failure'
Reject-Build 'tool-failure' 'injected verified dev tool failure' @{ExpectedCommit=$negative;ExpectedPolicySha256=(Get-Policy $fixture)}
[IO.File]::WriteAllBytes($devScript,$devBytes)
[IO.File]::AppendAllText($devScript, ([char]10 + "Add-Content -LiteralPath (Join-Path (Split-Path -Parent " +
    '$PSScriptRoot' + ") 'README.md') -Value 'injected checkout mutation'" + [char]10),$utf8)
$negative = Commit-Fixture 'fault injection: mid-build checkout mutation'
Reject-Build 'input-mutated-during-build' 'Dirty, untracked or ignored' @{
    ExpectedCommit=$negative;ExpectedPolicySha256=(Get-Policy $fixture)
}
[IO.File]::WriteAllBytes($devScript,$devBytes)

. (Join-Path $PSScriptRoot 'action-v2-candidate/Validation.ps1')
$classes = Join-Path $valid 'staging/development/classes'
$expected = @(Get-Content -LiteralPath (Join-Path $repo "$policyPath/expected-classes.txt"))
$depNames = @((Get-Content -Raw -LiteralPath (Join-Path $repo "$policyPath/artifacts-policy.json") |
    ConvertFrom-Json).dependencies.PSObject.Properties.Name)
$jar = Join-Path $valid 'RobotController.jar'
Reject 'class-inventory-missing' { Assert-CandidateJar $jar $classes $expected[1..($expected.Count-1)] $depNames } 'class inventory'
Reject 'class-inventory-extra' { Assert-CandidateJar $jar $classes ($expected + 'main/Unexpected.class') $depNames } 'class inventory'
$sample = [IO.File]::ReadAllBytes((Join-Path $classes 'main/App.class'))
foreach ($mode in 'magic','major','truncated') {
    [byte[]]$malformed = $sample.Clone()
    switch ($mode) {
        'magic' { $malformed[0] = 0 }
        'major' { $malformed[7] = 53 }
        'truncated' { $malformed = $malformed[0..($malformed.Length-2)] }
    }
    Reject "class-$mode" { Assert-Class $malformed 'test.class' } 'class'
}
foreach ($mode in 'duplicate','bytes','manifest') {
    $editedJar = Join-Path $TestDirectory "$mode.jar"
    $sourceJar = [IO.Compression.ZipFile]::OpenRead($jar)
    $zip = [IO.Compression.ZipFile]::Open($editedJar,[IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($originalEntry in $sourceJar.Entries) {
            $name = $originalEntry.FullName
            $targetEntry = $zip.CreateEntry($name)
            if ($name.EndsWith('/')) { continue }
            $stream = $targetEntry.Open()
            try {
                if ($mode -eq 'bytes' -and $name -ceq 'main/App.class') {
                    [byte[]]$edited = $sample.Clone()
                    $edited[$edited.Length-1] = $edited[$edited.Length-1] -bxor 1
                    $stream.Write($edited,0,$edited.Length)
                } elseif ($mode -eq 'manifest' -and $name -ceq 'META-INF/MANIFEST.MF') {
                    $bytes = [Text.Encoding]::ASCII.GetBytes("Manifest-Version: 1.0" + [char]10 + "Main-Class: wrong" + [char]10)
                    $stream.Write($bytes,0,$bytes.Length)
                } else {
                    $originalStream = $originalEntry.Open()
                    try { $originalStream.CopyTo($stream) } finally { $originalStream.Dispose() }
                }
            } finally { $stream.Dispose() }
        }
        if ($mode -eq 'duplicate') { $zip.CreateEntry('main/App.class').Open().Dispose() }
    } finally {
        $zip.Dispose()
        $sourceJar.Dispose()
    }
    Reject "jar-$mode" { Assert-CandidateJar $editedJar $classes $expected $depNames } 'JAR entries|JAR class bytes|manifest'
}
$nativeProfile = (Get-Content -Raw -LiteralPath (Join-Path $repo "$policyPath/artifacts-policy.json") | ConvertFrom-Json).native
$nativeBytes = [IO.File]::ReadAllBytes($NativeFile)
$nativeBytes[18] = 62
[IO.File]::WriteAllBytes($badNative,$nativeBytes)
Reject 'native-bad-abi' { Assert-NativeProfile $badNative $nativeProfile } 'ELF ABI'
Reject 'unsafe-relative-path' { Assert-RelativeName '../never-write' } 'Unsafe'

function Posix([string]$Path) {
    $p = [IO.Path]::GetFullPath($Path).Replace('\','/')
    "/$($p.Substring(0,1).ToLowerInvariant())$($p.Substring(2))"
}
$verifier = Posix (Join-Path $PSScriptRoot 'verify_action_v2_candidate.sh')
$recordSha = Get-Sha $record
$verify = @($verifier,(Posix $record),$recordSha,'--allow-test-only')
$archiveArgs = @('--archive',(Posix $archive))
$version = Run $PosixShell @('-c','printf "%s\n" "$BASH_VERSION"; uname -a; tar --version; /usr/bin/openssl version')
Say-Pass 'posix-environment' ($version -join ' | ')
$passed = Run $PosixShell ($verify + $archiveArgs)
if ($passed -cne 'PASS TEST_ONLY ARCHIVE P7=NOT_RUN') { throw "Unexpected archive result: $passed" }
Say-Pass 'posix-archive' "$passed"
Reject 'posix-test-only-gate' { Run $PosixShell ($verify[0..2] + $archiveArgs) } 'test-only'
Reject 'posix-unapproved-record' { Run $PosixShell (@($verifier,(Posix $record),('0' * 64),'--allow-test-only') + $archiveArgs) } 'hash mismatch'
$badRecord = Join-Path $TestDirectory 'malformed-record.txt'
[IO.File]::WriteAllText($badRecord,"status=TEST_ONLY" + [char]10,$utf8)
Reject 'posix-malformed-record' {
    Run $PosixShell (@($verifier,(Posix $badRecord),(Get-Sha $badRecord),'--allow-test-only') + $archiveArgs)
} 'missing'
$badArchive = Join-Path $TestDirectory 'altered.tar.gz'
Copy-Item -LiteralPath $archive -Destination $badArchive
[IO.File]::AppendAllText($badArchive,'tampered')
Reject 'posix-bad-archive-hash' { Run $PosixShell ($verify + @('--archive',(Posix $badArchive))) } 'hash mismatch'

$deployment = Join-Path $TestDirectory 'synthetic deployment'
New-Item -ItemType Directory -Path $deployment | Out-Null
Run $tar @('-xf',$archive,'-C',$deployment) | Out-Null
$root = Join-Path $deployment 'RobotController'
Copy-Item -LiteralPath "$root\System.properties.example" -Destination "$root\System.properties"
foreach ($name in $depNames) {
    Copy-Item -LiteralPath (Join-Path $DependencyDirectory $name) -Destination "$root\lib"
}
$settings = Get-Sha "$root\System.properties"
$deploymentArgs = @('--deployment',(Posix $root),'--settings-sha256',$settings)
$passed = Run $PosixShell ($verify + $deploymentArgs)
if ($passed -cne 'PASS TEST_ONLY DEPLOYMENT P7=NOT_RUN') { throw "Unexpected deployment result: $passed" }
Say-Pass 'posix-deployment' "$passed"
[IO.File]::AppendAllText("$root\System.properties",'# synthetic drift')
Reject 'posix-settings-drift' { Run $PosixShell ($verify + $deploymentArgs) } 'hash mismatch'
Copy-Item -LiteralPath "$root\System.properties.example" -Destination "$root\System.properties" -Force
$sentinel = "$root\unexpected.txt"
[IO.File]::WriteAllText($sentinel,'preserve',$utf8)
Reject 'posix-extra-deployment-file' { Run $PosixShell ($verify + $deploymentArgs) } 'path set differs'
$sentinelHash = Get-Sha $sentinel

$alteredRoot = Join-Path $valid 'staging/package/RobotController'
Copy-Item -LiteralPath $sentinel -Destination $alteredRoot
Run $tar @('--format','ustar','-czf',$badArchive,'-C',(Split-Path $alteredRoot),'RobotController') | Out-Null
$revised = [IO.File]::ReadAllText($record).Replace("archive_sha256=$(Get-Sha $archive)","archive_sha256=$(Get-Sha $badArchive)")
[IO.File]::WriteAllText($badRecord,$revised,$utf8)
$alteredArgs = @($verifier,(Posix $badRecord),(Get-Sha $badRecord),'--allow-test-only','--archive',(Posix $badArchive))
Reject 'posix-extra-tar-member' { Run $PosixShell $alteredArgs } 'unexpected, missing or duplicate'
if ((Get-Sha $sentinel) -cne $sentinelHash) { throw 'Verifier modified existing deployment' }
Remove-Item -LiteralPath $sentinel
$escaped = Join-Path $TestDirectory 'escaped.txt'
Run $PosixShell @('-c',
    'exec /usr/bin/tar --format=ustar --transform="s|^RobotController/unexpected.txt$|../escaped.txt|" -czf "$1" -C "$2" RobotController',
    'p6b',(Posix $badArchive),(Posix (Split-Path $alteredRoot))) | Out-Null
$revised = [IO.File]::ReadAllText($record).Replace("archive_sha256=$(Get-Sha $archive)","archive_sha256=$(Get-Sha $badArchive)")
[IO.File]::WriteAllText($badRecord,$revised,$utf8)
$alteredArgs[2] = Get-Sha $badRecord
Reject 'posix-tar-path-escape' { Run $PosixShell $alteredArgs } 'unexpected|cannot enumerate'
if (Test-Path -LiteralPath $escaped) { throw 'Verifier wrote outside scratch' }
Remove-Item -LiteralPath "$alteredRoot\unexpected.txt"
$packagedReadme = Join-Path $alteredRoot 'README.md'
[IO.File]::AppendAllText($packagedReadme,'injected payload drift')
Run $tar @('--format','ustar','-czf',$badArchive,'-C',(Split-Path $alteredRoot),'RobotController') | Out-Null
$revised = [IO.File]::ReadAllText($record).Replace("archive_sha256=$(Get-Sha $archive)","archive_sha256=$(Get-Sha $badArchive)")
[IO.File]::WriteAllText($badRecord,$revised,$utf8)
$alteredArgs[2] = Get-Sha $badRecord
Reject 'posix-tar-payload-hash' { Run $PosixShell $alteredArgs } 'hash mismatch'
Copy-Item -LiteralPath "$root\README.md" -Destination $packagedReadme -Force
Move-Item -LiteralPath "$root\LICENSE" -Destination "$TestDirectory\removed-license"
Reject 'posix-missing-deployment-file' { Run $PosixShell ($verify + $deploymentArgs) } 'path set differs'

$hashTools = Join-Path $TestDirectory 'fallback-bin'
New-Item -ItemType Directory -Path $hashTools | Out-Null
foreach ($tool in 'openssl','mktemp','rm','cat','sort','cmp','grep','tar','gzip','sed','find') {
    [IO.File]::WriteAllText((Join-Path $hashTools $tool),
        ('#!/bin/sh' + [char]10 + 'exec /usr/bin/' + $tool + ' "$@"' + [char]10),$utf8)
}
$fallback = Join-Path $hashTools 'openssl'
$posixFallback = Posix $hashTools
$hashShellArgs = @('-c','PATH="$1"; export PATH; shift; exec /bin/sh "$@"','p6b',$posixFallback) + $verify + $archiveArgs
$passed = Run $PosixShell $hashShellArgs
if ($passed -cne 'PASS TEST_ONLY ARCHIVE P7=NOT_RUN') { throw "Unexpected OpenSSL result: $passed" }
Say-Pass 'posix-fallback-openssl' "$passed"
[IO.File]::WriteAllText($fallback, '#!/bin/sh' + [char]10 + 'exit 9' + [char]10,$utf8)
$posixFallback = Posix $hashTools
Reject 'posix-fallback-failure' {
    Run $PosixShell (@('-c','PATH="$1"; export PATH; shift; exec /bin/sh "$@"','p6b',$posixFallback) + $verify + $archiveArgs)
} 'openssl failed'
[IO.File]::WriteAllText($fallback, '#!/bin/sh' + [char]10 + "printf '%s\n' malformed" + [char]10,$utf8)
Reject 'posix-fallback-malformed' {
    Run $PosixShell (@('-c','PATH="$1"; export PATH; shift; exec /bin/sh "$@"','p6b',$posixFallback) + $verify + $archiveArgs)
} 'unexpected openssl output'

"ALL CANDIDATE TOOL TESTS PASSED ($script:checks cases, TEST_ONLY)"
