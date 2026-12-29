using System.IO.Compression;
using System.Reflection.Metadata;
using System.Reflection.PortableExecutable;
using System.Security.Cryptography;
using System.Text.Json;
using StreamHub.Packaging;

// Parse single-file bundle and CLI metadata only. Never load/run installer code.
if (args.Length is < 2 or > 3 || args[1] is not ("none" or "payload") || args.Length == 3 && args[1] != "payload") throw new ArgumentException("file.exe none|payload [empty-export-directory]");
using var installer = File.OpenRead(args[0]);
var bundle = SetupBundle.Read(installer);
installer.Position = bundle.AssemblyOffset;
byte[] assembly = new byte[bundle.Size];
if (bundle.Compressed > 0)
{
    byte[] packed = new byte[bundle.Compressed];
    installer.ReadExactly(packed);
    using var inflater = new DeflateStream(new MemoryStream(packed, false), CompressionMode.Decompress);
    inflater.ReadExactly(assembly);
    if (inflater.ReadByte() != -1) throw new InvalidDataException("Bundle entry size differs.");
}
else installer.ReadExactly(assembly);
using var pe=new PEReader(new MemoryStream(assembly,false)); var metadata=pe.GetMetadataReader(); byte[]? payload=null, nativeRecord=null;
foreach(var handle in metadata.ManifestResources)
{
    var resource=metadata.GetManifestResource(handle);
    var resourceName=metadata.GetString(resource.Name);
    if(resourceName is not ("StreamHub.Payload.zip" or "StreamHub.Sunshine.build.json"))continue;
    if(!resource.Implementation.IsNil)throw new InvalidDataException("External payload resource unsupported.");
    var data=pe.GetSectionData(pe.PEHeaders.CorHeader!.ResourcesDirectory.RelativeVirtualAddress+checked((int)resource.Offset)).GetReader();
    int size=data.ReadInt32();var value=data.ReadBytes(size);
    if(resourceName=="StreamHub.Payload.zip")payload=value;else nativeRecord=value;
}
if(args[1]=="none") { if(payload is not null)throw new InvalidDataException("Uninstaller contains installation payload."); Console.WriteLine("PASS: bundled uninstaller has no installation payload; installer code not executed.");return; }
if(payload is null)throw new InvalidDataException("Installation payload missing.");
using var container=PayloadContainer.Open(new MemoryStream(payload,false), installer);
var archive=container.Archive;
var logical=StreamHub.Packaging.PayloadArchive.Open(archive);
logical.VerifyFiles();
if(nativeRecord is null)throw new InvalidDataException("Installer is missing its pinned native engine record.");
using var nativeStream=new MemoryStream(nativeRecord,false);
var pinnedEngine=StreamHub.Packaging.EngineIntegrity.ExpectedHash(nativeStream);
foreach(var profile in new[]{"remote","tablet"})
{
    var engine=logical.Files[$"components/streaming/{profile}/sunshine.exe"];
    using var input=engine.Open();
    StreamHub.Packaging.EngineIntegrity.Verify(input,pinnedEngine,profile);
}
var manifestEntry=archive.GetEntry("组件清单.json")??throw new InvalidDataException("Component manifest missing.");
using var manifestStream=manifestEntry.Open();using var manifest=JsonDocument.Parse(manifestStream);
Console.WriteLine($"PASS: bundled payload reconstructs {logical.Files.Count} verified files ({logical.AliasCount} aliases), version {manifest.RootElement.GetProperty("version").GetString()}; installer code not executed.");
if (args.Length == 3) { logical.Extract(args[2]); Console.WriteLine("PASS: verified resources exported without running installer code."); }
