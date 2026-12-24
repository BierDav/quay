import java.util.*;
import org.junit.runner.*;
import org.junit.runner.notification.Failure;

/** Loop <class> <times> <seconds until it counts as hanging> <part of a test's name>... */
public class Loop {
    static volatile long started = 0; static volatile String now = "";
    static Object get(Object o, String f) throws Exception {
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) for (var x : c.getDeclaredFields())
            if (x.getName().equals(f)) { x.setAccessible(true); return x.get(o); }
        return null;
    }
    static Object call(Object o, String m) throws Exception {
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) for (var x : c.getDeclaredMethods())
            if (x.getName().equals(m) && x.getParameterCount() == 0) { x.setAccessible(true); return x.invoke(o); }
        return "?";
    }
    /** Finds the frame awaiters under o, whatever holds them. */
    static void awaiters(Object o, int depth, Set<Object> seen, List<Object> out) throws Exception {
        if (o == null || depth > 6 || !seen.add(o)) return;
        if (o.getClass().getName().endsWith("$FrameAwaiter")) { out.add(o); return; }
        if (o instanceof Object[] a) { for (Object x : a) awaiters(x, depth + 1, seen, out); return; }
        String n = o.getClass().getName();
        if (o instanceof Collection<?> k) { for (Object x : k.toArray()) awaiters(x, depth + 1, seen, out); return; }
        if (!n.startsWith("androidx.compose.runtime.internal") && !n.startsWith("androidx.collection") && !n.startsWith("java.util.concurrent.atomic")) return;
        for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) for (var f : c.getDeclaredFields()) {
            if (f.getType().isPrimitive() || java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
            try { f.setAccessible(true); awaiters(f.get(o), depth + 1, seen, out); } catch (RuntimeException e) { }
        }
    }
    static String who(Object awaiter) throws Exception {
        StringBuilder b = new StringBuilder();
        Object k = get(awaiter, "continuation"); if (k == null) return "(resumed)";
        k = get(k, "delegate"); if (k != null && get(k, "continuation") != null) k = get(k, "continuation");
        for (int i = 0; k != null && i < 14; i++) {
            Object at = call(k, "getStackTraceElement");
            b.append("\n        ").append(at == null || "?".equals(at) ? k.getClass().getName() : at.toString());
            k = get(k, "completion");
        }
        return b.toString();
    }
    static void probe() throws Exception {
        Object test = System.getProperties().get("quay.test"); Object fr = get(test, "frameRecomposer"); Object rc = get(fr, "recomposer"); Object q = get(get(fr, "frameClock"), "queue"); Object inner = get(get(rc, "broadcastFrameClock"), "queue"); System.out.println("PROBE inner clock " + inner);
        Map<String, Integer> why = new TreeMap<>(), who = new HashMap<>();
        Object clock = call(test, "getMainClock"); Object t0 = call(clock, "getCurrentTime"); long r0 = System.currentTimeMillis();
        for (int i = 0; i < 3000; i++) {
            try {
                String s = "recomposer=" + call(rc, "getHasPendingWork") + " trampoline=" + call(get(fr, "trampolineDispatcher"), "hasImmediateTasks") + " frames=" + call(get(fr, "frameDispatcher"), "hasImmediateTasks") + " awaiters=" + call(get(fr, "frameClock"), "getHasAwaiters") + " layout=" + call(get(test, "scene"), "getHasPendingMeasureOrLayout");
                why.merge(s, 1, Integer::sum);
                List<Object> l = new ArrayList<>(); awaiters(q, 0, Collections.newSetFromMap(new IdentityHashMap<>()), l); awaiters(inner, 0, Collections.newSetFromMap(new IdentityHashMap<>()), l);
                for (Object x : l) who.merge(who(x), 1, Integer::sum);
            } catch (Exception e) { why.merge("race " + e, 1, Integer::sum); }
            Thread.sleep(1);
        }
        System.out.println("PROBE clock " + t0 + " -> " + call(clock, "getCurrentTime") + " in " + (System.currentTimeMillis() - r0) + " ms");
        why.forEach((x, n) -> System.out.println("PROBE " + n + "x " + x));
        who.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(12).forEach(e -> System.out.println("AWAITER " + e.getValue() + "x " + e.getKey()));
        for (String f : List.of("compositionInvalidations", "snapshotInvalidations", "compositionsAwaitingApply", "failedCompositions")) { Object v = get(rc, f); System.out.println("PROBE " + f + " " + (v == null ? null : v.getClass().getSimpleName() + " " + (v.toString().length() > 600 ? v.toString().substring(0, 600) : v))); }
    }

    public static void main(String[] a) throws Exception {
        Class<?> c = Class.forName(a[0]); int times = Integer.parseInt(a[1]); long limit = Long.parseLong(a[2]) * 1000;
        List<String> names = new ArrayList<>();
        for (var m : c.getMethods()) for (int i = 3; i < a.length; i++)
            if (m.isAnnotationPresent(org.junit.Test.class) && m.getName().contains(a[i])) names.add(m.getName());
        Collections.sort(names);
        Thread w = new Thread(() -> {
            try {
                while (true) {
                    Thread.sleep(500);
                    long s = started;
                    if (s != 0 && System.currentTimeMillis() - s > limit) {
                        System.out.println("HANG " + now); System.out.println("STEPS " + System.getProperties().get("quay.step"));
                        try { probe(); } catch (Throwable t) { t.printStackTrace(System.out); }
                        for (int i = 0; i < 4; i++) {
                            System.out.println("---- dump " + i + " after " + (System.currentTimeMillis() - s) + " ms");
                            for (var e : Thread.getAllStackTraces().entrySet()) {
                                if (e.getValue().length == 0 || e.getKey() == Thread.currentThread()) continue;
                                System.out.println("\"" + e.getKey().getName() + "\" " + e.getKey().getState());
                                for (var f : e.getValue()) System.out.println("    at " + f);
                            }
                            Thread.sleep(700);
                        }
                        System.out.flush(); Runtime.getRuntime().halt(3);
                    }
                }
            } catch (InterruptedException e) { }
        });
        w.setDaemon(true); w.start();
        for (String b : System.getProperty("before", "").split(",")) if (!b.isEmpty()) {
            long t = System.currentTimeMillis(); Result r = new JUnitCore().run(Class.forName(b));
            System.out.println("BEFORE " + b + " " + r.getRunCount() + " tests, " + r.getFailureCount() + " failed, " + (System.currentTimeMillis() - t) + " ms"); System.out.flush();
        }
        Runtime rt = Runtime.getRuntime(); System.out.println("HEAP used " + (rt.totalMemory() - rt.freeMemory()) / 1048576 + " of " + rt.maxMemory() / 1048576 + " MB, threads " + Thread.activeCount());
        int bad = 0; List<Long> ms = new ArrayList<>();
        for (int n = 0; n < times; n++) for (String name : names) {
            now = name; started = System.currentTimeMillis();
            Result r = new JUnitCore().run(Request.method(c, name));
            long took = System.currentTimeMillis() - started; started = 0; ms.add(took); System.out.println("STEPS " + System.getProperties().get("quay.step")); System.out.println("RUN " + n + " " + name.replace(" ", "_") + " " + took); System.out.flush();
            for (Failure f : r.getFailures()) { bad++; System.out.println("FAIL " + name + " after " + took + " ms: " + f.getMessage() + "\n" + f.getTrace().lines().limit(25).reduce("", (x, y) -> x + "\n  " + y)); }
        }
        Collections.sort(ms);
        System.out.println("DONE " + ms.size() + " runs, " + bad + " failed, ms: min " + ms.get(0) + " median " + ms.get(ms.size() / 2) + " max " + ms.get(ms.size() - 1));
        System.exit(0);
    }
}
