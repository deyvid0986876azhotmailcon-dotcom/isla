// SPDX-License-Identifier: GPL-3.0-or-later

// Hold a fork/spawn reservation between publishing its guest and host PIDs.
// Include proc.cpp to set up that state without racing a real fork.
#include "../../kernel/proc.cpp"

namespace idroid {
bool guest_signal_is_caught(int) { return false; }
}

namespace p = idroid::proc;
static int calls;
static pid_t target;
static int signo;

// Link with --wrap=kill so even a regression cannot signal the host group.
extern "C" int __wrap_kill(pid_t pid, int sig) {
  ++calls;
  target = pid;
  signo = sig;
  return 0;
}

int main() {
  // Fail safely if this test was built without the linker wrapper.
  if (::kill(getpid(), 0) != 0 || calls != 1) return 1;
  calls = 0;
  static p::Table table{};
  p::g = &table;
  p::self().pid = 1;
  auto& child = table.procs[1];
  child.used = true;
  child.pid = 2;
  child.suspend_count = 1;

  auto send = [&](int sig) {
    idroid::trap::Ctx ctx{};
    uint64_t args[] = {static_cast<uint64_t>(child.pid), static_cast<uint64_t>(sig), 0};
    return p::kill(ctx, args).err;
  };
  constexpr int kContinue = 19;  // Darwin SIGCONT
  int probe = send(0);
  int cont = send(kContinue);
  int killed = send(9);  // Darwin SIGKILL
  if (probe || cont != idroid::darwin::ESRCH_ || killed != idroid::darwin::ESRCH_ ||
      calls || child.suspend_count != 1 || child.suspend_seq.load()) {
    fprintf(stderr, "reservation: probe=%d cont=%d kill=%d calls=%d target=%d suspended=%d\n",
            probe, cont, killed, calls, target, child.suspend_count);
    return 1;
  }

  child.host_pid = getpid();
  if (send(kContinue) || calls != 1 || target != child.host_pid || signo != SIGCONT ||
      child.suspend_count || !child.suspend_seq.load()) {
    fprintf(stderr, "published child did not resume\n");
    return 1;
  }
  puts("ok reserved and published child signals");
  return 0;
}
