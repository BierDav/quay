using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using Quay.FakeServer;
using Quay.FakeSync;

// QuayTestServer <folder> [many]: runs until its folder has a file "stop"; "many" has a Home full of titles with pictures. In the folder it writes
//   address.txt        its HTTPS address
//   certificates/      the authority that signed its certificate
//   polls.txt          how often an app has asked whether its code was approved
//   pairing.txt        what the app sent when it last asked for a code
//   uploads.txt        what the app's sync uploaded
//   refused.txt        how many uploads it refused
//   streams.txt        how many sync streams are open
//   sentry.txt         what the app reported to the server's Sentry: a line each, after a line for what was wrong with one
//   replays/           the pictures of the replays that the app sent there, and
//   replays.txt        for each of them when it was taken, in ms since 1970, its replay and its file
// and it takes from answers.txt, line by line as they come, what the next such question gets (FakeQuay.AnswerNextPoll), or
// "library": from then on the sync service has a film and a series; "overview": the film has another text; "refuse" and "accept": what it does with uploads.
var folder = Path.GetFullPath(args[0]);
Directory.CreateDirectory(Path.Combine(folder, "certificates"));
using var quay = new FakeQuay(Path.Combine(AppContext.BaseDirectory, "responses"), Path.Combine(folder, "requests.jsonl")) { OtherPolls = "pending" };
using var sync = new FakeSync();
quay.Sync = sync;
using var sentry = new FakeSentry(0);
quay.SentryDsn = sentry.Dsn;

using var authorityKey = ECDsa.Create(ECCurve.NamedCurves.nistP256);
var authorityRequest = new CertificateRequest("CN=Quay test authority", authorityKey, HashAlgorithmName.SHA256);
authorityRequest.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, false, 0, true));
var now = DateTimeOffset.UtcNow;
using var authority = authorityRequest.CreateSelfSigned(now.AddDays(-1), now.AddDays(2));
using var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
var request = new CertificateRequest("CN=127.0.0.1", key, HashAlgorithmName.SHA256);
var names = new SubjectAlternativeNameBuilder();
names.AddIpAddress(IPAddress.Loopback);
names.AddDnsName("image.tmdb.org");
request.CertificateExtensions.Add(names.Build());
using var signed = request.Create(authority, now.AddDays(-1), now.AddDays(1), [1, 2, 3]);
using var certificate = signed.CopyWithPrivateKey(key);
File.WriteAllText(Path.Combine(folder, "certificates", "authority.pem"), authority.ExportCertificatePem());

quay.SyncAddress = WithTls(sync.Url);
File.WriteAllText(Path.Combine(folder, "address.txt"), WithTls(quay.Url));

if (args.Contains("many"))
{
    quay.HomeRows = 10;
    quay.Picture = Poster(342, 513);
    // The app takes its pictures from TMDB: the test runs in a network of its own, where that name is this server.
    WithTls(quay.Url, 443);
}

int answered = 0, polls = -1, uploads = -1, refused = -1, streams = -1, reports = -1, written = 0;
var replays = Directory.CreateDirectory(Path.Combine(folder, "replays")).FullName;
var answers = Path.Combine(folder, "answers.txt");
while (!File.Exists(Path.Combine(folder, "stop")))
{
    // Only whole lines.
    var lines = File.Exists(answers) ? File.ReadAllText(answers).Split('\n')[..^1] : [];
    foreach (var answer in lines.Skip(answered))
    {
        if (answer == "library") TestLibrary.Fill(sync, artwork: false);
        else if (answer == "many")
        {
            TestLibrary.Fill(sync, artwork: false);
            TestLibrary.FillMany(sync, 60);
        }
        else if (answer == "overview") TestLibrary.ChangeOverview(sync);
        else if (answer is "refuse" or "accept") quay.RefusesUploads = answer == "refuse";
        else quay.AnswerNextPoll(answer);
    }
    answered = lines.Length;
    if (polls != quay.RequestCount("pollPairing"))
    {
        polls = quay.RequestCount("pollPairing");
        Write("pairing.txt", quay.Last("startPairing", "body", ""));
        Write("polls.txt", $"{polls}");
    }
    if (uploads != quay.RequestCount("uploadSyncTransaction"))
    {
        uploads = quay.RequestCount("uploadSyncTransaction");
        Write("uploads.txt", quay.Bodies("uploadSyncTransaction"));
    }
    if (refused != quay.RequestCount("refusedUpload")) Write("refused.txt", $"{refused = quay.RequestCount("refusedUpload")}");
    if (streams != sync.OpenStreams) Write("streams.txt", $"{streams = sync.OpenStreams}");
    if (reports != sentry.Requests)
    {
        reports = sentry.Requests;
        var pictures = sentry.Pictures();
        var files = pictures.Select((p, i) => Path.Combine(replays, $"{i:000}.webp")).ToArray();
        for (; written < files.Length; written++) File.WriteAllBytes(files[written], pictures[written].Webp);
        Write("replays.txt", string.Concat(pictures.Zip(files, (p, file) => $"{p.Time} {p.Replay} {file}\n")));
        Write("sentry.txt", $"{sentry.Problem}\n{sentry.Reports}");
    }
    await Task.Delay(50);
}

// At once, so that the test never reads half of it.
void Write(string file, string text)
{
    File.WriteAllText(Path.Combine(folder, "new"), text);
    File.Move(Path.Combine(folder, "new"), Path.Combine(folder, file), true);
}

// HttpListener has no TLS on Linux.
string WithTls(string address, int port = 0)
{
    var listener = new TcpListener(IPAddress.Loopback, port);
    listener.Start();
    _ = Task.Run(async () =>
    {
        while (true)
        {
            var client = await listener.AcceptTcpClientAsync();
            _ = Task.Run(() => Relay(client, new Uri(address).Port));
        }
    });
    return $"https://127.0.0.1:{((IPEndPoint)listener.LocalEndpoint).Port}";
}

async Task Relay(TcpClient client, int port)
{
    using (client)
    {
        try
        {
            using var tls = new SslStream(client.GetStream());
            await tls.AuthenticateAsServerAsync(certificate);
            using var plain = new TcpClient();
            await plain.ConnectAsync(IPAddress.Loopback, port);
            await Task.WhenAny(tls.CopyToAsync(plain.GetStream()), plain.GetStream().CopyToAsync(tls));
        }
        // An app that doesn't trust the certificate, or closes.
        catch (Exception e) when (e is IOException or System.Security.Authentication.AuthenticationException or SocketException) { }
    }
}

// A PNG as large as a poster comes, with enough in it that it doesn't decode faster than a photo.
static byte[] Poster(int width, int height)
{
    var rows = new byte[(width * 3 + 1) * height];
    var random = new Random(1);
    for (int y = 0, at = 0; y < height; y++)
    {
        rows[at++] = 0;
        for (var x = 0; x < width; x++, at += 3)
            (rows[at], rows[at + 1], rows[at + 2]) = ((byte)(x * 200 / width + random.Next(8)), (byte)(y * 200 / height + random.Next(8)), (byte)(120 + random.Next(8)));
    }
    using var packed = new MemoryStream();
    using (var zlib = new System.IO.Compression.ZLibStream(packed, System.IO.Compression.CompressionLevel.Fastest, true)) zlib.Write(rows);
    using var png = new MemoryStream();
    png.Write([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]);
    var header = new byte[13];
    System.Buffers.Binary.BinaryPrimitives.WriteInt32BigEndian(header, width);
    System.Buffers.Binary.BinaryPrimitives.WriteInt32BigEndian(header.AsSpan(4), height);
    (header[8], header[9]) = (8, 2);
    Chunk("IHDR", header);
    Chunk("IDAT", packed.ToArray());
    Chunk("IEND", []);
    return png.ToArray();

    void Chunk(string name, byte[] data)
    {
        var all = System.Text.Encoding.ASCII.GetBytes(name).Concat(data).ToArray();
        var number = new byte[4];
        System.Buffers.Binary.BinaryPrimitives.WriteInt32BigEndian(number, data.Length);
        png.Write(number);
        png.Write(all);
        var crc = 0xFFFFFFFF;
        foreach (var b in all)
        {
            crc ^= b;
            for (var k = 0; k < 8; k++) crc = (crc & 1) != 0 ? 0xEDB88320 ^ (crc >> 1) : crc >> 1;
        }
        System.Buffers.Binary.BinaryPrimitives.WriteUInt32BigEndian(number, ~crc);
        png.Write(number);
    }
}
