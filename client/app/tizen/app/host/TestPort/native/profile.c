// Part of libtestport.so: where a thread's processor time goes. Each time the thread has used some more of it, the kernel sends it a
// signal, and this writes down where it was and what its stack began with. app/trace/profile.py turns that into names.
// Nothing of C's library but sigaction, and no headers: see crash.c.
typedef unsigned int word;
struct action { void (*to)(int, void *, void *); word mask[32]; int flags; void (*restorer)(void); };
extern int sigaction(int signal, const struct action *new, struct action *old);

static inline int call(int number, int a, int b, int c, int d) {
    register int r7 __asm__("r7") = number;
    register int r0 __asm__("r0") = a;
    register int r1 __asm__("r1") = b;
    register int r2 __asm__("r2") = c;
    register int r3 __asm__("r3") = d;
    __asm__ volatile("svc 0" : "+r"(r0) : "r"(r7), "r"(r1), "r"(r2), "r"(r3) : "memory");
    return r0;
}
enum { GETTID = 224, TIMER_CREATE = 257, TIMER_SETTIME = 258, TIMER_DELETE = 261 };
enum { SIGNAL = 27 /* PROF */, THREAD_CPU_TIME = 3, TO_THREAD = 4, SP = 21, LR = 22, PC = 23 };
enum { WORDS = 128, SAMPLES = 10000 };

static word samples[SAMPLES][WORDS];
static int count, timer = -1;

static void sample(int signal, void *info, void *context) {
    int at = __atomic_fetch_add(&count, 1, __ATOMIC_RELAXED);
    if (at >= SAMPLES) return;
    const word *c = context, *stack = (const word *)c[SP];
    word *to = samples[at];
    to[0] = c[PC];
    to[1] = c[LR];
    for (int i = 2; i < WORDS; i++) to[i] = stack[i - 2];
}

// For the thread that calls it. 0 or what the kernel said.
__attribute__((visibility("default"))) int testport_profile_start(int microseconds) {
    if (timer >= 0) return 0;
    struct action mine = {.to = sample, .flags = 4 | 0x10000000 /* SA_SIGINFO, SA_RESTART */};
    if (sigaction(SIGNAL, &mine, 0)) return -1;
    count = 0;
    int event[16] = {0, SIGNAL, TO_THREAD, call(GETTID, 0, 0, 0, 0)}, made;
    int result = call(TIMER_CREATE, THREAD_CPU_TIME, (int)event, (int)&made, 0);
    if (result) return result;
    timer = made;
    const int time[4] = {0, microseconds * 1000, 0, microseconds * 1000}; // each, first: seconds and nanoseconds
    return call(TIMER_SETTIME, timer, 0, (int)time, 0);
}

__attribute__((visibility("default"))) void testport_profile_stop(void) {
    if (timer < 0) return;
    call(TIMER_DELETE, timer, 0, 0, 0);
    timer = -1;
}

// How many words there are: samples of WORDS each.
__attribute__((visibility("default"))) int testport_profile_read(const word **to) {
    *to = &samples[0][0];
    return (count < SAMPLES ? count : SAMPLES) * WORDS;
}
