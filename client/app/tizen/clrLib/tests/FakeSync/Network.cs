using System.Net;
using System.Net.Http;
using System.Net.Sockets;

namespace Quay.FakeSync;

/// <summary>
/// The way to the service, which can fail as a real network does: HttpListener itself can only answer properly. It listens on
/// loopback and passes on what comes.
/// </summary>
public sealed class Network : IDisposable
{
    // Left alone, Linux lets a connection hold up to 32 MB that nobody has read, which would hide who stopped reading.
    const int BufferSize = 64 * 1024;

    readonly object gate = new();
    readonly HashSet<Socket> sockets = [];
    readonly IPEndPoint service;
    TcpListener listener;
    int port;
    volatile bool silent;

    public Network(int servicePort)
    {
        service = new IPEndPoint(IPAddress.Loopback, servicePort);
        Up();
    }

    public int Port => port;

    /// <summary>Connections stay open, but nothing arrives any more, as when the TV slept or a router was turned off.</summary>
    public bool Silent { get => silent; set => silent = value; }

    public void Up()
    {
        lock (gate)
        {
            if (listener != null) return;
            listener = new TcpListener(IPAddress.Loopback, port);
            listener.Start();
            port = ((IPEndPoint)listener.LocalEndpoint).Port;
            _ = Accept(listener);
        }
    }

    /// <summary>Has a client connect with a small buffer, too: what it doesn't read then soon stops the service.</summary>
    public static void SmallBuffer(SocketsHttpHandler handler) => handler.ConnectCallback = async (context, cancel) =>
    {
        var socket = new Socket(SocketType.Stream, ProtocolType.Tcp) { NoDelay = true, ReceiveBufferSize = BufferSize };
        try { await socket.ConnectAsync(context.DnsEndPoint, cancel); }
        catch (Exception) { socket.Dispose(); throw; }
        return new NetworkStream(socket, ownsSocket: true);
    };

    /// <summary>New connections are refused, and open ones are reset.</summary>
    public void Down()
    {
        lock (gate) { listener?.Stop(); listener = null; }
        Reset();
    }

    /// <summary>Resets the open connections.</summary>
    public void Reset()
    {
        Socket[] open;
        lock (gate) { open = sockets.ToArray(); sockets.Clear(); }
        foreach (var socket in open) Abort(socket);
    }

    static void Abort(Socket socket)
    {
        try { socket.LingerState = new LingerOption(true, 0); } catch (Exception) { } // Already closed.
        socket.Dispose();
    }

    async Task Accept(TcpListener from)
    {
        while (true)
        {
            Socket client;
            try { client = await from.AcceptSocketAsync(); }
            catch (Exception) { return; } // Stopped.
            _ = Task.Run(() => Connect(client));
        }
    }

    async Task Connect(Socket client)
    {
        var server = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
        lock (gate) { sockets.Add(client); sockets.Add(server); }
        try
        {
            client.NoDelay = server.NoDelay = true;
            client.SendBufferSize = server.ReceiveBufferSize = BufferSize;
            await server.ConnectAsync(service);
            await Task.WhenAny(Pass(client, server), Pass(server, client));
        }
        catch (Exception) { } // One side has gone; so does the other.
        finally
        {
            lock (gate) { sockets.Remove(client); sockets.Remove(server); }
            client.Dispose();
            server.Dispose();
        }
    }

    async Task Pass(Socket from, Socket to)
    {
        var buffer = new byte[16384];
        int count;
        while ((count = await from.ReceiveAsync(buffer)) > 0)
        {
            while (silent) await Task.Delay(20);
            await to.SendAsync(buffer.AsMemory(0, count));
        }
    }

    public void Dispose() => Down();
}
