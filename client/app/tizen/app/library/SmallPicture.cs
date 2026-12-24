namespace Quay.Library;

/// <summary>
/// Gets what is on the screen back from the GPU, about 540 pixels high, without waiting for it. The GPU itself makes the picture smaller
/// (<see cref="Shrink"/>) and copies it into a buffer (<see cref="StartReading"/>). Once it has done that, frames later, the buffer is
/// copied in parts (<see cref="CopyPart"/>). On the GL thread. What it leaves behind of GL's state doesn't matter: neither Skia nor the
/// host relies on any (tvscene.h).
/// </summary>
sealed unsafe class SmallPicture : IDisposable
{
    const int TargetHeight = 540, Parts = 4, BytesPerPixel = 4;
    const uint Framebuffer = 0x8D40, ReadFramebuffer = 0x8CA8, DrawFramebuffer = 0x8CA9, Renderbuffer = 0x8D41, ColorAttachment = 0x8CE0;
    const uint Complete = 0x8CD5, Rgba8 = 0x8058, Rgba = 0x1908, UnsignedByte = 0x1401, ScissorTest = 0x0C11, ColorBufferBit = 0x4000;
    const uint Linear = 0x2601, PixelPackBuffer = 0x88EB, StreamRead = 0x88E1, MapRead = 1, CommandsComplete = 0x9117;
    const uint AlreadySignaled = 0x911A, ConditionSatisfied = 0x911C, WaitFailed = 0x911D;
    static readonly (uint Name, int Value)[] Packing = [(0x0D05, 4), (0x0D02, 0), (0x0D03, 0), (0x0D04, 0)]; // alignment, row length, skipped rows and pixels

    readonly Gl _gl;
    readonly int _fromWidth, _fromHeight;
    readonly uint _framebuffer, _pixels, _buffer;
    IntPtr _fence;
    sbyte[] _to = [];
    int _part;

    public int Width { get; }
    public int Height { get; }
    public int Size => Width * Height * BytesPerPixel;

    public SmallPicture(long getProcAddress, int width, int height)
    {
        _gl = new Gl((IntPtr)getProcAddress);
        (_fromWidth, _fromHeight) = (width, height);
        // By a whole number, so that every pixel of the picture is the middle of as many of the screen's.
        var smaller = Math.Max(1, (int)Math.Round((double)height / TargetHeight));
        (Width, Height) = (width / smaller, height / smaller);

        while (_gl.GetError() is not 0 and not 0x0507) { } // Not this class's. 0x0507: the context is lost.
        uint framebuffer, pixels, buffer;
        _gl.GenFramebuffers(1, &framebuffer);
        _gl.GenRenderbuffers(1, &pixels);
        _gl.GenBuffers(1, &buffer);
        (_framebuffer, _pixels, _buffer) = (framebuffer, pixels, buffer);
        _gl.BindRenderbuffer(Renderbuffer, _pixels);
        _gl.RenderbufferStorage(Renderbuffer, Rgba8, Width, Height);
        _gl.BindFramebuffer(DrawFramebuffer, _framebuffer);
        _gl.FramebufferRenderbuffer(DrawFramebuffer, ColorAttachment, Renderbuffer, _pixels);
        var status = _gl.CheckFramebufferStatus(DrawFramebuffer);
        _gl.BindBuffer(PixelPackBuffer, _buffer);
        _gl.BufferData(PixelPackBuffer, Size, null, StreamRead);
        _gl.BindBuffer(PixelPackBuffer, 0);
        if (status == Complete) Check("making room for a small picture");
        else throw new InvalidOperationException($"GL draws no small picture: 0x{status:x}");
    }

    public bool Fits(int width, int height) => (width, height) == (_fromWidth, _fromHeight);

    /// <summary>Has the GPU copy the frame, upside down as GL counts, so that the first row is the top one.</summary>
    public void Shrink(int framebuffer)
    {
        _gl.BindFramebuffer(ReadFramebuffer, (uint)framebuffer);
        _gl.BindFramebuffer(DrawFramebuffer, _framebuffer);
        _gl.Disable(ScissorTest);
        _gl.BlitFramebuffer(0, 0, _fromWidth, _fromHeight, 0, Height, Width, 0, ColorBufferBit, Linear);
        _gl.BindFramebuffer(Framebuffer, (uint)framebuffer);
    }

    /// <summary>Has the GPU copy the last small picture into the buffer, in place of one that may still be on its way.</summary>
    public void StartReading()
    {
        if (_fence != IntPtr.Zero) _gl.DeleteSync(_fence);
        var before = 0;
        _gl.GetIntegerv(0x8CA6, &before); // the framebuffer the host draws into
        _gl.BindFramebuffer(ReadFramebuffer, _framebuffer);
        _gl.BindBuffer(PixelPackBuffer, _buffer);
        foreach (var (name, value) in Packing) _gl.PixelStorei(name, value);
        _gl.ReadPixels(0, 0, Width, Height, Rgba, UnsignedByte, null);
        _gl.BindBuffer(PixelPackBuffer, 0);
        _gl.BindFramebuffer(ReadFramebuffer, (uint)before);
        _fence = _gl.FenceSync(CommandsComplete, 0);
        _gl.Flush();
        Check("reading a small picture");
    }

    public bool HasArrived()
    {
        if (_fence == IntPtr.Zero) return true;
        var state = _gl.ClientWaitSync(_fence, 0, 0);
        if (state == WaitFailed) throw new InvalidOperationException("GL lost a small picture");
        if (state is not (AlreadySignaled or ConditionSatisfied)) return false;
        _gl.DeleteSync(_fence);
        _fence = IntPtr.Zero;
        return true;
    }

    /// <param name="to">of <see cref="Size"/> bytes</param>
    public void StartCopying(sbyte[] to) => (_to, _part) = (to, 0);

    /// <summary>Copies the next part, and returns whether it was the last.</summary>
    public bool CopyPart()
    {
        int from = Height * _part / Parts * Width * BytesPerPixel, end = Height * ++_part / Parts * Width * BytesPerPixel;
        _gl.BindBuffer(PixelPackBuffer, _buffer);
        var source = _gl.MapBufferRange(PixelPackBuffer, from, end - from, MapRead);
        if (source == null) throw new InvalidOperationException("GL shows no small picture");
        new ReadOnlySpan<sbyte>(source, end - from).CopyTo(_to.AsSpan(from));
        _gl.UnmapBuffer(PixelPackBuffer);
        _gl.BindBuffer(PixelPackBuffer, 0);
        if (_part < Parts) return false;
        _to = [];
        return true;
    }

    void Check(string what)
    {
        var error = _gl.GetError();
        if (error != 0) throw new InvalidOperationException($"GL error 0x{error:x} {what}");
    }

    public void Dispose()
    {
        uint framebuffer = _framebuffer, pixels = _pixels, buffer = _buffer;
        if (_fence != IntPtr.Zero) _gl.DeleteSync(_fence);
        _fence = IntPtr.Zero;
        _gl.DeleteFramebuffers(1, &framebuffer);
        _gl.DeleteRenderbuffers(1, &pixels);
        _gl.DeleteBuffers(1, &buffer);
    }

    /// <summary>GLES 3's functions, which the host finds.</summary>
    sealed class Gl
    {
        public readonly delegate* unmanaged[Cdecl]<uint> GetError;
        public readonly delegate* unmanaged[Cdecl]<uint, int*, void> GetIntegerv;
        public readonly delegate* unmanaged[Cdecl]<int, uint*, void> GenFramebuffers, GenRenderbuffers, GenBuffers, DeleteFramebuffers, DeleteRenderbuffers, DeleteBuffers;
        public readonly delegate* unmanaged[Cdecl]<uint, uint, void> BindFramebuffer, BindRenderbuffer, BindBuffer;
        public readonly delegate* unmanaged[Cdecl]<uint, uint, int, int, void> RenderbufferStorage;
        public readonly delegate* unmanaged[Cdecl]<uint, uint, uint, uint, void> FramebufferRenderbuffer;
        public readonly delegate* unmanaged[Cdecl]<uint, uint> CheckFramebufferStatus;
        public readonly delegate* unmanaged[Cdecl]<int, int, int, int, int, int, int, int, uint, uint, void> BlitFramebuffer;
        public readonly delegate* unmanaged[Cdecl]<uint, void> Disable;
        public readonly delegate* unmanaged[Cdecl]<uint, nint, void*, uint, void> BufferData;
        public readonly delegate* unmanaged[Cdecl]<uint, int, void> PixelStorei;
        public readonly delegate* unmanaged[Cdecl]<int, int, int, int, uint, uint, void*, void> ReadPixels;
        public readonly delegate* unmanaged[Cdecl]<uint, uint, IntPtr> FenceSync;
        public readonly delegate* unmanaged[Cdecl]<IntPtr, uint, ulong, uint> ClientWaitSync;
        public readonly delegate* unmanaged[Cdecl]<IntPtr, void> DeleteSync;
        public readonly delegate* unmanaged[Cdecl]<uint, nint, nint, uint, void*> MapBufferRange;
        public readonly delegate* unmanaged[Cdecl]<uint, byte> UnmapBuffer;
        public readonly delegate* unmanaged[Cdecl]<void> Flush;

        public Gl(IntPtr getProcAddress)
        {
            void* Find(string name)
            {
                fixed (byte* n = System.Text.Encoding.ASCII.GetBytes(name + "\0"))
                {
                    var f = ((delegate* unmanaged[Cdecl]<byte*, void*>)getProcAddress)(n);
                    return f != null ? f : throw new InvalidOperationException("GL has no " + name);
                }
            }
            GetError = (delegate* unmanaged[Cdecl]<uint>)Find("glGetError");
            GetIntegerv = (delegate* unmanaged[Cdecl]<uint, int*, void>)Find("glGetIntegerv");
            GenFramebuffers = (delegate* unmanaged[Cdecl]<int, uint*, void>)Find("glGenFramebuffers");
            GenRenderbuffers = (delegate* unmanaged[Cdecl]<int, uint*, void>)Find("glGenRenderbuffers");
            GenBuffers = (delegate* unmanaged[Cdecl]<int, uint*, void>)Find("glGenBuffers");
            DeleteFramebuffers = (delegate* unmanaged[Cdecl]<int, uint*, void>)Find("glDeleteFramebuffers");
            DeleteRenderbuffers = (delegate* unmanaged[Cdecl]<int, uint*, void>)Find("glDeleteRenderbuffers");
            DeleteBuffers = (delegate* unmanaged[Cdecl]<int, uint*, void>)Find("glDeleteBuffers");
            BindFramebuffer = (delegate* unmanaged[Cdecl]<uint, uint, void>)Find("glBindFramebuffer");
            BindRenderbuffer = (delegate* unmanaged[Cdecl]<uint, uint, void>)Find("glBindRenderbuffer");
            BindBuffer = (delegate* unmanaged[Cdecl]<uint, uint, void>)Find("glBindBuffer");
            RenderbufferStorage = (delegate* unmanaged[Cdecl]<uint, uint, int, int, void>)Find("glRenderbufferStorage");
            FramebufferRenderbuffer = (delegate* unmanaged[Cdecl]<uint, uint, uint, uint, void>)Find("glFramebufferRenderbuffer");
            CheckFramebufferStatus = (delegate* unmanaged[Cdecl]<uint, uint>)Find("glCheckFramebufferStatus");
            BlitFramebuffer = (delegate* unmanaged[Cdecl]<int, int, int, int, int, int, int, int, uint, uint, void>)Find("glBlitFramebuffer");
            Disable = (delegate* unmanaged[Cdecl]<uint, void>)Find("glDisable");
            BufferData = (delegate* unmanaged[Cdecl]<uint, nint, void*, uint, void>)Find("glBufferData");
            PixelStorei = (delegate* unmanaged[Cdecl]<uint, int, void>)Find("glPixelStorei");
            ReadPixels = (delegate* unmanaged[Cdecl]<int, int, int, int, uint, uint, void*, void>)Find("glReadPixels");
            FenceSync = (delegate* unmanaged[Cdecl]<uint, uint, IntPtr>)Find("glFenceSync");
            ClientWaitSync = (delegate* unmanaged[Cdecl]<IntPtr, uint, ulong, uint>)Find("glClientWaitSync");
            DeleteSync = (delegate* unmanaged[Cdecl]<IntPtr, void>)Find("glDeleteSync");
            MapBufferRange = (delegate* unmanaged[Cdecl]<uint, nint, nint, uint, void*>)Find("glMapBufferRange");
            UnmapBuffer = (delegate* unmanaged[Cdecl]<uint, byte>)Find("glUnmapBuffer");
            Flush = (delegate* unmanaged[Cdecl]<void>)Find("glFlush");
        }
    }
}
