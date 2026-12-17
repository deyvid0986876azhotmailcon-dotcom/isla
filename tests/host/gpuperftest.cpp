// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of the CPU placement's reading of the CPU's clusters, and of which threads it places,
// how often it looks, and what it does with a refusal.
//   scripts/test-host.sh
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "../../gpu/host/gpu_perf.hpp"

static int failures;

static void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "ok" : "FAIL", what);
  if (!ok) ++failures;
}

namespace {

std::string joined(const std::vector<int>& cpus) {
  std::string out;
  char one[16];
  for (int c : cpus) {
    snprintf(one, sizeof one, out.empty() ? "%d" : ",%d", c);
    out += one;
  }
  return out;
}

// The CPU as the test gives it: its policies, the CPUs that may run, this process's threads, and
// the two calls that place one. A refusal is a -1 with an errno.
struct Fake {
  std::vector<GpuPolicy> policies;
  std::vector<int> allowed;
  std::vector<GpuPerf::Thread> threads;
  bool refuse_nice = false, refuse_cpus = false;
  std::chrono::steady_clock::time_point now{};
  int scans = 0;
  std::vector<std::pair<int32_t, int>> nices;               // each set_nice's thread and value
  std::vector<std::pair<int32_t, std::vector<int>>> pins;    // each set_cpus' thread and CPUs
  std::unordered_map<int32_t, std::vector<int>> affinities;  // current simulated affinity per tid
  std::vector<std::string> log;
};

Fake* g;

std::vector<GpuPolicy> seam_policies() { return g->policies; }
std::vector<int> seam_allowed() { return g->allowed; }
std::vector<GpuPerf::Thread> seam_threads() {
  ++g->scans;
  return g->threads;
}
int seam_set_nice(int32_t tid, int nice_val) {
  g->nices.push_back({tid, nice_val});
  if (g->refuse_nice) {
    errno = EPERM;
    return -1;
  }
  return 0;
}
int seam_set_cpus(int32_t tid, const std::vector<int>& cpus) {
  g->pins.push_back({tid, cpus});
  if (g->refuse_cpus) {
    errno = EINVAL;
    return -1;
  }
  g->affinities[tid] = cpus;
  return 0;
}
int seam_get_cpus(int32_t tid, std::vector<int>* cpus) {
  auto it = g->affinities.find(tid);
  if (it == g->affinities.end()) return -1;
  *cpus = it->second;
  return 0;
}
std::chrono::steady_clock::time_point seam_now() { return g->now; }

void seam_say(const char* fmt, ...) {
  char line[512];
  va_list ap;
  va_start(ap, fmt);
  vsnprintf(line, sizeof line, fmt, ap);
  va_end(ap);
  g->log.push_back(line);
}

GpuPerf::Seams test_seams() {
  GpuPerf::Seams seams;
  seams.policies = seam_policies;
  seams.allowed = seam_allowed;
  seams.threads = seam_threads;
  seams.set_nice = seam_set_nice;
  seams.set_cpus = seam_set_cpus;
  seams.get_cpus = seam_get_cpus;
  seams.now = seam_now;
  return seams;
}

size_t logged(const char* text) {
  size_t n = 0;
  for (const std::string& line : g->log)
    if (line.find(text) != std::string::npos) ++n;
  return n;
}

// The policies of a Snapdragon 8s Gen 4 (SM8735): 2x A720 at 2.02 GHz, 2x A720 at 2.8, 3x A720 at
// 3.0 and one Cortex-X4 at 3.21, each cluster a policy of its own naming its CPUs low to high.
std::vector<GpuPolicy> sm8735() {
  return {{2035000, {6, 7}}, {2800000, {4, 5}}, {3000000, {1, 2, 3}}, {3210000, {0}}};
}

void test_parse_cpulist() {
  check(joined(gpu_parse_cpulist("0-3,5,7")) == "0,1,2,3,5,7", "a cpulist's ranges and singles");
  check(joined(gpu_parse_cpulist("0-3\n")) == "0,1,2,3", "a cpulist's trailing newline");
  check(joined(gpu_parse_cpulist("5")) == "5", "a one-CPU list");
  check(gpu_parse_cpulist("").empty(), "an empty list names no CPU");
  check(gpu_parse_cpulist("0-2,,").size() == 3, "an empty element between commas is skipped");
}

void test_plan_of_the_phone() {
  Fake fake;
  g = &fake;
  fake.policies = sm8735();
  fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
  GpuPlan plan = gpu_plan(fake.policies, fake.allowed);
  check(plan.has_p_cores, "the 8s Gen 4's four clusters are a heterogeneous CPU");
  check(joined(plan.cpus) == "0,1,2,3,4,5", "its P set is the six CPUs above 2.02 GHz");
  check(plan.min_khz == 2035000 && plan.max_khz == 3210000, "the plan keeps the speed range");
  check(plan.why == "the P set is 6 of the 8 CPUs that may run (2035 to 3210 MHz)", "and says so");
}

void test_no_plan() {
  Fake fake;
  g = &fake;
  // One cluster that may run now: an app pinned to one cluster (Android gives an app a cpuset),
  // or a CPU whose other clusters are offline.
  check(gpu_plan({{2035000, {0, 1, 2, 3}}}, {0, 1, 2, 3}).why ==
            "none (one cluster that may run now: 4 CPUs at 2035000 kHz)",
        "one cluster is no big.LITTLE");
  check(gpu_plan({}, {}).why ==
            "none (no cpufreq policy to read: a virtual CPU, or a kernel without cpufreq)",
        "no policy at all is no placement, and says which");
  check(gpu_plan({{2035000, {0, 1, 2, 3}}}, {4, 5}).why ==
            "none (no cluster of the policies may run in this process's cpuset)",
        "policies this process may not run on are no placement either");
  // Symmetric: two policies within a tenth of each other are one speed, as a symmetric CPU's are.
  check(gpu_plan({{2000000, {0, 1, 2, 3}}, {2100000, {4, 5, 6, 7}}}, {0, 1, 2, 3, 4, 5, 6, 7}).why ==
            "none (a symmetric CPU: 8 CPUs at 2000000 kHz)",
        "clusters within a tenth are one speed");
  // Two fast CPUs of eight: the four frame threads would wait for each other.
  check(gpu_plan({{1000000, {2, 3, 4, 5, 6, 7}}, {3000000, {0, 1}}}, {0, 1, 2, 3, 4, 5, 6, 7}).why ==
            "none (the P set is 2 of 8 CPUs: fewer than four)",
        "a P set of two is no placement");
}

void test_online_cpus() {
  Fake fake;
  g = &fake;
  fake.policies = sm8735();
  // related_cpus names the cluster, not what is online now: 6 and 7 of the slow cluster are
  // excluded by Android's cpuset. Efficiency clusters are classified against the full hardware
  // policies first, so all six performance cores stay in the P set.
  fake.allowed = {0, 1, 2, 3, 4, 5};
  GpuPlan plan = gpu_plan(fake.policies, fake.allowed);
  check(plan.has_p_cores && joined(plan.cpus) == "0,1,2,3,4,5",
        "with the 2.02 GHz cluster excluded, full-topology classification keeps all six P cores");
  check(plan.why == "the P set is 6 of the 6 CPUs that may run (2035 to 3210 MHz)",
        "and reports the hardware frequency span");
  fake.allowed = {0, 1, 2, 3, 4, 5, 6};
  plan = gpu_plan(fake.policies, fake.allowed);
  check(plan.has_p_cores && joined(plan.cpus) == "0,1,2,3,4,5",
        "one slow CPU left keeps the same six");
  check(plan.why == "the P set is 6 of the 7 CPUs that may run (2035 to 3210 MHz)",
        "over the seven that may run");
}

void test_cpuset_and_online() {
  check(joined(gpu_online({0, 1, 2, 3}, {0, 1, 2, 3})) == "0,1,2,3", "a cpuset that is all online");
  // A cpuset keeps the bit of a CPU that has since gone offline.
  check(joined(gpu_online({0, 1, 2, 3}, {0, 1})) == "0,1", "a cpuset with two CPUs offline");
  check(joined(gpu_online({4, 5, 6, 7}, {0, 1, 2, 3, 4, 5, 6, 7})) == "4,5,6,7",
        "a cpuset narrower than the CPU");
  check(gpu_online({4, 5}, {0, 1, 2, 3}).empty(), "a cpuset of only offline CPUs is empty");
  check(joined(gpu_online({}, {0, 1, 2})) == "0,1,2", "no cpuset read: the online set");
  check(joined(gpu_online({0, 2}, {})) == "0,2", "no online list: the cpuset");
  // What a phone whose app is caged into the two slow cores looks like: the cpuset is the 2.02 GHz
  // cluster, which is the E cluster, so no P set at all (the placement is the priority alone).
  GpuPlan plan = gpu_plan(sm8735(), gpu_online({6, 7}, {0, 1, 2, 3, 4, 5, 6, 7}));
  check(!plan.has_p_cores, "a cpuset of the E cluster alone has no P set");
  check(plan.why == "none (one cluster that may run now: 2 CPUs at 2035000 kHz)",
        "and says so");
}

void test_log_once() {
  Fake fake;
  g = &fake;
  fake.policies = sm8735();
  fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
  GpuPerf perf(seam_say, test_seams());
  perf.init();
  perf.init();
  check(logged("the CPU placement: the P set is 6 of the 8 CPUs that may run") == 1,
        "the plan is logged once");
  check(logged("nice -8 on cpu 0-5") == 1, "with the CPUs the frame threads are pinned to");
  check(perf.has_p_cores() && joined(perf.p_cpus()) == "0,1,2,3,4,5", "and kept");

  Fake symmetric;
  g = &symmetric;
  symmetric.policies = {{2000000, {0, 1, 2, 3}}, {2100000, {4, 5, 6, 7}}};
  symmetric.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
  GpuPerf other(seam_say, test_seams());
  other.init();
  check(logged("none (a symmetric CPU: 8 CPUs at 2000000 kHz)") == 1, "no placement says why");
  check(!other.has_p_cores(), "and has none");
}

void test_boost_tid() {
  Fake fake;
  g = &fake;
  fake.policies = sm8735();
  fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
  GpuPerf perf(seam_say, test_seams());
  perf.init();
  check(perf.boost_tid(101, -8, true), "a thread takes the placement");
  check(fake.nices == std::vector<std::pair<int32_t, int>>({{101, -8}}), "its render priority");
  check(fake.pins.size() == 1 && joined(fake.pins[0].second) == "0,1,2,3,4,5",
        "and the six performance CPUs");
  check(perf.boost_tid(102, -8, false), "no pin is asked for on a thread that runs anywhere");
  check(fake.pins.size() == 1, "and none is set");
  fake.refuse_cpus = true;
  check(!perf.boost_tid(103, -8, true), "a refused affinity is no placement");
  check(fake.nices.size() == 3, "though the render priority was taken");
}

void test_placement_scan() {
  Fake fake;
  g = &fake;
  fake.policies = sm8735();
  fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
  fake.threads = {{100, "gpu-host"}, {101, "reims-vgpu.wind"}, {102, "m2v-submit"},
                  {103, "reims-vgpu.grap"}, {104, "display-link"}, {105, "m2v-complete"},
                  {106, "gpu-service"}};
  GpuPerf perf(seam_say, test_seams());
  perf.init();
  fake.now = std::chrono::steady_clock::time_point(std::chrono::seconds(100));
  perf.apply_placement();
  check(fake.scans == 1, "the first call scans");
  std::vector<int32_t> placed;
  for (const auto& n : fake.nices) placed.push_back(n.first);
  check(placed == std::vector<int32_t>({101, 102, 104, 105, 106}),
        "the frame threads are the five of the seven");
  check(fake.nices.size() == 5, "and only they are placed");
  // Read through `placed` rather than by index into `nices`: a wrong count above must not turn the
  // checks below into an out-of-bounds read that hides it.
  check(placed.size() == 5 && placed.front() == 101 && placed.back() == 106,
        "in the order they are listed");
  int niced = 0;
  for (const auto& n : fake.nices)
    if (n.second == -8) ++niced;
  check(niced == 5, "each gets the render priority");
  check(fake.pins.size() == 5, "each is pinned to the P set");

  // Within 500 ms the scan waits; a QueueCreate burst calls this per queue.
  fake.now += std::chrono::milliseconds(499);
  perf.apply_placement();
  check(fake.scans == 1 && fake.nices.size() == 5, "a call within 500 ms does not scan");
  fake.now += std::chrono::milliseconds(1);
  perf.apply_placement();
  check(fake.scans == 2, "500 ms after the last scan, another one");
  check(fake.nices.size() == 5, "and no thread is placed twice");

  // A Tid the kernel gives to another thread: the map keeps the name, so a different one is new.
  fake.threads[1].comm = "m2v-submit";
  fake.now += std::chrono::milliseconds(500);
  perf.apply_placement();
  check(fake.nices.size() == 6 && fake.nices[5].first == 101, "a renamed tid is placed again");

  // A thread gone: its entry goes with it, and a tid that comes back is placed again.
  fake.threads.erase(fake.threads.begin() + 1);
  fake.now += std::chrono::milliseconds(500);
  perf.apply_placement();
  fake.threads.insert(fake.threads.begin() + 1, {101, "reims-vgpu.wind"});
  fake.now += std::chrono::milliseconds(500);
  perf.apply_placement();
  check(fake.nices.size() == 7 && fake.nices.back().first == 101,
        "a tid that left and came back is placed again");
}

void test_late_frame_workers() {
  using namespace std::chrono;
  Fake fake;
  g = &fake;
  fake.now += seconds(1);
  fake.policies = sm8735();
  fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
  fake.threads = {{101, "m2v-submit"}};
  GpuPerf perf(seam_say, test_seams());
  perf.apply_placement();
  fake.threads.push_back({102, "rvg-ring0-1"});
  fake.threads.push_back({103, "rvg-lane-0x1000"});
  fake.threads.push_back({104, "rvg-compile-1"});

  int requests = 0;
  for (int i = 0; i < 30; ++i) {
    fake.now += milliseconds(100);
    if (perf.refresh_due(3000000)) ++requests;
  }
  check(requests == 0, "cheap 10 Hz pictures leave placement asleep");
  fake.now += milliseconds(100);
  check(!perf.refresh_due(50000000), "half the interval still counts as a sparse update");
  fake.now += milliseconds(100);
  check(!perf.refresh_due(0), "a slow picture with no measured work does not request a scan");
  fake.now += milliseconds(100);
  check(!perf.refresh_due(1000000000), "a stalled guest does not request a scan");
  fake.now += milliseconds(16);
  check(perf.refresh_due(0), "fast pictures request a scan even without swap timing");
  check(fake.scans == 1, "the present thread does not scan");
  perf.apply_placement();
  check(fake.scans == 2 && fake.nices.size() == 3 && fake.pins.size() == 3 &&
            fake.nices[1] == std::make_pair(102, -8) && fake.nices[2] == std::make_pair(103, -8),
        "late ring and lane workers get render priority, the compiler keeps its own");

  fake.threads[1] = {105, "rvg-ring0-0"};
  requests = 0;
  for (int i = 0; i < 60; ++i) {
    fake.now += milliseconds(8);
    if (perf.refresh_due(4000000)) ++requests;
  }
  check(requests == 0, "a burst of draws coalesces into one request");
  fake.now += milliseconds(20);
  check(perf.refresh_due(4000000), "a sustained animation checks again after half a second");
  perf.apply_placement();
  check(fake.nices.size() == 4 && fake.nices.back().first == 105,
        "the replacement worker is placed once");
}

void test_slow_frame_workers() {
  using namespace std::chrono;
  Fake fake;
  g = &fake;
  fake.now += seconds(1);
  fake.policies = sm8735();
  fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
  fake.threads = {{101, "rvg-lane-0"}};
  GpuPerf perf(seam_say, test_seams());
  perf.apply_placement();
  check(!perf.refresh_due(60000000), "a single expensive picture does not start a scan");
  // Replace a worker without a QueueCreate. Even the fastest frame here takes over 50 ms.
  for (int fps : {10, 15}) {
    fake.threads[0].tid++;
    const auto start = fake.now;
    int requests = 0;
    for (int i = 1; i <= 2 * fps; ++i) {
      fake.now = start + nanoseconds(1000000000LL * i / fps);
      if (perf.refresh_due(60000000)) {
        ++requests;
        check(i == 2 * fps, "slow rendering waits two seconds between scans");
      }
    }
    check(requests == 1, "a sustained slow animation requests a background scan");
    if (requests) perf.apply_placement();
    check(!fake.nices.empty() && !fake.pins.empty() &&
              fake.nices.back() == std::make_pair(fake.threads[0].tid, -8) &&
              fake.pins.back().first == fake.threads[0].tid,
          "the listener places the replacement lane during slow rendering");
  }
  fake.now += milliseconds(450);
  check(!perf.refresh_due(3000000), "a sparse update does not wake the listener");
  fake.now += milliseconds(50);
  check(perf.refresh_due(3000000), "fast rendering resumes the 500 ms scan cadence immediately");
}

// A startup scan can run before the service thread has its name, so the scan skips it. Its own
// placement after the rename must still happen inside the scan's 500 ms wait and be recorded so
// the next full scan does not place it again.
void test_service_thread_placement_after_rename() {
  Fake fake;
  g = &fake;
  fake.policies = sm8735();
  fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
  fake.threads = {{100, "gpu-host"}, {101, "gpu-host"}};
  GpuPerf perf(seam_say, test_seams());
  perf.init();
  fake.now = std::chrono::steady_clock::time_point(std::chrono::seconds(100));
  perf.apply_placement();
  check(fake.scans == 1 && fake.nices.empty(),
        "a scan before the service thread is named skips it");
  fake.threads[1].comm = "gpu-service";
  check(perf.place_thread(101, "gpu-service"),
        "the service thread places itself directly after the rename");
  check(fake.scans == 1, "without waiting for another full scan");
  check(fake.nices == std::vector<std::pair<int32_t, int>>({{101, -8}}),
        "with the render priority");
  check(fake.pins.size() == 1 && fake.pins[0].first == 101 &&
            joined(fake.pins[0].second) == "0,1,2,3,4,5",
        "and the performance CPUs");
  check(perf.place_thread(101, "gpu-service") && fake.nices.size() == 1 &&
            fake.pins.size() == 1,
        "placing the recorded service thread again is a no-op");
  fake.now += std::chrono::milliseconds(499);
  perf.apply_placement();
  check(fake.scans == 1, "the full scan remains throttled");
  fake.now += std::chrono::milliseconds(1);
  perf.apply_placement();
  check(fake.scans == 2 && fake.nices.size() == 1,
        "a later full scan reuses the recorded service-thread placement");
}

void test_refusal_log() {
  Fake fake;
  g = &fake;
  fake.policies = sm8735();
  fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
  fake.threads = {{101, "reims-vgpu.wind"}};
  fake.refuse_cpus = true;
  GpuPerf perf(seam_say, test_seams());
  perf.init();
  for (int i = 0; i < 6; ++i) {
    fake.now += std::chrono::milliseconds(500);
    perf.apply_placement();
  }
  check(fake.nices.size() == 6, "a refused thread is tried again at each scan");
  check(logged("was refused") == 3, "but logged three times, not every 500 ms");
  check(logged("the CPU placement: the affinity for reims-vgpu.wind (22) on tid 101 was refused; "
               "the next scan tries it again") == 3,
        "with the call, the errno and the thread");
  // What was placed once is not asked for again.
  fake.refuse_cpus = false;
  fake.now += std::chrono::milliseconds(500);
  perf.apply_placement();
  fake.now += std::chrono::milliseconds(500);
  perf.apply_placement();
  check(fake.nices.size() == 7, "a thread that takes the placement is not asked again");
}

// The two calls refuse for different reasons: a process whose ceiling rejects the render priority
// is no reason for the affinity's refusal to go unsaid.
void test_refusal_budgets() {
  {
    Fake fake;
    g = &fake;
    fake.policies = sm8735();
    fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
    fake.threads = {{101, "reims-vgpu.wind"}};
    fake.refuse_nice = true;
    GpuPerf perf(seam_say, test_seams());
    perf.init();
    for (int i = 0; i < 6; ++i) {
      fake.now += std::chrono::milliseconds(500);
      perf.apply_placement();
    }
    check(logged("the render priority for reims-vgpu.wind (1) on tid 101 was refused") == 3,
          "a refused render priority is logged three times");
    check(logged("the affinity for") == 0, "and the affinity is not blamed for it");
  }
  {
    // A thread whose priority is refused and whose affinity then is too: the affinity is the one
    // named, and it has its own three lines.
    Fake fake;
    g = &fake;
    fake.policies = sm8735();
    fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
    fake.threads = {{101, "reims-vgpu.wind"}};
    fake.refuse_nice = true;
    fake.refuse_cpus = true;
    GpuPerf perf(seam_say, test_seams());
    perf.init();
    fake.now += std::chrono::milliseconds(500);
    perf.apply_placement();
    check(logged("the affinity for reims-vgpu.wind (22) on tid 101 was refused") == 1,
          "both refused names the affinity");
  }
  {
    // The priority refused first, then the affinity on a later thread: each keeps its own budget.
    Fake fake;
    g = &fake;
    fake.policies = sm8735();
    fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
    fake.threads = {{101, "reims-vgpu.wind"}};
    fake.refuse_nice = true;
    GpuPerf perf(seam_say, test_seams());
    perf.init();
    for (int i = 0; i < 4; ++i) {
      fake.now += std::chrono::milliseconds(500);
      perf.apply_placement();
    }
    fake.refuse_nice = false;
    fake.refuse_cpus = true;
    for (int i = 0; i < 4; ++i) {
      fake.now += std::chrono::milliseconds(500);
      perf.apply_placement();
    }
    check(logged("the render priority for") == 3, "three lines for the priority");
    check(logged("the affinity for") == 3, "and three more for the affinity");
  }
}

// A host that never calls init, which the service thread's first look used to be: the scan makes
// the plan itself, and logs it exactly as init does.
void test_scan_without_init() {
  Fake fake;
  g = &fake;
  fake.policies = sm8735();
  fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
  fake.threads = {{101, "gpu-service"}};
  GpuPerf perf(seam_say, test_seams());
  perf.apply_placement();
  check(logged("the CPU placement: the P set is 6 of the 8 CPUs that may run") == 1,
        "a scan with no init logs the plan");
  check(perf.has_p_cores(), "and keeps it");
  fake.now += std::chrono::milliseconds(500);
  perf.apply_placement();
  check(logged("the CPU placement: the P set is 6 of the 8 CPUs that may run") == 1,
        "once, however many scans");
}

void test_no_plan_no_scan() {
  Fake fake;
  g = &fake;
  fake.policies = {{2000000, {0, 1, 2, 3}}, {2100000, {4, 5, 6, 7}}};
  fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7};
  fake.threads = {{101, "reims-vgpu.wind"}};
  GpuPerf perf(seam_say, test_seams());
  perf.init();
  fake.now = std::chrono::steady_clock::time_point(std::chrono::seconds(1));
  perf.apply_placement();
  check(fake.nices.size() == 1 && fake.nices[0].second == -8,
        "a symmetric CPU still gets its frame threads the render priority");
  check(fake.pins.empty(), "and no affinity, a pin to every CPU being none");
}

void test_frame_thread_names() {
  check(GpuPerf::is_frame_thread("reims-vgpu.wind"), "the window thread");
  check(GpuPerf::is_frame_thread("reims-vgpu.windows"), "Linux's 15-byte truncation of it");
  check(!GpuPerf::is_frame_thread("reims-vgpu.grap"), "not the shader compile pool");
  check(GpuPerf::is_frame_thread("m2v-submit") && GpuPerf::is_frame_thread("m2v-complete"),
        "the submissions and their completions");
  check(GpuPerf::is_frame_thread("gpu-service") && GpuPerf::is_frame_thread("display-link"),
        "the host's service thread and the display relay's");
  for (const char* comm : {"rvg-control", "rvg-refresh", "rvg-ring0-0", "rvg-surfaces-0",
                           "rvg-lane-0", "rvg-queue-0", "rvg-lane", "rvg-queue\n",
                           "rvg-helper", "rvg-helper\n"}) {
    check(FrameHint::classify_comm(comm) == FrameHint::ThreadKind::kVgpu, comm);
    check(GpuPerf::is_frame_thread(comm), comm);
  }
  for (const char* comm : {"rvg-compile-0", "rvg-views-age", "rvg-shape-age", "rvg-queuer", "rvg-helpers"}) {
    check(FrameHint::classify_comm(comm) == FrameHint::ThreadKind::kLibrary, comm);
    check(!GpuPerf::is_frame_thread(comm), comm);
  }
  check(GpuPerf::is_frame_thread("gpu-client-0"), "guest requests are placed");
  check(!GpuPerf::is_frame_thread("gpu-host") && !GpuPerf::is_frame_thread(""), "and nothing else");
}

// The policies of an Exynos 2400 (s5e9945): 4x A520 at 1.959 GHz, 3x A720 at 2.592, 2x A720 at
// 2.900 and one Cortex-X4 at 3.207, each cluster a policy of its own. The 2400e has the same four
// clusters with its prime core capped at 3.110 GHz.
std::vector<GpuPolicy> exynos2400() {
  return {{1959000, {0, 1, 2, 3}}, {2592000, {4, 5, 6}}, {2900000, {7, 8}}, {3207000, {9}}};
}

std::vector<GpuPolicy> exynos2400e() {
  return {{1959000, {0, 1, 2, 3}}, {2592000, {4, 5, 6}}, {2900000, {7, 8}}, {3110000, {9}}};
}

std::vector<GpuPolicy> exynos2500() {
  return {{1800000, {0, 1}}, {2360000, {2, 3, 4, 5, 6}}, {2740000, {7, 8}}, {3300000, {9}}};
}

void test_exynos2400_plan() {
  Fake fake;
  g = &fake;
  fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
  fake.policies = exynos2400();
  GpuPlan plan = gpu_plan(fake.policies, fake.allowed);
  check(plan.has_p_cores && plan.max_khz == 3207000,
        "Exynos 2400's four clusters are a heterogeneous CPU with a 3.207 GHz prime");
  check(joined(plan.cpus) == "4,5,6,7,8,9", "Exynos 2400 P set is the six CPUs above 1.959 GHz");
  fake.policies = exynos2400e();
  plan = gpu_plan(fake.policies, fake.allowed);
  check(plan.has_p_cores && plan.max_khz == 3110000,
        "Exynos 2400e's four clusters are a heterogeneous CPU with a 3.110 GHz prime");
  check(joined(plan.cpus) == "4,5,6,7,8,9", "Exynos 2400e P set is the same six CPUs");

  // When Android excludes the four 1.959 GHz efficiency cores (0-3), full-topology classification
  // keeps all six performance cores (4-9) instead of dropping 2.592 GHz and disabling pinning.
  fake.allowed = {4, 5, 6, 7, 8, 9};
  plan = gpu_plan(fake.policies, fake.allowed);
  check(plan.has_p_cores && joined(plan.cpus) == "4,5,6,7,8,9",
        "Exynos 2400e keeps its six P cores when Android excludes efficiency cores 0-3");
  check(plan.why == "the P set is 6 of the 6 CPUs that may run (1959 to 3110 MHz)",
        "and preserves the full hardware frequency range");

  // Narrowed to fewer than four P cores disables pinning temporarily.
  fake.allowed = {7, 8, 9};
  plan = gpu_plan(fake.policies, fake.allowed);
  check(!plan.has_p_cores, "fewer than four allowed P cores disables pinning");

  // Exynos 2500 10-core layout (2E + 5M + 2B + 1X) keeps its 8 P cores with or without E cores.
  fake.policies = exynos2500();
  fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
  plan = gpu_plan(fake.policies, fake.allowed);
  check(plan.has_p_cores && joined(plan.cpus) == "2,3,4,5,6,7,8,9",
        "Exynos 2500 P set is the eight CPUs above 1.800 GHz");
  fake.allowed = {2, 3, 4, 5, 6, 7, 8, 9};
  plan = gpu_plan(fake.policies, fake.allowed);
  check(plan.has_p_cores && joined(plan.cpus) == "2,3,4,5,6,7,8,9",
        "Exynos 2500 keeps all eight P cores when E cores 0-1 are excluded");
}

void test_dynamic_replan_and_cpuset_reset() {
  Fake fake;
  g = &fake;
  fake.policies = exynos2400e();
  // Start caged in background cpuset (E cores only): no P cores at startup.
  fake.allowed = {0, 1, 2, 3};
  fake.threads = {{101, "reims-vgpu.wind"}, {102, "gpu-client-0"}};
  GpuPerf perf(seam_say, test_seams());
  perf.init();
  check(!perf.has_p_cores(), "background cpuset at startup has no P cores");
  fake.now = std::chrono::steady_clock::time_point(std::chrono::seconds(10));
  perf.apply_placement();
  check(fake.nices.size() == 2 && fake.pins.empty(),
        "frame threads still get render priority without pinning in background cpuset");

  // Foreground resume narrows cpuset to P cores 4-9 within 500 ms: replans immediately and pins.
  fake.allowed = {4, 5, 6, 7, 8, 9};
  fake.now += std::chrono::milliseconds(100);
  perf.apply_placement();
  check(perf.has_p_cores() && joined(perf.p_cpus()) == "4,5,6,7,8,9",
        "dynamic replan enables P-core placement on foreground resume");
  check(fake.pins.size() == 2 && joined(fake.pins[0].second) == "4,5,6,7,8,9" &&
            joined(fake.pins[1].second) == "4,5,6,7,8,9",
        "cleared boosted_ state re-pins all frame threads onto 4-9");

  // Unobserved background-to-foreground round trip between scans: allowed stays 4-9, but the
  // kernel reset thread 101's affinity mask to all 10 cores.
  fake.affinities[101] = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
  fake.now += std::chrono::milliseconds(500);
  perf.apply_placement();
  check(fake.pins.size() == 3 && fake.pins.back().first == 101 &&
            joined(fake.pins.back().second) == "4,5,6,7,8,9",
        "affinity drift after a cpuset reset re-pins the drifted thread without touching intact ones");
}

void test_deferred_scan_after_throttle() {
  Fake fake;
  g = &fake;
  fake.policies = exynos2400e();
  fake.allowed = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
  fake.threads = {{101, "reims-vgpu.wind"}};
  GpuPerf perf(seam_say, test_seams());
  perf.init();
  fake.now = std::chrono::steady_clock::time_point(std::chrono::seconds(20));
  perf.apply_placement();
  check(fake.scans == 1 && !perf.has_pending_scan(),
        "initial scan completes with no pending scan");

  // Burst thread arrives within 500 ms cooldown: scan is throttled and marks pending_scan_.
  fake.threads.push_back({102, "gpu-client-0"});
  fake.now += std::chrono::milliseconds(100);
  perf.apply_placement();
  check(fake.scans == 1 && perf.has_pending_scan(),
        "throttled apply_placement records a pending scan");
  fake.now += std::chrono::milliseconds(399);
  perf.apply_placement();
  check(fake.scans == 1 && perf.has_pending_scan(),
        "pending scan stays set until 500 ms cooldown elapses");

  check(!perf.refresh_due(0), "an idle present before the deadline leaves the scan pending");
  // Next eligible trigger completes the deferred scan and places the new thread.
  fake.now += std::chrono::milliseconds(100);
  check(perf.refresh_due(0), "even a sparse present picks up a deferred scan after cooldown");
  perf.apply_placement();
  check(fake.scans == 2 && !perf.has_pending_scan(),
        "deferred scan completes after 500 ms and clears pending flag");
  check(fake.pins.size() == 2 && fake.pins.back().first == 102 &&
            joined(fake.pins.back().second) == "4,5,6,7,8,9",
        "burst thread is pinned once the deferred scan runs");
}

}  // namespace

int main() {
  test_parse_cpulist();
  test_plan_of_the_phone();
  test_no_plan();
  test_online_cpus();
  test_cpuset_and_online();
  test_log_once();
  test_boost_tid();
  test_placement_scan();
  test_late_frame_workers();
  test_slow_frame_workers();
  test_service_thread_placement_after_rename();
  test_refusal_log();
  test_refusal_budgets();
  test_scan_without_init();
  test_no_plan_no_scan();
  test_frame_thread_names();
  test_exynos2400_plan();
  test_dynamic_replan_and_cpuset_reset();
  test_deferred_scan_after_throttle();
  printf("%s: %d failure(s)\n", failures ? "FAIL" : "ok", failures);
  return failures != 0;
}
