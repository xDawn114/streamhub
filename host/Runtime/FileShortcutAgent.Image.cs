using System.Buffers.Binary;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using DataFormats = System.Windows.DataFormats;
using DataObject = System.Windows.DataObject;

namespace StreamHub.Host.Runtime;

internal static partial class FileShortcutAgent
{
    private const string InvalidImage = "图片无法安全解码。请改用 16 MiB 以内、单边不超过 8192 且不超过 1600 万像素的 PNG、JPEG 或 BMP。";
    private static bool IsImage(string path) => Path.GetExtension(path).ToLowerInvariant() is ".png" or ".jpg" or ".jpeg" or ".bmp";

    private static DataObject UploadData(string path, int format)
    {
        var data = new DataObject();
        if (format == CfUnicodeText) data.SetData(DataFormats.UnicodeText, path, false);
        else if (format == CfFileDrop) data.SetData(DataFormats.FileDrop, new[] { path }, false);
        else throw new Rejected(NoTarget);
        return data;
    }

    private static DataObject ClipboardData(string path)
    {
        if (!IsImage(path)) return UploadData(path, CfFileDrop);
        var data = new DataObject();
        try
        {
            using var input = File.OpenRead(path);
            if (input.Length is < 24 or > 16 * 1024 * 1024) throw new Rejected(InvalidImage);
            Span<byte> header = stackalloc byte[24];
            input.ReadExactly(header);
            input.Position = 0;
            // Use only the built-in, declared decoder. Inspect dimensions before allocating a raster.
            const BitmapCreateOptions options = BitmapCreateOptions.IgnoreColorProfile | BitmapCreateOptions.DelayCreation;
            const BitmapCacheOption cache = BitmapCacheOption.None;
            BitmapDecoder decoder;
            switch (Path.GetExtension(path).ToLowerInvariant())
            {
                case ".png" when header[..8].SequenceEqual(new byte[] { 137, 80, 78, 71, 13, 10, 26, 10 }) && header[12..16].SequenceEqual("IHDR"u8):
                    CheckDimensions(BinaryPrimitives.ReadInt32BigEndian(header[16..]), BinaryPrimitives.ReadInt32BigEndian(header[20..]));
                    decoder = new PngBitmapDecoder(input, options, cache);
                    break;
                case ".jpg" or ".jpeg" when header[0] == 0xff && header[1] == 0xd8 && header[2] == 0xff:
                    decoder = new JpegBitmapDecoder(input, options, cache);
                    break;
                case ".bmp" when header[..2].SequenceEqual("BM"u8):
                    decoder = new BmpBitmapDecoder(input, options, cache);
                    break;
                default: throw new Rejected(InvalidImage);
            }
            if (decoder.Frames.Count != 1) throw new Rejected(InvalidImage);
            var frame = decoder.Frames[0];
            CheckDimensions(frame.PixelWidth, frame.PixelHeight);
            var oriented = decoder is JpegBitmapDecoder ? OrientCameraFrame(frame) : frame;
            // Strip untrusted metadata, embedded profiles and trailing content. Both formats use the same decoded pixels.
            var source = new FormatConvertedBitmap(oriented, PixelFormats.Bgra32, null, 0);
            int width = source.PixelWidth, height = source.PixelHeight;
            int stride = checked(width * 4);
            var pixels = new byte[checked(stride * height)];
            source.CopyPixels(pixels, stride, 0);
            var bitmap = BitmapSource.Create(width, height, 96, 96, PixelFormats.Bgra32, null, pixels, stride);
            bitmap.Freeze();
            var png = new MemoryStream();
            var encoder = new PngBitmapEncoder();
            encoder.Frames.Add(BitmapFrame.Create(bitmap));
            encoder.Save(png);
            png.Position = 0;
            data.SetData("PNG", png, false);
            data.SetImage(bitmap);
            return data;
        }
        catch (Exception ex) when (ex is IOException or NotSupportedException or ArgumentException or ExternalException or
            InvalidOperationException or OverflowException or FormatException) { throw new Rejected(InvalidImage); }
    }

    private static BitmapSource OrientCameraFrame(BitmapFrame frame)
    {
        // Bake the camera orientation into the pixels before discarding all metadata.
        if (frame.Metadata is not BitmapMetadata tags || tags.GetQuery("/app1/ifd/{ushort=274}") is not ushort orientation)
            return frame;
        var matrix = orientation switch
        {
            2 => new Matrix(-1, 0, 0, 1, 0, 0),
            3 => new Matrix(-1, 0, 0, -1, 0, 0),
            4 => new Matrix(1, 0, 0, -1, 0, 0),
            5 => new Matrix(0, 1, 1, 0, 0, 0),
            6 => new Matrix(0, 1, -1, 0, 0, 0),
            7 => new Matrix(0, -1, -1, 0, 0, 0),
            8 => new Matrix(0, -1, 1, 0, 0, 0),
            _ => Matrix.Identity
        };
        return matrix.IsIdentity ? frame : new TransformedBitmap(frame, new MatrixTransform(matrix));
    }

    private static void CheckDimensions(int width, int height)
    {
        if (width is < 1 or > 8192 || height is < 1 or > 8192 || (long)width * height > 16_000_000)
            throw new Rejected(InvalidImage);
    }
}
