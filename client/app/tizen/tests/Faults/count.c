// libcount.so, for the tests under QEMU, which preloads it (qemu-count.sh): counts the memory faults of a program and writes down the
// first ones, before .NET makes exceptions out of them. On a TV it can't, and each would end the app (docs/tizen-dotnet.md).
// Kotlin's !! and its checks of parameters throw without a fault.
#include "../../app/host/TestPort/native/crash.c"

typedef struct { word handler, flags, restorer, mask[2]; } kernel_action;
extern int __sigaction(int signal, const struct action *new, struct action *old);
static struct action behind[65];
static int faults;

static void fault(int signal, void *info, void *context) {
    int mine = __atomic_add_fetch(&faults, 1, __ATOMIC_SEQ_CST);
    if (mine <= 4) {
        const word time[2] = {0, 10000000};
        for (int i = 0; __atomic_load_n(&written, __ATOMIC_SEQ_CST) < mine - 1 && i < 200; i++) call(SLEEP, (int)time, 0, 0, 0);
        report(signal, info, context);
        __atomic_add_fetch(&written, 1, __ATOMIC_SEQ_CST);
    }
    struct action *old = &behind[signal];
    if (old->to.number > 1 && (old->flags & 4 /* SA_SIGINFO */)) old->to.full(signal, info, context);
    else if (old->to.number > 1) old->to.simple(signal);
    else {
        kernel_action none = {old->to.number, 0, 0, {0, 0}}; // it happens again, without this handler
        call(SIGNAL_ACTION, signal, (int)&none, 0, 8);
    }
}

// In front of the C library's. Whoever wants these signals gets them after the counter.
__attribute__((visibility("default"))) int sigaction(int signal, const struct action *new, struct action *old) {
    if (signal != 7 /* BUS */ && signal != 11 /* SEGV */) return __sigaction(signal, new, old);
    struct action was = behind[signal];
    if (new) {
        behind[signal] = *new;
        kernel_action mine = {(word)fault, 4 | (new->flags & 0x08000000 /* SA_ONSTACK */), 0, {0, 0}};
        call(SIGNAL_ACTION, signal, (int)&mine, 0, 8);
    }
    if (old) *old = was;
    return 0;
}

// Only if the counter was in place until the end. qemu-count.sh wants this line.
__attribute__((destructor)) static void end(void) {
    kernel_action now = {0};
    call(SIGNAL_ACTION, 11, 0, (int)&now, 8);
    if (now.handler != (word)fault) { print("\nfaults not counted: another handler\n"); return; }
    char text[] = "0000000000\n", *start = text + 9;
    int n = __atomic_load_n(&faults, __ATOMIC_SEQ_CST);
    for (*start = '0' + n % 10; n /= 10;) *--start = '0' + n % 10;
    print("\nfaults counted: ");
    print(start);
}
