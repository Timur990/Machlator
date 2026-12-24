// Host unit test for runtime/darwin/child_process.hpp (virtual child registry, waitpid/WNOHANG,
// Darwin exit/signal status encoding, kill routing, and crash cleanup semantics).
#include "../../runtime/darwin/child_process.hpp"

#include <atomic>
#include <cassert>
#include <chrono>
#include <cstdio>
#include <thread>

using namespace machlator::darwin::child_process;

static std::atomic<int> g_killed_pid{0};
static std::atomic<int> g_killed_sig{0};

static bool test_kill_handler(int pid, int sig) {
    g_killed_pid.store(pid);
    g_killed_sig.store(sig);
    return true;
}

int main() {
    auto& reg = registry();
    reg.reset_for_test();

    // 1. xattr-style immediate exit(0)
    const int p_xattr = reg.allocate_pid();
    assert(p_xattr >= 70000);
    reg.register_exited(p_xattr, "/usr/bin/xattr", 0, 0);
    int st = -1, err = -1;
    assert(reg.wait_for(p_xattr, &st, kDarwinWNOHANG, err) == p_xattr);
    assert(err == 0);
    assert(st == 0);  // WIFEXITED(0), WEXITSTATUS(0)
    // Second wait must return ECHILD (reaped)
    assert(reg.wait_for(p_xattr, &st, 0, err) == -1);
    assert(err == kDarwinECHILD);
    std::puts("TEST 1 PASSED: immediate exit (xattr no-op) + reap -> ECHILD");

    // 2. WNOHANG while running, then blocking wait woken by exit(42)
    const int p_java = reg.allocate_pid();
    reg.register_running(p_java, "/data/jre/bin/java");
    assert(reg.wait_for(p_java, &st, kDarwinWNOHANG, err) == 0);
    assert(err == 0);

    std::thread finisher([&] {
        std::this_thread::sleep_for(std::chrono::milliseconds(40));
        reg.mark_exited(p_java, 42, 0);
    });
    assert(reg.wait_for(p_java, &st, 0, err) == p_java);
    finisher.join();
    assert(err == 0);
    assert((st & 0x7F) == 0);           // WIFEXITED
    assert(((st >> 8) & 0xFF) == 42);   // WEXITSTATUS == 42
    std::puts("TEST 2 PASSED: WNOHANG while running + blocking waitpid exit(42)");

    // 3. Signal termination encoding (crash / OOM / SIGKILL)
    const int p_crash = reg.allocate_pid();
    reg.register_running(p_crash, "/data/jre/bin/java");
    reg.mark_exited(p_crash, -1, kDarwinSIGKILL);
    assert(reg.wait_for(-1, &st, 0, err) == p_crash);
    assert(err == 0);
    assert((st & 0x7F) == kDarwinSIGKILL);  // WIFSIGNALED, WTERMSIG == 9
    std::puts("TEST 3 PASSED: waitpid(-1) + SIGKILL status encoding");

    // 4. signal_child (kill(pid, 0) alive/dead, kill callback, non-virtual passthrough)
    reg.set_kill_handler(&test_kill_handler);
    const int p_sig = reg.allocate_pid();
    reg.register_running(p_sig, "/data/jre/bin/java");
    assert(reg.signal_child(p_sig, 0, err) && err == 0);
    assert(reg.signal_child(p_sig, 15, err) && err == 0);
    assert(g_killed_pid.load() == p_sig && g_killed_sig.load() == 15);
    reg.mark_exited(p_sig, 0, 15);
    assert(reg.signal_child(p_sig, 0, err) && err == kDarwinESRCH);
    assert(!reg.signal_child(12345, 0, err));  // not in registry -> host kill
    assert(reg.wait_for(p_sig, &st, 0, err) == p_sig);
    std::puts("TEST 4 PASSED: kill(0)/SIGTERM routing + ESRCH after exit + non-virtual passthrough");

    // 5. remove() cleans up failed spawn
    const int p_fail = reg.allocate_pid();
    reg.register_running(p_fail, "/bad");
    reg.remove(p_fail);
    assert(!reg.exists(p_fail));
    assert(reg.wait_for(p_fail, &st, 0, err) == -1 && err == kDarwinECHILD);
    std::puts("TEST 5 PASSED: failed spawn cleanup");

    std::puts("\nAll child_process tests passed!");
    return 0;
}
