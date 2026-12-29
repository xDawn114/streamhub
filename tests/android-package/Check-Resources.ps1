#Requires -Version 7.0
param([Parameter(Mandatory)][string]$FixtureRoot)

$ErrorActionPreference = 'Stop'
$scriptPath = (Resolve-Path "$PSScriptRoot/../../scripts/构建安卓端.ps1").Path
$errors = $null
$tree = [Management.Automation.Language.Parser]::ParseFile($scriptPath, [ref]$null, [ref]$errors)
if ($errors) { throw $errors[0] }
$method = $tree.FindAll({param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -ceq 'Get-AndroidPayload'}, $false)
if ($method.Count -ne 1) { throw 'Missing APK preparation step' }
. ([scriptblock]::Create($method[0].Extent.Text))

$root = [IO.Path]::GetFullPath($FixtureRoot)
if (Test-Path -LiteralPath $root) { throw 'Use a fresh fixture directory' }
$null = New-Item -ItemType Directory -Path $root
$owner = 'org.bouncycastle.pqc.crypto.picnic.LowmcConstantsL'
$path = 'org/bouncycastle/pqc/crypto/picnic/lowmcL'
$removed = @(1,3,5 | ForEach-Object { "$owner$_" })
$files = [ordered]@{
    'classes.dex' = 'release'
    'classes2.dex' = 'secondary'
    'lib/arm64-v8a/libretained.so' = 'native'
    'assets/lowmcL1.bin.properties' = 'same name in another folder'
    'org/bouncycastle/pqc/crypto/picnic/lowmcL7.bin.properties' = 'future table'
    'META-INF/LICENSE.txt' = 'license'
}
foreach ($i in 1,3,5) { $files["$path$i.bin.properties"] = "table $i" }

function Check-Case($Name, $Lines, $Changed = @{}, [switch]$Prune) {
    $dir = (New-Item -ItemType Directory -Path "$root/$Name").FullName
    $inputFile = "$dir/source.apk"
    $usage = "$dir/usage.txt"
    if ($null -ne $Lines) { [IO.File]::WriteAllLines($usage, [string[]]$Lines) }
    $zip = [IO.Compression.ZipFile]::Open($inputFile, 'Create')
    try {
        foreach ($k in $files.Keys) {
            $value = if ($Changed.ContainsKey($k)) { $Changed[$k] } else { $files[$k] }
            if ($null -eq $value) { continue }
            $data = [Text.Encoding]::UTF8.GetBytes($value)
            $s = $zip.CreateEntry($k).Open()
            try { $s.Write($data, 0, $data.Length) } finally { $s.Dispose() }
        }
    } finally { $zip.Dispose() }
    $original = (Get-FileHash -LiteralPath $inputFile).Hash
    $result = Get-AndroidPayload $inputFile $usage $dir
    if ($result -isnot [string] -or ($result -cne $inputFile) -ne $Prune.IsPresent) { throw "Incorrect choice: $Name" }
    if ($original -cne (Get-FileHash -LiteralPath $inputFile).Hash) { throw 'Gradle output mutated' }
    if ($Prune) {
        $keep = @($files.Keys | Where-Object { $_ -cnotin @("$($path)1.bin.properties","$($path)3.bin.properties","$($path)5.bin.properties") })
        $out = [IO.Compression.ZipFile]::OpenRead($result)
        try {
            if (($out.Entries.FullName -join '|') -cne ($keep -join '|')) { throw 'Changed unrelated entries or order' }
            foreach ($k in $keep) {
                $s = [IO.StreamReader]::new($out.GetEntry($k).Open())
                try { if ($s.ReadToEnd() -cne $files[$k]) { throw "Changed bytes: $k" } } finally { $s.Dispose() }
            }
        } finally { $out.Dispose() }
    }
    "PASS $Name"
}

Check-Case 'unused' $removed -Prune
Check-Case 'unverified' $null
Check-Case 'partial-class' @($removed[0], ($removed[1] + ':'), $removed[2])
Check-Case 'still-used' $removed[0..1]
Check-Case 'different-namespace' @($removed[0], $removed[1], ('x.' + $removed[2]))
Check-Case 'referenced-dex' $removed @{'classes.dex' = 'lowmcL1.bin.properties'}
Check-Case 'mixed-case-secondary-dex' $removed @{'classes2.dex' = "x`0LowmcConstants"}
Check-Case 'referenced-native' $removed @{'lib/arm64-v8a/libretained.so' = '.bin.properties'}
Check-Case 'changed-resource-layout' $removed @{"$($path)5.bin.properties" = $null}
