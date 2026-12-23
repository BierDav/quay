using System;
using System.IO;
using System.IO.Compression;
using System.Text;
using DotKtX.Compose.Tizen.Host;

namespace Quay.Host.TestPort;

/// <summary>A picture of the video, 3 bytes a pixel, from its top left.</summary>
internal sealed record VideoPicture(byte[] Rgb, int Width, int Height);

/// <summary>What of the window's picture lets the video through, in the video's rectangle.</summary>
/// <param name="Clear">0..1, the share with nothing on it</param>
/// <param name="Covered">0..1, the share where nothing of the video can be seen</param>
internal readonly record struct Cover(double Clear, double Covered);

/// <summary>One frame as GL has it: 4 bytes a pixel, colours already multiplied by alpha, the bottom row first.</summary>
internal sealed record Picture(byte[] Rgba, int Width, int Height)
{
    /// <summary>Where the video shows. Null: hidden.</summary>
    public static (int X, int Y, int Width, int Height)? Place(VideoRect rect, int width, int height) => rect.Mode switch
    {
        VideoMode.Hidden => null,
        VideoMode.Fill => (0, 0, width, height),
        _ => (rect.X, rect.Y, rect.Width, rect.Height),
    };

    public Cover CoverOf(VideoRect rect)
    {
        if (Place(rect, Width, Height) is not { } r) return default;
        long all = 0, clear = 0, covered = 0;
        for (var y = Math.Max(0, r.Y); y < Math.Min(Height, r.Y + r.Height); y++)
        for (var x = Math.Max(0, r.X); x < Math.Min(Width, r.X + r.Width); x++)
        {
            var alpha = Rgba[((Height - 1 - y) * Width + x) * 4 + 3];
            all++;
            if (alpha == 0) clear++;
            if (alpha == 255) covered++;
        }
        return all == 0 ? default : new Cover((double)clear / all, (double)covered / all);
    }

    /// <summary>As RGB on black, or on the video in its rectangle, made smaller to <paramref name="width"/>.</summary>
    public byte[] Png(int width, VideoPicture? video = null, VideoRect rect = default)
    {
        width = width <= 0 ? Width : Math.Min(width, Width);
        var height = Math.Max(1, (int)((long)Height * width / Width));
        var below = Below(video, rect);
        var rows = new byte[height * (1 + width * 3)];
        var o = 0;
        for (var y = 0; y < height; y++)
        {
            rows[o++] = 0; // no filter: this must be quick on a TV
            int top = (int)((long)y * Height / height), bottom = Math.Max(top + 1, (int)((long)(y + 1) * Height / height));
            for (var x = 0; x < width; x++)
            {
                int left = (int)((long)x * Width / width), right = Math.Max(left + 1, (int)((long)(x + 1) * Width / width));
                int r = 0, g = 0, b = 0, count = (bottom - top) * (right - left);
                for (var sy = top; sy < bottom; sy++)
                for (var sx = left; sx < right; sx++)
                {
                    var i = ((Height - 1 - sy) * Width + sx) * 4;
                    int pr = Rgba[i], pg = Rgba[i + 1], pb = Rgba[i + 2], through = 255 - Rgba[i + 3];
                    if (through > 0 && below != null && below(sx, sy) is var v and >= 0)
                    {
                        pr += video!.Rgb[v] * through / 255;
                        pg += video.Rgb[v + 1] * through / 255;
                        pb += video.Rgb[v + 2] * through / 255;
                    }
                    (r, g, b) = (r + Math.Min(255, pr), g + Math.Min(255, pg), b + Math.Min(255, pb));
                }
                rows[o++] = (byte)(r / count);
                rows[o++] = (byte)(g / count);
                rows[o++] = (byte)(b / count);
            }
        }
        return Encode(rows, width, height);
    }

    public static byte[] Png(VideoPicture video)
    {
        var rows = new byte[video.Height * (1 + video.Width * 3)];
        for (var y = 0; y < video.Height; y++) Buffer.BlockCopy(video.Rgb, y * video.Width * 3, rows, y * (1 + video.Width * 3) + 1, video.Width * 3);
        return Encode(rows, video.Width, video.Height);
    }

    /// <summary>The video's byte under a pixel of the window, or -1. It keeps its shape: inside the rectangle, or filling it (Crop).</summary>
    private Func<int, int, int>? Below(VideoPicture? video, VideoRect rect)
    {
        if (video == null || Place(rect, Width, Height) is not { } r || r.Width <= 0 || r.Height <= 0) return null;
        double sx = (double)r.Width / video.Width, sy = (double)r.Height / video.Height;
        var scale = rect.Mode == VideoMode.Crop ? Math.Max(sx, sy) : Math.Min(sx, sy);
        double left = r.X + (r.Width - video.Width * scale) / 2, top = r.Y + (r.Height - video.Height * scale) / 2;
        return (x, y) =>
        {
            if (x < r.X || y < r.Y || x >= r.X + r.Width || y >= r.Y + r.Height) return -1;
            int vx = (int)Math.Floor((x - left) / scale), vy = (int)Math.Floor((y - top) / scale);
            return vx < 0 || vy < 0 || vx >= video.Width || vy >= video.Height ? -1 : (vy * video.Width + vx) * 3;
        };
    }

    private static byte[] Encode(byte[] rows, int width, int height)
    {
        using var png = new MemoryStream();
        png.Write(new byte[] { 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A });
        var head = new byte[13];
        Number(head, 0, (uint)width);
        Number(head, 4, (uint)height);
        (head[8], head[9]) = (8, 2); // 8 bits each of RGB
        Chunk(png, "IHDR", head);
        using var packed = new MemoryStream();
        using (var z = new ZLibStream(packed, CompressionLevel.Fastest, leaveOpen: true)) z.Write(rows);
        Chunk(png, "IDAT", packed.ToArray());
        Chunk(png, "IEND", Array.Empty<byte>());
        return png.ToArray();
    }

    private static void Chunk(Stream png, string type, byte[] data)
    {
        var bytes = new byte[data.Length + 12];
        Number(bytes, 0, (uint)data.Length);
        Encoding.ASCII.GetBytes(type).CopyTo(bytes, 4);
        data.CopyTo(bytes, 8);
        var crc = uint.MaxValue;
        for (var i = 4; i < data.Length + 8; i++) crc = Crc[(byte)(crc ^ bytes[i])] ^ (crc >> 8);
        Number(bytes, data.Length + 8, ~crc);
        png.Write(bytes);
    }

    private static readonly uint[] Crc = MakeCrc();

    private static uint[] MakeCrc()
    {
        var table = new uint[256];
        for (uint i = 0; i < 256; i++)
        {
            var c = i;
            for (var k = 0; k < 8; k++) c = (c & 1) != 0 ? 0xEDB88320 ^ (c >> 1) : c >> 1;
            table[i] = c;
        }
        return table;
    }

    private static void Number(byte[] to, int at, uint n) => (to[at], to[at + 1], to[at + 2], to[at + 3]) = ((byte)(n >> 24), (byte)(n >> 16), (byte)(n >> 8), (byte)n);
}
