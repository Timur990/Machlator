#pragma once

#include <atomic>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "../loader/symbol_resolver.hpp"

namespace machlator::darwin {

// libSystem calls that macOS arm64 games beyond Cyberpunk 2077 import, each with the macOS behaviour (Control, 0.1.67
// log 174258; who imports what: docs/control_unresolved_imports.txt). Registered by register_darwin_compat_shims after
// its own set, so these replace the fallbacks there of the same name:
//   named semaphores over a futex; Mach thread suspend / resume / get_state / info by a signal that parks the thread
//   and keeps its registers; get/make/setcontext with the Darwin ucontext layout (libplatform's arm64 code);
//   pthread *_np queries; mach_vm_remap, host_page_size, mlock; POSIX calls whose structures or constants differ
//   (utimes, futimens, setitimer, termios, getifaddrs with sa_len, sendmsg / recvmsg control messages, uname, confstr,
//   struct passwd); regex; clonefile / copyfile; exec of another macOS program (set_exec_handler), posix_spawn as the error macOS
//   gives for a program that cannot run; ncurses' terminal set-up and curl_global_init.
void register_libsystem_ext(loader::SymbolResolver& resolver);

// memset_pattern4 / 8: `len` bytes of the pattern, `period` (4 or 8) bytes long, the last copy cut short. The places need
// no alignment.
inline void fill_pattern(void* dst, const void* pattern, size_t period, size_t len) {
    uint8_t block[16];
    for (size_t i = 0; i < sizeof(block); ++i) block[i] = static_cast<const uint8_t*>(pattern)[i % period];
    auto* d = static_cast<uint8_t*>(dst);
    for (; len >= sizeof(block); len -= sizeof(block), d += sizeof(block)) std::memcpy(d, block, sizeof(block));
    std::memcpy(d, block, len);
}

// The user's language and region as macOS names them, from the phone's locale (MACHLATOR_LOCALE, a BCP 47 tag the
// launcher sets; "en-US" without it): CFLocale / NSLocale answer from it.
struct SystemLocale {
    std::string language;    // "ru"
    std::string country;     // "RU"
    std::string identifier;  // "ru_RU"
    std::string tag;         // "ru-RU" (preferredLanguages)
    std::string currency;    // "RUB"
    std::string currency_symbol;
    std::string decimal_separator;
    std::string grouping_separator;
    bool metric = true;
};
const SystemLocale& system_locale();

// Mach thread suspension, for tests: suspend `tid` (a kernel thread id, which is this runtime's Mach thread port),
// read its ARM_THREAD_STATE64 (68 words) and resume it. KERN_SUCCESS (0) or a Mach error.
int mach_thread_suspend(uint32_t tid);
int mach_thread_resume(uint32_t tid);
int mach_thread_get_state(uint32_t tid, int flavor, uint32_t* state, uint32_t* count);
// thread_set_state (ARM_THREAD_STATE64, ARM_UNIFIED_THREAD_STATE, ARM_NEON_STATE64): a suspended thread takes the state
// when resumed. thread_abort(_safely): a blocking system call of the thread returns EINTR (after the resume if the
// thread is suspended).
int mach_thread_set_state(uint32_t tid, int flavor, const uint32_t* state, uint32_t count);
int mach_thread_abort(uint32_t tid, bool safely);
// The calling thread's count of thread_abort(_safely) calls made on it (null only when the thread table is full). A
// Mach semaphore wait reads it when it starts and returns KERN_ABORTED when it has changed (darwin_threads.cpp): an
// abort made before the wait began is not its own, as on Darwin.
const std::atomic<uint32_t>* thread_abort_counter() noexcept;
// Whether any thread_abort has been made in the process yet. A sleeping waiter then wakes now and then to look at its
// counter: the interrupting signal may come between its last look and its sleep (most games never abort a thread, and
// their waits sleep as before).
bool thread_aborts_made() noexcept;

// The calling thread runs the game on a stack of the runtime's own (the runner's 64 MiB stack for main()): from now
// on pthread_get_stackaddr_np / pthread_get_stacksize_np answer that stack for this thread, not the one the thread
// was created with. A garbage collector that scans "from the stack pointer up to the stack's top" (IL2CPP's Boehm GC
// takes GC_stackbottom from pthread_get_stackaddr_np) would otherwise walk from the game stack into unrelated memory.
// lo = nullptr clears it.
void set_thread_stack_override(void* lo, size_t size);

// exec*(): Android's kernel cannot run a Mach-O file, so the runner starts the new program in this process, in place of
// the calling one. `prepare` gets the program's Android path, its arguments (argv[0] first) and, from execve / execle,
// its environment ("KEY=VALUE"; has_env = false: the current one stays). It answers a Darwin errno, which the caller
// gets, or 0: then `commit` is called with nothing of ours left on the stack to destroy, and does not return.
using ExecPrepareFn = int (*)(const std::string& path, std::vector<std::string> argv, std::vector<std::string> envp,
                              bool has_env);
void set_exec_handler(ExecPrepareFn prepare, void (*commit)());

// posix_spawn and the like, and `open <app>`: another macOS program started beside the calling one.
// - For .app bundles / `open`: the runner hands the request to machlator_relaunch (starts after this game ends).
// - For standalone ARM64 Mach-O helpers (e.g. bin/java): the runner may start a separate Android child process (:probe).
// `spawn` receives Android path, argv (argv[0] first), envp (may be empty), cwd, and the allocated virtual child_pid.
// Returns a Darwin errno or 0.
using SpawnFn = int (*)(const std::string& path, const std::vector<std::string>& argv,
                        const std::vector<std::string>& envp, const std::string& cwd, int child_pid);
void set_spawn_handler(SpawnFn spawn);

// The one place every way of starting a program beside this one ends in (posix_spawn, posix_spawnp, system("open ..."),
// exec* inside fork_in_place): `path` as the game gave it (a Mac path, or a bare name to look up in PATH when `search`
// is set). Answers a Darwin errno or 0, with *pid set to the virtual child PID then.
int spawn_program(pid_t* pid, const char* path, char* const* argv, bool search, const void* caller,
                  char* const* envp = nullptr);

// fork(): the child's part of the calling code runs first, in the same thread, up to its exec (taken as spawn_program)
// or _exit; then fork returns again in the parent (fork_in_place.hpp), with -1 when no program was started.
// in_fork_child(): the calling thread is in that
// child's part now - what a real child would do to its own copy of the process (chdir, close, dup2) must not reach
// this one. end_fork_child_on_exit: called first thing by exit / _exit; in the child's part it does not return.
bool in_fork_child();
// The calling thread is the one the game's main() runs on.
bool on_game_main_thread();
void end_fork_child_on_exit(const char* what, int code);

}  // namespace machlator::darwin

// Darwin ucontext functions (arm64 assembly and their C parts), exported for tests. The game's makecontext is
// variadic with Darwin's convention (every variadic argument on the stack); mlr_makecontext_args is its body with the
// arguments in an array, callable from host code.
extern "C" int mlr_darwin_getcontext(void* ucp);
extern "C" int mlr_darwin_setcontext(const void* ucp);
extern "C" void mlr_makecontext_args(void* ucp, void (*func)(), int argc, const uint64_t* args);
