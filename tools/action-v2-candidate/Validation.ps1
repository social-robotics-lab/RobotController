# Loaded only from a byte-verified detached checkout.
function Assert-Exact($Actual, $Expected, [string]$Label) {
    $a = [string[]]@($Actual | Where-Object { $null -ne $_ })
    $e = [string[]]@($Expected | Where-Object { $null -ne $_ })
    [Array]::Sort($a, [StringComparer]::Ordinal)
    [Array]::Sort($e, [StringComparer]::Ordinal)
    if ($a.Count -ne $e.Count) { throw "$Label count mismatch ($($a.Count) vs $($e.Count))" }
    for ($i = 0; $i -lt $a.Count; $i++) {
        if ($a[$i] -cne $e[$i] -or ($i -gt 0 -and $a[$i] -ceq $a[$i-1])) {
            throw "$Label mismatch at $($a[$i]) (expected $($e[$i]))"
        }
    }
}

function Assert-RelativeName([string]$Name) {
    if ($Name -cnotmatch '^[A-Za-z0-9_.$-]+(/[A-Za-z0-9_.$-]+)*$') { throw "Unsafe name: $Name" }
    foreach ($part in $Name.Split('/')) {
        if ($part.EndsWith('.') -or $part -match '^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\.|$)' -or
            $part -ieq '.git') { throw "Unsafe path component: $Name" }
    }
}

function Get-PlainEntries([string]$Directory) {
    foreach ($item in Get-ChildItem -LiteralPath $Directory -Force) {
        if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw "Reparse point: $($item.FullName)" }
        $item
        if ($item.PSIsContainer) { Get-PlainEntries $item.FullName }
    }
}

function Get-ByteSha([byte[]]$Bytes) {
    $sha = [Security.Cryptography.SHA256]::Create()
    try { return [BitConverter]::ToString($sha.ComputeHash($Bytes)).Replace('-', '').ToLowerInvariant() }
    finally { $sha.Dispose() }
}

function Assert-Class([byte[]]$Data, [string]$Name) {
    if ($Data.Length -lt 24 -or [BitConverter]::ToString($Data, 0, 8) -cne 'CA-FE-BA-BE-00-00-00-34') {
        throw "Invalid Java 8 class header: $Name"
    }
    # Walk the constant pool and length-delimited sections to reject incomplete class files.
    $stream = [IO.MemoryStream]::new($Data, $false)
    try {
        $stream.Position = 8
        function Number([int]$Width) {
            $value = 0L
            for ($j=0; $j -lt $Width; $j++) {
                $next = $stream.ReadByte()
                if ($next -lt 0) { throw "Truncated class: $Name" }
                $value = ($value * 256) + $next
            }
            return $value
        }
        function Skip([long]$Length) {
            if ($Length -gt ($stream.Length - $stream.Position)) { throw "Truncated class: $Name" }
            $stream.Position += $Length
        }
        function Attributes {
            $count = Number 2
            for ($j=0; $j -lt $count; $j++) { Skip 2; Skip (Number 4) }
        }
        $pool = Number 2
        if ($pool -lt 1) { throw "Empty constant pool: $Name" }
        for ($i=1; $i -lt $pool; $i++) {
            switch (Number 1) {
                1 { Skip (Number 2) }
                { $_ -in 3,4,9,10,11,12,18 } { Skip 4 }
                { $_ -in 5,6 } { Skip 8; $i++; if ($i -ge $pool) { throw "Invalid constant pool: $Name" } }
                { $_ -in 7,8,16 } { Skip 2 }
                15 { Skip 3 }
                default { throw "Invalid constant pool tag: $Name" }
            }
        }
        Skip 6
        Skip (2 * (Number 2))
        for ($section=0; $section -lt 2; $section++) {
            $members = Number 2
            for ($i=0; $i -lt $members; $i++) { Skip 6; Attributes }
        }
        Attributes
        if ($stream.Position -ne $stream.Length) { throw "Unexpected trailing class bytes: $Name" }
    } finally { $stream.Dispose() }
}

function Assert-CandidateJar([string]$JarPath, [string]$Classes, [string[]]$Names, [string[]]$DependencyNames) {
    $classNames = @()
    $classHashes = @{}
    foreach ($item in @(Get-PlainEntries $Classes | Where-Object { -not $_.PSIsContainer })) {
        $name = $item.FullName.Substring($Classes.Length + 1).Replace('\', '/')
        Assert-RelativeName $name
        $data = [IO.File]::ReadAllBytes($item.FullName)
        Assert-Class $data $name
        $classNames += $name
        $classHashes[$name] = Get-ByteSha $data
    }
    Assert-Exact $classNames $Names 'Compiler class inventory'
    $dirs = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($name in $Names) {
        for ($cut = $name.LastIndexOf('/'); $cut -gt 0; $cut = $name.LastIndexOf('/', $cut-1)) {
            [void]$dirs.Add($name.Substring(0, $cut+1))
        }
    }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::OpenRead($JarPath)
    try {
        Assert-Exact @($zip.Entries | ForEach-Object FullName) ($Names + @($dirs | ForEach-Object { $_ }) + @('META-INF/','META-INF/MANIFEST.MF')) 'JAR entries'
        foreach ($entry in $zip.Entries) {
            if ($entry.FullName.EndsWith('/')) {
                if ($entry.Length -ne 0) { throw 'Nonempty JAR directory entry' }
                continue
            }
            $stream = $entry.Open()
            try {
                if ($entry.FullName -ceq 'META-INF/MANIFEST.MF') {
                    if ($entry.Length -gt 2048) { throw 'Unexpectedly large manifest' }
                    $reader = [IO.StreamReader]::new($stream)
                    $lf = [string][char]10
                    $manifest = $reader.ReadToEnd().Replace(([string][char]13 + $lf), $lf)
                    $classpath = ($DependencyNames | ForEach-Object { "lib/$_" }) -join ' '
                    $lines = @($manifest.Replace(($lf + ' '), '').Split([char]10))
                    if ($lines.Count -ne 6 -or $lines[0] -cne 'Manifest-Version: 1.0' -or
                        @($lines | Where-Object { $_ -ceq 'Main-Class: main.App' }).Count -ne 1 -or
                        @($lines | Where-Object { $_ -ceq "Class-Path: $classpath" }).Count -ne 1 -or
                        @($lines | Where-Object { $_ -match '^Created-By: 1\.8\.[ -~]+$' }).Count -ne 1 -or
                        $lines[4] -cne '' -or $lines[5] -cne '') { throw 'Unexpected JAR manifest' }
                } else {
                    $original = Join-Path $Classes $entry.FullName
                    if ($entry.Length -ne (Get-Item -LiteralPath $original).Length) {
                        throw "JAR class length differs: $($entry.FullName)"
                    }
                    $sha = [Security.Cryptography.SHA256]::Create()
                    try { $digest = [BitConverter]::ToString($sha.ComputeHash($stream)).Replace('-', '').ToLowerInvariant() }
                    finally { $sha.Dispose() }
                    if ($digest -cne $classHashes[$entry.FullName]) { throw "JAR class bytes differ: $($entry.FullName)" }
                }
            } finally { $stream.Dispose() }
        }
    } finally { $zip.Dispose() }
}

function Assert-NativeProfile([string]$Path, $Profile) {
    $b = [IO.File]::ReadAllBytes($Path)
    if ($b.Length -lt 52 -or [BitConverter]::ToString($b,0,7) -cne '7F-45-4C-46-01-01-01') {
        throw 'Invalid ELF32 little-endian signature'
    }
    function U16([int]$Offset) { [BitConverter]::ToUInt16($b, $Offset) }
    function U32([int]$Offset) { [BitConverter]::ToUInt32($b, $Offset) }
    function Assert-Range([long]$Offset, [long]$Length) {
        if ($Offset -lt 0 -or $Length -lt 0 -or $Offset + $Length -gt $b.Length) { throw 'ELF range outside input' }
    }
    function ReadString([long]$Start, [long]$Length, [long]$Index) {
        if ($Index -ge $Length) { throw 'ELF string index outside table' }
        $end = $Start + $Index
        while ($end -lt $Start + $Length -and $b[$end] -ne 0) { $end++ }
        if ($end -ge $Start + $Length) { throw 'Unterminated ELF string' }
        return [Text.Encoding]::ASCII.GetString($b, $Start + $Index, $end - $Start - $Index)
    }
    if ((U16 16) -ne 3 -or (U16 18) -ne 3 -or (U16 40) -ne 52 -or (U16 46) -ne 40) {
        throw 'ELF ABI must be ET_DYN / EM_386'
    }
    $table = U32 32
    $count = U16 48
    Assert-Range $table (40 * $count)
    $needed = @()
    $jni = @()
    $tables = @()
    for ($i=0; $i -lt $count; $i++) {
        $header = $table + (40 * $i)
        $kind = U32 ($header+4)
        if ($kind -notin 6,11) { continue }
        $tables += [string]$kind
        $link = U32 ($header+24)
        if ($link -ge $count) { throw 'ELF invalid linked string table' }
        $strings = $table + (40 * $link)
        if ((U32 ($strings+4)) -ne 3) { throw 'ELF invalid string table type' }
        $str = U32 ($strings+16)
        $strLength = U32 ($strings+20)
        Assert-Range $str $strLength
        $offset = U32 ($header+16)
        $length = U32 ($header+20)
        $stride = if ($kind -eq 6) { 8 } else { 16 }
        if ((U32 ($header+36)) -ne $stride -or $length % $stride) { throw 'ELF invalid entry sizes' }
        Assert-Range $offset $length
        for ($p=$offset; $p -lt $offset+$length; $p+=$stride) {
            if ($kind -eq 6) {
                if ((U32 $p) -eq 0) { break }
                if ((U32 $p) -eq 1) { $needed += ReadString $str $strLength (U32 ($p+4)) }
            } elseif ((U16 ($p+14)) -ne 0) {
                $name = ReadString $str $strLength (U32 $p)
                if ($name.StartsWith('Java_utils_AlsaPcm_', [StringComparison]::Ordinal)) { $jni += $name }
            }
        }
    }
    Assert-Exact $tables @('6','11') 'ELF dynamic tables'
    Assert-Exact $needed $Profile.needed 'ELF DT_NEEDED'
    Assert-Exact $jni $Profile.symbols 'ELF JNI exports'
    'ELF32 little-endian ET_DYN EM_386'
    $needed
    $jni
}

function Assert-CandidateTar([string]$Archive, [string[]]$Members, [hashtable]$Hashes, [string]$Scratch) {
    $names = @(Invoke-Checked $Tar @('-tf', $Archive))
    Assert-Exact $names $Members 'Tar member names'
    $types = @(Invoke-Checked $Tar @('-tvf', $Archive))
    if ($types.Count -ne $names.Count) { throw 'Tar member type listing length mismatch' }
    for ($i=0; $i -lt $names.Count; $i++) {
        $type = if ($names[$i].EndsWith('/')) { 'd' } else { '-' }
        if (-not $types[$i].StartsWith($type)) { throw "Unsafe tar entry type: $($names[$i])" }
    }
    New-Item -ItemType Directory -Path $Scratch | Out-Null
    Invoke-Checked $Tar @('-xf', $Archive, '-C', $Scratch) | Out-Null
    $observed = @()
    foreach ($item in Get-PlainEntries $Scratch) {
        $name = $item.FullName.Substring($Scratch.Length+1).Replace('\','/')
        if ($item.PSIsContainer) { $observed += "$name/"; continue }
        $observed += $name
        if (!$Hashes.ContainsKey($name) -or (Get-Sha $item.FullName) -cne $Hashes[$name]) {
            throw "Tar payload hash mismatch: $name"
        }
    }
    Assert-Exact $observed $Members 'Extracted paths'
}
