#pragma once

// Thread-safe registry for virtual child processes spawned by Machlator (e.g. xattr no-op or
// ARM64 Mach-O helper/Java running in a separate Android process such as :probe).
//
// This does NOT implement a full POSIX fork() with duplicated address space or fd tables.
// It provides coherent PID allocation, waitpid/wait/wait4/wait3 (including WNOHANG), Darwin
// exit/signal wait-status encoding, and signal routing for virtual children.

#include <atomic>
#include <chrono>
#include <csignal>
#include <thread>
#include <unistd.h>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>

namespace machlator::darwin::child_process {

inline constexpr int kDarwinWNOHANG = 0x1;
inline constexpr int kDarwinECHILD = 10;
inline constexpr int kDarwinESRCH = 3;
inline constexpr int kDarwinSIGKILL = 9;

struct Entry {
    int pid = 0;
    std::string path;
    bool exited = false;
    int exit_code = 0;
    int term_signal = 0;  // 0 = normal exit, >0 = terminated by Darwin signal
};

// Encodes exit/signal status in Darwin/BSD wait(2) format:
//   normal exit:  (exit_code & 0xFF) << 8  -> WIFEXITED true, WEXITSTATUS == exit_code & 0xFF
//   signaled:     term_signal & 0x7F       -> WIFSIGNALED true, WTERMSIG == term_signal & 0x7F
inline int encode_darwin_status(int exit_code, int term_signal) {
    if (term_signal > 0) return term_signal & 0x7F;
    return (exit_code & 0xFF) << 8;
}

using KillHandlerFn = bool (*)(int pid, int darwin_sig);

// Qt (forkfd) learns that a child ended from SIGCHLD. The delay lets fork() return in the
// parent first, so that the parent has already stored the pid.
inline void notify_parent_later() {
    std::thread([] {
        std::this_thread::sleep_for(std::chrono::milliseconds(200));
        ::kill(::getpid(), SIGCHLD);
    }).detach();
}

class Registry {
public:
    int allocate_pid() { return next_pid_.fetch_add(1, std::memory_order_relaxed); }

    void set_kill_handler(KillHandlerFn fn) { kill_handler_.store(fn, std::memory_order_release); }

    void register_running(int pid, std::string path) {
        if (pid <= 0) return;
        std::lock_guard<std::mutex> lk(mtx_);
        Entry e;
        e.pid = pid;
        e.path = std::move(path);
        e.exited = false;
        entries_[pid] = std::move(e);
    }

    void register_exited(int pid, std::string path, int exit_code, int term_signal = 0) {
        if (pid <= 0) return;
        {
            std::lock_guard<std::mutex> lk(mtx_);
            Entry e;
            e.pid = pid;
            e.path = std::move(path);
            e.exited = true;
            e.exit_code = exit_code;
            e.term_signal = term_signal;
            entries_[pid] = std::move(e);
        }
        cv_.notify_all();
        notify_parent_later();
    }

    // Returns true if the PID existed and transitioned to exited.
    bool mark_exited(int pid, int exit_code, int term_signal = 0) {
        bool updated = false;
        {
            std::lock_guard<std::mutex> lk(mtx_);
            auto it = entries_.find(pid);
            if (it != entries_.end() && !it->second.exited) {
                it->second.exited = true;
                it->second.exit_code = exit_code;
                it->second.term_signal = term_signal;
                updated = true;
            }
        }
        if (updated) {
            cv_.notify_all();
            notify_parent_later();
        }
        return updated;
    }

    // Removes an entry that failed to start before being exposed to the parent.
    void remove(int pid) {
        {
            std::lock_guard<std::mutex> lk(mtx_);
            entries_.erase(pid);
        }
        cv_.notify_all();
    }

    bool exists(int pid) const {
        std::lock_guard<std::mutex> lk(mtx_);
        return entries_.find(pid) != entries_.end();
    }

    bool is_running(int pid) const {
        std::lock_guard<std::mutex> lk(mtx_);
        auto it = entries_.find(pid);
        return it != entries_.end() && !it->second.exited;
    }

    // For waitid: looks without reaping. >0 = an exited child, 0 = only running ones, -1 = none.
    int peek(int pid, int& exit_code, int& term_signal) const {
        std::lock_guard<std::mutex> lk(mtx_);
        bool any = false;
        for (const auto& [id, e] : entries_) {
            if (pid > 0 && id != pid) continue;
            any = true;
            if (!e.exited) continue;
            exit_code = e.exit_code;
            term_signal = e.term_signal;
            return id;
        }
        return any ? 0 : -1;
    }

    // POSIX/Darwin waitpid semantics for virtual children:
    //   pid > 0:      wait for that specific virtual PID
    //   pid <= 0:     wait for any virtual child
    // Returns:
    //   > 0:          reaped child PID (status filled if non-null)
    //   0:            WNOHANG and matching child is still running
    //   -1:           no matching child exists (out_errno = ECHILD)
    int wait_for(int pid, int* status, int darwin_options, int& out_errno) {
        const bool no_hang = (darwin_options & kDarwinWNOHANG) != 0;
        std::unique_lock<std::mutex> lk(mtx_);
        while (true) {
            auto find_match = [&]() -> std::pair<std::unordered_map<int, Entry>::iterator, bool> {
                if (pid > 0) {
                    auto it = entries_.find(pid);
                    if (it == entries_.end()) return {entries_.end(), false};
                    return {it, true};
                }
                if (entries_.empty()) return {entries_.end(), false};
                for (auto it = entries_.begin(); it != entries_.end(); ++it) {
                    if (it->second.exited) return {it, true};
                }
                return {entries_.begin(), true};
            };

            auto [it, has_match] = find_match();
            if (!has_match) {
                out_errno = kDarwinECHILD;
                return -1;
            }
            if (it->second.exited) {
                const int reaped_pid = it->second.pid;
                if (status) *status = encode_darwin_status(it->second.exit_code, it->second.term_signal);
                entries_.erase(it);
                out_errno = 0;
                return reaped_pid;
            }
            if (no_hang) {
                out_errno = 0;
                return 0;
            }
            cv_.wait(lk);
        }
    }

    // Handles kill(pid, darwin_sig) when pid belongs to this registry.
    // Returns true if pid was handled (out_errno set); false if caller should fall back to host kill().
    bool signal_child(int pid, int darwin_sig, int& out_errno) {
        bool running = false;
        {
            std::lock_guard<std::mutex> lk(mtx_);
            auto it = entries_.find(pid);
            if (it == entries_.end()) return false;
            running = !it->second.exited;
        }
        if (!running) {
            out_errno = kDarwinESRCH;
            return true;
        }
        if (darwin_sig == 0) {
            out_errno = 0;
            return true;
        }
        KillHandlerFn handler = kill_handler_.load(std::memory_order_acquire);
        if (handler && handler(pid, darwin_sig)) {
            out_errno = 0;
        } else {
            // Best-effort: mark exited with signal only if no handler exists? No - report ESRCH if unreachable.
            out_errno = handler ? 0 : kDarwinESRCH;
        }
        return true;
    }

    void reset_for_test() {
        std::lock_guard<std::mutex> lk(mtx_);
        entries_.clear();
        kill_handler_.store(nullptr, std::memory_order_release);
    }

private:
    std::atomic<int> next_pid_{70000};
    std::atomic<KillHandlerFn> kill_handler_{nullptr};
    mutable std::mutex mtx_;
    std::condition_variable cv_;
    std::unordered_map<int, Entry> entries_;
};

inline Registry& registry() {
    static Registry r;
    return r;
}

}  // namespace machlator::darwin::child_process
