using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;

/// <summary>Each part returns how many of its faults became the exception they should, or the process ends.</summary>
internal static class Faults
{
    private interface IThing { int Get(); }
    private sealed class Thing : IThing
    {
        public int Value;
        public object? Reference;
        public int Get() => Value;
    }
    private sealed class Other : IThing { public int Get() => 2; }

    [MethodImpl(MethodImplOptions.NoInlining)] private static Thing? None(int i) => i < 0 ? new Thing() : null;
    [MethodImpl(MethodImplOptions.NoInlining)] private static IThing? NoThing(int i) => i < -1 ? new Other() : None(i);

    /// <param name="part">1 to 4: a null field, call through an interface, store of a reference, on the calling thread. 11 to 13: on a
    /// worker of the thread pool. 20: garbage collections, which interrupt threads with a signal, while workers
    /// run and one of them faults; 21: none faults. 30: only the work,
    /// on the calling thread; 31: only garbage collections, on the calling thread.</param>
    [UnmanagedCallersOnly(EntryPoint = "faults_run", CallConvs = [typeof(CallConvCdecl)])]
    public static int Run(int part, int times)
    {
        try
        {
            if (part < 10) return Many(part, times);
            if (part < 20) return Task.Run(() => Many(part - 10, times)).Result;
            if (part == 30) return Work(times) == 0 ? -1 : times;
            if (part == 31)
            {
                for (var i = 0; i < times; i++) GC.Collect();
                return times;
            }
            var stop = false;
            var collector = Task.Factory.StartNew(() =>
            {
                while (!Volatile.Read(ref stop)) { GC.Collect(); Thread.Sleep(1); }
            }, TaskCreationOptions.LongRunning);
            var workers = Enumerable.Range(0, 4).Select(w => Task.Run(() => w == 0 && part == 20 ? Many(1, times) : Work(times))).ToArray();
            Task.WaitAll(workers);
            Volatile.Write(ref stop, true);
            collector.Wait();
            return part == 20 ? workers[0].Result : times;
        }
        catch (Exception e)
        {
            Console.Error.WriteLine($"faults: {e}");
            return -1;
        }
    }

    private static int Many(int part, int times)
    {
        var caught = 0;
        for (var i = 0; i < times; i++)
        {
            try
            {
                if (part == 1) caught -= None(i)!.Value;
                else if (part == 2) caught -= NoThing(i)!.Get();
                else None(i)!.Reference = new Thing();
            }
            catch (NullReferenceException) { caught++; }
        }
        return caught;
    }

    private static int Work(int times)
    {
        var sum = 0;
        for (var i = 0; i < times; i++)
        {
            var things = new Thing[50];
            for (var k = 0; k < things.Length; k++) things[k] = new Thing { Value = k, Reference = things };
            foreach (var thing in things) sum += thing.Get();
        }
        return sum;
    }
}
