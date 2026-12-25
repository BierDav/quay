using System.Collections;
using System.Reflection;

namespace Quay.FakeServer;

/// <summary>Who waits for Compose's next frame: read out of its frame clocks, so that a test can say why frames go on. Not ahead of time.</summary>
public static class Awaiters
{
    const BindingFlags All = BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.DeclaredOnly;

    /// <param name="host">the ClrComposeHost</param>
    public static string[] Of(object host)
    {
        var found = new List<string>();
        foreach (var clock in Find(host, "BroadcastFrameClock", 7))
        foreach (var awaiter in Find(clock, "FrameAwaiter", 7))
            found.Add(Who(awaiter));
        return found.Distinct().OrderBy(x => x).ToArray();
    }

    /// <summary>The objects of that type, not beyond each other.</summary>
    static IEnumerable<object> Find(object from, string type, int depth)
    {
        var seen = new HashSet<object>(ReferenceEqualityComparer.Instance) { from };
        var next = new List<object> { from };
        for (var i = 0; i < depth && next.Count > 0; i++)
        {
            var now = next;
            next = [];
            foreach (var parent in now)
            foreach (var child in Children(parent))
            {
                if (!seen.Add(child)) continue;
                if (child.GetType().Name.Contains(type)) yield return child;
                else next.Add(child);
            }
        }
    }

    static IEnumerable<object> Children(object of)
    {
        if (of is string || of.GetType().IsPrimitive) yield break;
        if (of is Array array)
        {
            foreach (var item in array) if (item is { } i && !i.GetType().IsPrimitive) yield return i;
            yield break;
        }
        // Down into the composition and its nodes there is no clock.
        var name = of.GetType().FullName ?? "";
        if (name.Contains("LayoutNode") || name.Contains("Composition") && !name.Contains("Recomposer") || name.StartsWith("System.Threading") || name.StartsWith("System.Reflection")) yield break;
        for (var t = of.GetType(); t != null && t != typeof(object); t = t.BaseType)
        foreach (var field in t.GetFields(All))
        {
            if (field.FieldType.IsPrimitive || field.FieldType.IsPointer) continue;
            object? value;
            try { value = field.GetValue(of); }
            catch { continue; }
            if (value != null) yield return value;
        }
    }

    /// <summary>The coroutine that waits and those that wait for it, down to Quay's own.</summary>
    static string Who(object awaiter)
    {
        var names = new List<string>();
        var seen = new HashSet<object>(ReferenceEqualityComparer.Instance);
        var at = Children(awaiter).FirstOrDefault(c => Has(c, "ontinuation"));
        while (at != null && seen.Add(at) && names.Count < 40)
        {
            names.Add((at.GetType().FullName ?? "?").Split('[')[0]);
            at = Next(at);
        }
        var said = names.Where(n => !n.StartsWith("kotlinx.coroutines") && !n.StartsWith("kotlin.")).Select(Short).ToList();
        return said.Count == 0 ? string.Join(" < ", names.Select(Short)) : string.Join(" < ", said);
    }

    static bool Has(object of, string name)
    {
        for (var t = of.GetType(); t != null; t = t.BaseType) if (t.Name.Contains(name)) return true;
        return of.GetType().GetInterfaces().Any(i => i.Name.Contains(name));
    }

    static object? Next(object of)
    {
        for (var t = of.GetType(); t != null && t != typeof(object); t = t.BaseType)
        foreach (var field in t.GetFields(All))
            if ((field.Name.Contains("ompletion") || field.Name.Contains("uCont") || field.Name.Contains("delegate") || field.Name.Contains("ontinuation")) && field.GetValue(of) is { } value && Has(value, "ontinuation"))
                return value;
        return null;
    }

    static string Short(string name) => name.Split('.')[^1];
}
