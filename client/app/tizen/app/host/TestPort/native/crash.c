// libtestport.so, in a test build only: writes down where the process crashed, to its standard error, which the test port keeps in
// its log. Nothing of C's library, which a signal handler may not use, and no headers, so that any clang compiles it (build.sh).
typedef unsigned int word;

static inline int call(int number, int a, int b, int c, int d) {
    register int r7 __asm__("r7") = number;
    register int r0 __asm__("r0") = a;
    register int r1 __asm__("r1") = b;
    register int r2 __asm__("r2") = c;
    register int r3 __asm__("r3") = d;
    __asm__ volatile("svc 0" : "+r"(r0) : "r"(r7), "r"(r1), "r"(r2), "r"(r3) : "memory");
    return r0;
}
enum { READ = 3, WRITE = 4, OPEN = 5, CLOSE = 6, PIPE = 42, SLEEP = 162, SIGNAL_ACTION = 174, GETTID = 224 };

// ucontext_t of 32-bit ARM: flags, link, stack (3), then sigcontext: trap, error, old mask, r0-r10, fp, ip, sp, lr, pc.
enum { FIRST_REGISTER = 8, SP = 13, LR = 14, PC = 15 };
typedef void (*handler)(int, void *, void *);
struct action { union { handler full; void (*simple)(int); word number; } to; word mask[32]; int flags; void (*restorer)(void); };
extern int sigaction(int signal, const struct action *new, struct action *old);

static struct action before[32];
static int crashes, written;

static void print(const char *text) {
    int length = 0;
    while (text[length]) length++;
    call(WRITE, 2, (int)text, length, 0);
}

static void number(const char *name, word n) {
    char text[9];
    for (int i = 7; i >= 0; i--, n >>= 4) text[i] = "0123456789abcdef"[n & 15];
    text[8] = 0;
    print(name);
    print(text);
}

// The stack may end anywhere: a pipe's write says so instead of a second crash.
static int copy(word *to, word from, word size) {
    static int pipe[2];
    if (!pipe[1] && call(PIPE, (int)pipe, 0, 0, 0)) return 0;
    return call(WRITE, pipe[1], from, size, 0) == (int)size && call(READ, pipe[0], (int)to, size, 0) == (int)size;
}

static void report(int signal, const word *info, const word *context) {
    const word *r = context + FIRST_REGISTER;
    print("\n--- crash");
    number(" signal ", signal);
    number(" thread ", call(GETTID, 0, 0, 0, 0));
    number(" address ", info[3]);
    number(" pc ", r[PC]);
    number(" lr ", r[LR]);
    number(" sp ", r[SP]);
    print("\nregisters");
    for (int i = 0; i < 13; i++) number(" ", r[i]);
    // What of these words are return addresses, app/crash.py finds out.
    print("\nstack");
    word words[64];
    for (int block = 0; block < 32 && copy(words, r[SP] + block * sizeof words, sizeof words); block++)
        for (int i = 0; i < 64; i++) number(" ", words[i]);
    print("\nmaps\n");
    int file = call(OPEN, (int)"/proc/self/maps", 0, 0, 0);
    char buffer[1024];
    for (int size; file >= 0 && (size = call(READ, file, (int)buffer, sizeof buffer, 0)) > 0;) call(WRITE, 2, (int)buffer, size, 0);
    call(CLOSE, file, 0, 0, 0);
    print("--- end of crash\n");
}

static void crashed(int signal, void *info, void *context) {
    // .NET itself makes exceptions out of some, so there may be a few harmless ones.
    int mine = __atomic_add_fetch(&crashes, 1, __ATOMIC_SEQ_CST);
    if (mine <= 4) {
        // Several threads can crash at once: one after the other, but none waits for ever.
        const word time[2] = {0, 10000000};
        for (int i = 0; __atomic_load_n(&written, __ATOMIC_SEQ_CST) < mine - 1 && i < 200; i++) call(SLEEP, (int)time, 0, 0, 0);
        report(signal, info, context);
        __atomic_add_fetch(&written, 1, __ATOMIC_SEQ_CST);
    }
    struct action *old = &before[signal];
    if (old->to.number > 1 && (old->flags & 4 /* SA_SIGINFO */)) old->to.full(signal, info, context);
    else if (old->to.number > 1) old->to.simple(signal);
    else sigaction(signal, old, 0); // it happens again, without this handler
}

// On a TV with Tizen 9.0 the kernel ignores a new handler for these signals, except FPE, once .NET has set its own;
// see docs/tizen-dotnet.md. But .NET passes on what it can't explain to the handler that it found. This takes that one's place:
// previous is where .NET keeps it.
__attribute__((visibility("default"))) void testport_after(int signal, struct action *previous) {
    before[signal] = *previous;
    previous->to.full = crashed;
    previous->flags |= 4;
}

// After the TV's .NET and before the library, whose own handler then comes first: only what neither can explain gets here.
__attribute__((visibility("default"))) int testport_watch_crashes(void) {
    static const int signals[] = {4 /* ILL */, 6 /* ABRT */, 7 /* BUS */, 8 /* FPE */, 11 /* SEGV */};
    struct action mine = {.to.full = crashed, .flags = 4 | 0x08000000 /* SA_SIGINFO, SA_ONSTACK */};
    int failed = 0;
    for (unsigned i = 0; i < sizeof signals / sizeof *signals; i++) failed |= sigaction(signals[i], &mine, &before[signals[i]]);
    return failed;
}

// What the kernel has, whatever stands between a program and its C library: handler, flags, restorer, and a mask of 8 bytes.
__attribute__((visibility("default"))) int testport_signal(int signal, const word *new, word *old) {
    return call(SIGNAL_ACTION, signal, (int)new, (int)old, 8);
}

__attribute__((used)) void __aeabi_unwind_cpp_pr0(void) {}
