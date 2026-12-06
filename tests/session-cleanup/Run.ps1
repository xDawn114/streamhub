param([string]$ScratchRoot = (Join-Path ([IO.Path]::GetTempPath()) 'inpalm-host-tests\stage129\host-tests'))
$ErrorActionPreference = 'Stop'
$scratch = [IO.Path]::GetFullPath($ScratchRoot)
$allowed = [IO.Path]::GetFullPath((Join-Path ([IO.Path]::GetTempPath()) 'inpalm-host-tests\stage129')).TrimEnd([IO.Path]::DirectorySeparatorChar) + [IO.Path]::DirectorySeparatorChar
if (-not $scratch.StartsWith($allowed, [StringComparison]::OrdinalIgnoreCase) -or
    $scratch.StartsWith(($allowed + 'product-source'), [StringComparison]::OrdinalIgnoreCase) -or
    $scratch -match '(?i)[\\/]product-source') {
    throw 'Host test outputs must stay in a separate stage129 scratch tree.'
}
if (Test-Path -LiteralPath $scratch) { throw 'Choose a fresh test directory; existing evidence will not be overwritten.' }
New-Item -ItemType Directory -Path $scratch | Out-Null
$artifacts = Join-Path $scratch 'artifacts'
# Use the canonical public source icon read-only, without requiring an older
# private source snapshot or changing product resources.
$icon = Join-Path $scratch 'brand.ico'
Copy-Item -LiteralPath (Join-Path $PSScriptRoot '..\..\host\Assets\InPalm.ico') -Destination $icon
$targets = Join-Path $scratch 'HostTestResources.targets'
$override = @'
<Project>
  <Target Name="UseHostTestResources" BeforeTargets="PrepareForBuild" Condition="'$(MSBuildProjectName)' == 'StreamHub.Service'">
    <ItemGroup>
      <EmbeddedResource Remove="../host/Assets/InPalm.ico" />
      <EmbeddedResource Include="__ICON__" LogicalName="StreamHub.BrandIcon.ico" />
    </ItemGroup>
  </Target>
</Project>
'@
[IO.File]::WriteAllText($targets, $override.Replace('__ICON__', [Security.SecurityElement]::Escape($icon)), [Text.UTF8Encoding]::new($false))
& dotnet build (Join-Path $PSScriptRoot 'SessionCleanupChecks.csproj') -c Release --artifacts-path $artifacts "-p:CustomAfterMicrosoftCommonTargets=$targets" --nologo 2>&1 |
    Tee-Object -FilePath (Join-Path $scratch 'build.log')
if ($LASTEXITCODE -ne 0) { throw 'Host service and focused test Release build failed.' }
& dotnet (Join-Path $artifacts 'bin\SessionCleanupChecks\release\SessionCleanupChecks.dll') (Join-Path $scratch 'fixtures') 2>&1 |
    Tee-Object -FilePath (Join-Path $scratch 'run.log')
if ($LASTEXITCODE -ne 0) { throw 'Focused session cleanup checks failed.' }
