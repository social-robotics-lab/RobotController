# Loaded only from a byte-verified detached checkout.
function Invoke-CandidateSuites([string]$Checkout, [string]$Build, [string]$Scratch,
        [string]$Logs, [string]$Deps, [hashtable]$Jdk, $Policy) {
    $allTests = @(Get-ChildItem -LiteralPath "$Checkout\test" -Recurse -File -Filter '*.java')
    $testNames = @($allTests | Where-Object Name -like '*Test.java' | ForEach-Object {
        $_.FullName.Substring($Checkout.Length + 6).Replace('\','.').Substring(0,
            $_.FullName.Length - $Checkout.Length - 11)
    })
    Assert-Exact $testNames $Policy.suites.name 'Exact test program inventory'
    $testClasses = "$Scratch\test-classes"
    $pureClasses = "$Scratch\pure-classes"
    $runDir = "$Scratch\fake-runtime"
    foreach ($path in $testClasses,$pureClasses,$runDir) { New-Item -ItemType Directory -Path $path | Out-Null }
    $compileCp = (@("$Build\classes") + @($Policy.dependencies.PSObject.Properties.Name | ForEach-Object {
        Join-Path $Deps $_
    })) -join [IO.Path]::PathSeparator
    $base = @('-encoding','UTF-8','-source','1.8','-target','1.8','-Xlint:all','-proc:none')
    Invoke-Checked $Jdk.javac ($base + @('-cp',$compileCp,'-d',$testClasses) + $allTests.FullName) "$Logs\test-compile.log" | Out-Null
    $pureSource = @(Get-ChildItem -LiteralPath "$Checkout\src\action","$Checkout\test\action" -File -Filter '*.java' |
        Where-Object Name -notlike 'Vstone*')
    $converters = @(
        Get-ChildItem -LiteralPath "$Checkout\src\servo" -File -Filter 'ServoConverter_*.java'
        Get-ChildItem -LiteralPath "$Checkout\src\led" -File -Filter 'LedConverter_*.java'
    )
    $json = Join-Path $Deps 'json-20180813.jar'
    Invoke-Checked $Jdk.javac ($base + @('-cp',$json,'-d',$pureClasses) + $pureSource.FullName +
        $converters.FullName) "$Logs\pure-compile.log" | Out-Null

    # The runtime sees only compiled Fake tests and the one JSON library used by TCP.
    $cp = @("$Build\classes",$testClasses,(Join-Path $Deps 'json-20180813.jar')) -join [IO.Path]::PathSeparator
    $summaries = @()
    Push-Location -LiteralPath $runDir
    try {
        foreach ($suite in $Policy.suites) {
            $testCp = if ($suite.pure) { "$pureClasses$([IO.Path]::PathSeparator)$json" } else { $cp }
            $output = @(Invoke-Checked $Jdk.java @("-Djava.library.path=$runDir",'-cp',$testCp,$suite.name) "$Logs\$($suite.name).log")
            $summary = @($output | Where-Object { $_ -match '^ALL .* PASSED ' })
            if ($summary.Count -ne 1 -or $summary[0] -cne $suite.summary) {
                throw "Test result differs from policy: $($suite.name)"
            }
            $summaries += "$($suite.name): $($summary[0])"
        }
    } finally { Pop-Location }
    Write-Lines "$Logs\test-summary.txt" $summaries
}
