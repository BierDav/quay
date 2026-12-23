using System;
using System.Runtime.CompilerServices;

if (args is ["null-access"])
{
    // A fault on purpose: shows that ../../Faults/qemu-count.sh would find one.
    try { Console.WriteLine(Nothing(args.Length).Length); }
    catch (NullReferenceException) { Console.WriteLine("caught"); }
    return;
}
MissingMembers.Run(() => MainKt.main(args));

[MethodImpl(MethodImplOptions.NoInlining)] static string Nothing(int i) => i > 1 ? "" : null!;
