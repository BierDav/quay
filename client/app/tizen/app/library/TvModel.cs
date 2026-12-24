using System.Runtime.InteropServices;

namespace Quay.Library;

/// <summary>The TV's model, from Tizen's own library: the host passes on only what the owner calls the TV.</summary>
static unsafe class TvModel
{
    /// <summary>Null if the TV doesn't say, or this is none. Not through DllImport, whose error would be logged as one.</summary>
    public static string? Read()
    {
        if (!NativeLibrary.TryLoad("libcapi-system-info.so.0", out var library)) return null;
        if (!NativeLibrary.TryGetExport(library, "system_info_get_platform_string", out var function)) return null;
        byte* value = null;
        fixed (byte* key = "http://tizen.org/system/model_name"u8)
            if (((delegate* unmanaged[Cdecl]<byte*, byte**, int>)function)(key, &value) != 0 || value == null) return null;
        var model = Marshal.PtrToStringUTF8((IntPtr)value)?.Trim();
        NativeMemory.Free(value);
        return string.IsNullOrEmpty(model) ? null : model;
    }
}
